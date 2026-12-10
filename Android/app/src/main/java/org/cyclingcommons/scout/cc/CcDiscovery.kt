package org.cyclingcommons.scout.cc

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.cyclingcommons.scout.instance.InstanceConfig
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Runtime endpoints and limits for a Cycling Commons / Scout-compatible server,
 * fetched from `/.well-known/scout-upload.json` with documented fallback paths.
 */
data class CcServerConfig(
    val name: String,
    val termsUrl: String?,
    val privacyUrl: String?,
    val contributionLicense: String?,
    val photoLicense: String?,
    val authorizationEndpoint: String,
    val tokenEndpoint: String,
    val revocationEndpoint: String,
    val userinfoEndpoint: String,
    val draftsEndpoint: String,
    val photoUploadEndpoint: String,
    val scopesSupported: List<String>,
    val maxPhotoBytes: Long = DEFAULT_MAX_PHOTO_BYTES,
    val maxPhotosPerDraft: Int = DEFAULT_MAX_PHOTOS_PER_DRAFT,
    val maxSegmentPoints: Int = DEFAULT_MAX_SEGMENT_POINTS,
) {
    companion object {
        const val DEFAULT_MAX_PHOTO_BYTES = 15_728_640L
        const val DEFAULT_MAX_PHOTOS_PER_DRAFT = 6
        const val DEFAULT_MAX_SEGMENT_POINTS = 3000
        const val REQUIRED_SCOPE = "tags:create photos:create"

        fun fallback(instance: InstanceConfig): CcServerConfig {
            val base = instance.baseUrl
            return CcServerConfig(
                name = instance.instanceName,
                termsUrl = "$base/terms",
                privacyUrl = "$base/privacy",
                contributionLicense = "ODbL-1.0",
                photoLicense = "CC-BY-SA-4.0",
                authorizationEndpoint = "$base/oauth/authorize",
                tokenEndpoint = "$base/oauth/token",
                revocationEndpoint = "$base/oauth/revoke",
                userinfoEndpoint = "$base/v1/me",
                draftsEndpoint = "$base/v1/scout/drafts",
                photoUploadEndpoint = "$base/v1/photos",
                scopesSupported = listOf("tags:create", "photos:create"),
            )
        }
    }
}

class CcDiscoveryClient(
    private val http: OkHttpClient,
    private val cacheFile: File? = null,
    private val nowMs: () -> Long = System::currentTimeMillis,
) {
    @Volatile
    private var cached: CachedDescriptor? = null

    private data class CachedDescriptor(
        val baseUrl: String,
        val etag: String?,
        val fetchedAtMs: Long,
        val config: CcServerConfig,
    )

    fun resolve(instance: InstanceConfig, forceRefresh: Boolean = false): CcServerConfig {
        requireAllowedUrl(instance.baseUrl)
        val fallback = CcServerConfig.fallback(instance)
        val existing = cached?.takeIf { it.baseUrl == instance.baseUrl }
            ?: loadDiskCache(instance.baseUrl)
                ?.also { cached = it }

        val now = nowMs()
        if (!forceRefresh && existing != null && now - existing.fetchedAtMs < CACHE_TTL_MS) {
            return existing.config
        }

        val reqBuilder = Request.Builder()
            .url(instance.discoveryUrl)
            .header("Accept", "application/json")
            .applyCcAuth(instance)
        existing?.etag?.let { reqBuilder.header("If-None-Match", it) }

        return runCatching {
            http.newCall(reqBuilder.build()).execute().use { resp ->
                when (resp.code) {
                    304 -> {
                        val refreshed = existing!!.copy(fetchedAtMs = now)
                        cached = refreshed
                        saveDiskCache(refreshed)
                        refreshed.config
                    }
                    in 200..299 -> {
                        val body = resp.body?.string().orEmpty()
                        val parsed = parseDescriptor(JSONObject(body), instance)
                        val entry = CachedDescriptor(
                            baseUrl = instance.baseUrl,
                            etag = resp.header("ETag"),
                            fetchedAtMs = now,
                            config = parsed,
                        )
                        cached = entry
                        saveDiskCache(entry)
                        parsed
                    }
                    else -> existing?.config ?: fallback
                }
            }
        }.getOrElse {
            existing?.config ?: fallback
        }
    }

    internal fun parseDescriptor(root: JSONObject, instance: InstanceConfig): CcServerConfig {
        val version = root.optInt("spec_version", 1)
        if (version != 1) {
            error("Unsupported scout-upload spec_version: $version")
        }
        val fb = CcServerConfig.fallback(instance)
        fun endpoint(key: String, default: String): String {
            val raw = root.optString(key).ifBlank { default }
            requireAllowedUrl(raw)
            return raw
        }
        val scopes = root.optJSONArray("scopes_supported")?.toStringList() ?: fb.scopesSupported
        return CcServerConfig(
            name = root.optString("name").ifBlank { fb.name },
            termsUrl = root.optString("terms_url").ifBlank { null },
            privacyUrl = root.optString("privacy_url").ifBlank { null },
            contributionLicense = root.optString("contribution_license").ifBlank { null },
            photoLicense = root.optString("photo_license").ifBlank { null },
            authorizationEndpoint = endpoint("authorization_endpoint", fb.authorizationEndpoint),
            tokenEndpoint = endpoint("token_endpoint", fb.tokenEndpoint),
            revocationEndpoint = endpoint("revocation_endpoint", fb.revocationEndpoint),
            userinfoEndpoint = endpoint("userinfo_endpoint", fb.userinfoEndpoint),
            draftsEndpoint = endpoint("drafts_endpoint", fb.draftsEndpoint),
            photoUploadEndpoint = endpoint("photo_upload_endpoint", fb.photoUploadEndpoint),
            scopesSupported = scopes,
            maxPhotoBytes = root.optLong("max_photo_bytes", fb.maxPhotoBytes)
                .coerceAtLeast(1024L),
            maxPhotosPerDraft = root.optInt("max_photos_per_draft", fb.maxPhotosPerDraft)
                .coerceIn(1, 20),
            maxSegmentPoints = root.optInt("max_segment_points", fb.maxSegmentPoints)
                .coerceAtLeast(2),
        )
    }

    private fun loadDiskCache(baseUrl: String): CachedDescriptor? {
        val file = cacheFile ?: return null
        if (!file.isFile) return null
        return runCatching {
            val root = JSONObject(file.readText())
            if (root.optString("base_url") != baseUrl) return null
            val desc = root.getJSONObject("descriptor")
            val inst = InstanceConfig(
                instanceUrl = baseUrl,
                instanceName = desc.optString("name"),
            )
            CachedDescriptor(
                baseUrl = baseUrl,
                etag = root.optString("etag").ifBlank { null },
                fetchedAtMs = root.optLong("fetched_at_ms", 0L),
                config = parseDescriptor(desc, inst),
            )
        }.getOrNull()
    }

    private fun saveDiskCache(entry: CachedDescriptor) {
        val file = cacheFile ?: return
        runCatching {
            file.parentFile?.mkdirs()
            val c = entry.config
            val desc = JSONObject()
                .put("spec_version", 1)
                .put("name", c.name)
                .put("terms_url", c.termsUrl)
                .put("privacy_url", c.privacyUrl)
                .put("contribution_license", c.contributionLicense)
                .put("photo_license", c.photoLicense)
                .put("authorization_endpoint", c.authorizationEndpoint)
                .put("token_endpoint", c.tokenEndpoint)
                .put("revocation_endpoint", c.revocationEndpoint)
                .put("userinfo_endpoint", c.userinfoEndpoint)
                .put("drafts_endpoint", c.draftsEndpoint)
                .put("photo_upload_endpoint", c.photoUploadEndpoint)
                .put("scopes_supported", JSONArray(c.scopesSupported))
                .put("max_photo_bytes", c.maxPhotoBytes)
                .put("max_photos_per_draft", c.maxPhotosPerDraft)
                .put("max_segment_points", c.maxSegmentPoints)
            val wrapper = JSONObject()
                .put("base_url", entry.baseUrl)
                .put("etag", entry.etag)
                .put("fetched_at_ms", entry.fetchedAtMs)
                .put("descriptor", desc)
            file.writeText(wrapper.toString())
        }
    }

    private fun JSONArray.toStringList(): List<String> =
        (0 until length()).mapNotNull { i -> optString(i).takeIf { it.isNotBlank() } }

    companion object {
        private const val CACHE_TTL_MS = 24L * 60L * 60L * 1000L

        internal fun requireAllowedUrl(url: String) {
            val parsed = url.toHttpUrlOrNull() ?: error("Invalid URL: $url")
            val isLocalhost = parsed.host == "localhost" || parsed.host == "127.0.0.1" || parsed.host == "::1"
            if (parsed.scheme != "https" && !(parsed.scheme == "http" && isLocalhost)) {
                error("HTTPS required for server URL: $url")
            }
        }
    }
}

/**
 * Applies Cycling Commons authentication headers:
 * - **Production** (`basicAuthHeader == null`): `Authorization: Bearer <accessToken>` when authenticated.
 * - **Staging** (`basicAuthHeader != null`): `Authorization: Basic <base64>` on every request,
 *   plus `X-Scout-Token: <accessToken>` (no `Bearer ` prefix) when authenticated.
 */
internal fun Request.Builder.applyCcAuth(
    instance: InstanceConfig,
    accessToken: String? = null,
): Request.Builder {
    val basic = instance.basicAuthHeader
    if (basic != null) {
        header("Authorization", basic)
        if (!accessToken.isNullOrBlank()) {
            header("X-Scout-Token", accessToken)
        }
    } else if (!accessToken.isNullOrBlank()) {
        header("Authorization", "Bearer $accessToken")
    }
    return this
}

internal fun isBasicAuthChallenge(wwwAuthenticate: String?): Boolean =
    wwwAuthenticate?.trimStart()?.startsWith("Basic", ignoreCase = true) == true
