package org.cyclingcommons.scout.cc

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.FormBody
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.cyclingcommons.scout.instance.InstanceConfig
import org.json.JSONObject
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

data class CcAccountState(
    val signedIn: Boolean = false,
    val userId: String? = null,
    val displayName: String? = null,
)

class CcAuthException(message: String, val requiresReauth: Boolean = false) : Exception(message)

/**
 * OAuth 2.0 public-client Authorization Code + PKCE (`S256`) manager for Cycling Commons.
 *
 * Refresh-token rotation is strictly serialized via [refreshMutex] so concurrent API calls
 * never reuse an old refresh token (which would revoke the whole sign-in server-side).
 */
class CcAuthManager(
    private val http: OkHttpClient,
    private val discovery: CcDiscoveryClient,
    private val tokenStore: CcTokenStore,
    private val scoutClientHeader: String,
    private val nowMs: () -> Long = System::currentTimeMillis,
) {
    private val refreshMutex = Mutex()
    private val random = SecureRandom()

    private val _account = MutableStateFlow(loadInitialAccount())
    val account: StateFlow<CcAccountState> = _account.asStateFlow()

    fun isSignedIn(): Boolean = _account.value.signedIn

    /**
     * Generates PKCE verifier/challenge + state, persists them across Custom Tab lifecycle,
     * and returns the HTTPS authorization URL to launch in a Custom Tab.
     */
    fun beginSignIn(instance: InstanceConfig, redirectUri: String): String {
        val server = discovery.resolve(instance)
        val verifier = randomBase64Url(32)
        val challenge = sha256Base64Url(verifier)
        val state = randomBase64Url(24)
        tokenStore.savePendingPkce(
            PendingPkce(
                state = state,
                codeVerifier = verifier,
                redirectUri = redirectUri,
                createdAtMs = nowMs(),
            ),
        )
        return server.authorizationEndpoint.toHttpUrl().newBuilder()
            .addQueryParameter("response_type", "code")
            .addQueryParameter("client_id", instance.oauthClientId)
            .addQueryParameter("redirect_uri", redirectUri)
            .addQueryParameter("scope", CcServerConfig.REQUIRED_SCOPE)
            .addQueryParameter("state", state)
            .addQueryParameter("code_challenge", challenge)
            .addQueryParameter("code_challenge_method", "S256")
            .build()
            .toString()
    }

    /**
     * Completes PKCE sign-in from the OAuth callback query parameters (`code`, `state`, `error`).
     * Fetches `GET /v1/me` to populate `display_name`.
     */
    suspend fun completeSignIn(
        instance: InstanceConfig,
        code: String?,
        state: String?,
        oauthError: String?,
        oauthErrorDescription: String?,
    ): CcAccountState = refreshMutex.withLock {
        val pending = tokenStore.loadPendingPkce()
        tokenStore.clearPendingPkce()

        if (!oauthError.isNullOrBlank()) {
            val detail = oauthErrorDescription?.takeIf { it.isNotBlank() } ?: oauthError
            throw CcAuthException("Sign-in cancelled or denied: $detail")
        }
        if (pending == null || state.isNullOrBlank() || state != pending.state) {
            throw CcAuthException("Sign-in state mismatch. Please try again.")
        }
        if (code.isNullOrBlank()) {
            throw CcAuthException("Authorization code missing from callback.")
        }

        val server = discovery.resolve(instance)
        val form = FormBody.Builder()
            .add("grant_type", "authorization_code")
            .add("code", code)
            .add("redirect_uri", pending.redirectUri)
            .add("client_id", instance.oauthClientId)
            .add("code_verifier", pending.codeVerifier)
            .build()

        val req = Request.Builder()
            .url(server.tokenEndpoint)
            .applyCcAuth(instance)
            .header("Scout-Client", scoutClientHeader)
            .header("Accept", "application/json")
            .post(form)
            .build()

        val tokenJson = http.newCall(req).execute().use { resp ->
            val body = resp.body?.string().orEmpty()
            if (resp.code == 401 && isBasicAuthChallenge(resp.header("WWW-Authenticate"))) {
                throw CcAuthException("Staging HTTP password rejected (401). Check .env.staging.local.")
            }
            if (!resp.isSuccessful) {
                throw CcAuthException(parseErrorMessage(body, "Token exchange failed (${resp.code})"))
            }
            JSONObject(body)
        }

        val access = tokenJson.optString("access_token")
        val refresh = tokenJson.optString("refresh_token")
        val expiresIn = tokenJson.optLong("expires_in", 3600L)
        if (access.isBlank() || refresh.isBlank()) {
            throw CcAuthException("Server returned incomplete tokens.")
        }

        val me = fetchProfile(instance, server.userinfoEndpoint, access)
        val session = CcAuthSession(
            accessToken = access,
            refreshToken = refresh,
            expiresAtMs = nowMs() + expiresIn * 1000L,
            userId = me?.first,
            displayName = me?.second,
        )
        tokenStore.saveSession(session)
        val stateObj = CcAccountState(
            signedIn = true,
            userId = session.userId,
            displayName = session.displayName,
        )
        _account.value = stateObj
        stateObj
    }

    /**
     * Returns a valid Bearer access token, refreshing under [refreshMutex] if expired or
     * if [forceRefresh] is true (after a 401). Immediately persists rotated refresh tokens.
     */
    suspend fun getValidAccessToken(
        instance: InstanceConfig,
        forceRefresh: Boolean = false,
        failedAccessToken: String? = null,
    ): String = refreshMutex.withLock {
        val current = tokenStore.loadSession()
            ?: throw CcAuthException("Sign in to Cycling Commons first.", requiresReauth = true)

        // If another coroutine already refreshed past the failed token, reuse the new one.
        if (forceRefresh && failedAccessToken != null && current.accessToken != failedAccessToken) {
            return@withLock current.accessToken
        }

        val notExpired = current.expiresAtMs - nowMs() > EXPIRY_SAFETY_MARGIN_MS
        if (!forceRefresh && notExpired) {
            return@withLock current.accessToken
        }

        val server = discovery.resolve(instance)
        val form = FormBody.Builder()
            .add("grant_type", "refresh_token")
            .add("refresh_token", current.refreshToken)
            .add("client_id", instance.oauthClientId)
            .build()

        val req = Request.Builder()
            .url(server.tokenEndpoint)
            .applyCcAuth(instance)
            .header("Scout-Client", scoutClientHeader)
            .header("Accept", "application/json")
            .post(form)
            .build()

        http.newCall(req).execute().use { resp ->
            val body = resp.body?.string().orEmpty()
            if (resp.code == 401 && isBasicAuthChallenge(resp.header("WWW-Authenticate"))) {
                throw CcAuthException(
                    "Staging HTTP password rejected (401). Check .env.staging.local.",
                    requiresReauth = false,
                )
            }
            if (resp.code == 400 || resp.code == 401) {
                tokenStore.clearSession()
                _account.value = CcAccountState(signedIn = false)
                throw CcAuthException(
                    parseHumanErrorMessage(
                        body,
                        "Your sign-in expired or was revoked. Please sign in again.",
                    ),
                    requiresReauth = true,
                )
            }
            if (!resp.isSuccessful) {
                throw CcAuthException(parseErrorMessage(body, "Token refresh failed (${resp.code})"))
            }
            val json = JSONObject(body)
            val newAccess = json.optString("access_token")
            val newRefresh = json.optString("refresh_token").ifBlank { current.refreshToken }
            val expiresIn = json.optLong("expires_in", 3600L)
            if (newAccess.isBlank()) {
                throw CcAuthException("Server returned an empty access token.")
            }
            val updated = current.copy(
                accessToken = newAccess,
                refreshToken = newRefresh,
                expiresAtMs = nowMs() + expiresIn * 1000L,
            )
            tokenStore.saveSession(updated)
            newAccess
        }
    }

    /**
     * Revokes the refresh token at `/oauth/revoke` and always wipes local tokens,
     * even if the revocation request fails (per contract §2).
     */
    suspend fun signOut(instance: InstanceConfig): Boolean = refreshMutex.withLock {
        val current = tokenStore.loadSession()
        tokenStore.clearSession()
        tokenStore.clearPendingPkce()
        _account.value = CcAccountState(signedIn = false)

        val refresh = current?.refreshToken ?: return@withLock true
        return@withLock runCatching {
            val server = discovery.resolve(instance)
            val form = FormBody.Builder()
                .add("token", refresh)
                .add("token_type_hint", "refresh_token")
                .add("client_id", instance.oauthClientId)
                .build()
            val req = Request.Builder()
                .url(server.revocationEndpoint)
                .applyCcAuth(instance)
                .header("Scout-Client", scoutClientHeader)
                .post(form)
                .build()
            http.newCall(req).execute().use { it.isSuccessful }
        }.getOrDefault(false)
    }

    private fun fetchProfile(
        instance: InstanceConfig,
        userinfoUrl: String,
        accessToken: String,
    ): Pair<String?, String?>? =
        runCatching {
            val req = Request.Builder()
                .url(userinfoUrl)
                .applyCcAuth(instance, accessToken)
                .header("Scout-Client", scoutClientHeader)
                .header("Accept", "application/json")
                .get()
                .build()
            http.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                val json = JSONObject(resp.body?.string().orEmpty())
                val id = json.optString("id").ifBlank { null }
                val name = json.optString("display_name").ifBlank { null }
                id to name
            }
        }.getOrNull()

    private fun loadInitialAccount(): CcAccountState {
        val s = tokenStore.loadSession() ?: return CcAccountState(signedIn = false)
        return CcAccountState(
            signedIn = true,
            userId = s.userId,
            displayName = s.displayName,
        )
    }

    private fun randomBase64Url(byteCount: Int): String {
        val bytes = ByteArray(byteCount)
        random.nextBytes(bytes)
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }

    private fun parseHumanErrorMessage(body: String, fallback: String): String =
        runCatching {
            val json = JSONObject(body)
            json.optString("message").ifBlank {
                json.optString("error_description").ifBlank { fallback }
            }
        }.getOrDefault(fallback)

    private fun parseErrorMessage(body: String, fallback: String): String =
        runCatching {
            val json = JSONObject(body)
            json.optString("message").ifBlank {
                json.optString("error_description").ifBlank {
                    json.optString("error").ifBlank { fallback }
                }
            }
        }.getOrDefault(fallback)

    companion object {
        private const val EXPIRY_SAFETY_MARGIN_MS = 60_000L

        internal fun sha256Base64Url(input: String): String {
            val digest = MessageDigest.getInstance("SHA-256")
                .digest(input.toByteArray(Charsets.US_ASCII))
            return Base64.getUrlEncoder().withoutPadding().encodeToString(digest)
        }
    }
}
