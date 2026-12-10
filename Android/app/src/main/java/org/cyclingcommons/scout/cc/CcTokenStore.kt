package org.cyclingcommons.scout.cc

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import org.json.JSONObject
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

data class CcAuthSession(
    val accessToken: String,
    val refreshToken: String,
    val expiresAtMs: Long,
    val userId: String? = null,
    val displayName: String? = null,
)

data class PendingPkce(
    val state: String,
    val codeVerifier: String,
    val redirectUri: String,
    val createdAtMs: Long,
)

/** Abstraction for token persistence so unit tests can use an in-memory store. */
interface CcTokenStore {
    fun loadSession(): CcAuthSession?
    fun saveSession(session: CcAuthSession)
    fun clearSession()

    fun loadPendingPkce(): PendingPkce?
    fun savePendingPkce(pkce: PendingPkce)
    fun clearPendingPkce()
}

/**
 * Hardware/Android Keystore-backed AES-256-GCM encrypted file store for OAuth tokens.
 * Tokens are never written in plaintext, never stored in SharedPreferences, and never logged.
 */
class KeystoreCcTokenStore(context: Context) : CcTokenStore {
    private val sessionFile = File(context.applicationContext.filesDir, "cc_auth.enc")
    private val pkceFile = File(context.applicationContext.filesDir, "cc_pkce.enc")

    override fun loadSession(): CcAuthSession? = readEncryptedJson(sessionFile)?.let { obj ->
        val access = obj.optString("access_token")
        val refresh = obj.optString("refresh_token")
        if (access.isBlank() || refresh.isBlank()) return null
        CcAuthSession(
            accessToken = access,
            refreshToken = refresh,
            expiresAtMs = obj.optLong("expires_at_ms", 0L),
            userId = obj.optString("user_id").ifBlank { null },
            displayName = obj.optString("display_name").ifBlank { null },
        )
    }

    override fun saveSession(session: CcAuthSession) {
        val obj = JSONObject()
            .put("access_token", session.accessToken)
            .put("refresh_token", session.refreshToken)
            .put("expires_at_ms", session.expiresAtMs)
            .put("user_id", session.userId)
            .put("display_name", session.displayName)
        writeEncryptedJson(sessionFile, obj)
    }

    override fun clearSession() {
        sessionFile.delete()
    }

    override fun loadPendingPkce(): PendingPkce? = readEncryptedJson(pkceFile)?.let { obj ->
        val state = obj.optString("state")
        val verifier = obj.optString("code_verifier")
        val redirect = obj.optString("redirect_uri")
        if (state.isBlank() || verifier.isBlank() || redirect.isBlank()) return null
        PendingPkce(
            state = state,
            codeVerifier = verifier,
            redirectUri = redirect,
            createdAtMs = obj.optLong("created_at_ms", 0L),
        )
    }

    override fun savePendingPkce(pkce: PendingPkce) {
        val obj = JSONObject()
            .put("state", pkce.state)
            .put("code_verifier", pkce.codeVerifier)
            .put("redirect_uri", pkce.redirectUri)
            .put("created_at_ms", pkce.createdAtMs)
        writeEncryptedJson(pkceFile, obj)
    }

    override fun clearPendingPkce() {
        pkceFile.delete()
    }

    private fun writeEncryptedJson(file: File, json: JSONObject) {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
        val iv = cipher.iv
        val ciphertext = cipher.doFinal(json.toString().toByteArray(Charsets.UTF_8))
        val combined = ByteArray(1 + iv.size + ciphertext.size)
        combined[0] = iv.size.toByte()
        System.arraycopy(iv, 0, combined, 1, iv.size)
        System.arraycopy(ciphertext, 0, combined, 1 + iv.size, ciphertext.size)
        file.parentFile?.mkdirs()
        val tmp = File(file.parentFile, "${file.name}.tmp")
        tmp.writeBytes(combined)
        if (!tmp.renameTo(file)) {
            file.writeBytes(combined)
            tmp.delete()
        }
    }

    private fun readEncryptedJson(file: File): JSONObject? {
        if (!file.isFile) return null
        return runCatching {
            val bytes = file.readBytes()
            if (bytes.size < 2) return null
            val ivLen = bytes[0].toInt() and 0xFF
            if (ivLen <= 0 || bytes.size <= 1 + ivLen) return null
            val iv = bytes.copyOfRange(1, 1 + ivLen)
            val ciphertext = bytes.copyOfRange(1 + ivLen, bytes.size)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(GCM_TAG_BITS, iv))
            val plain = cipher.doFinal(ciphertext).toString(Charsets.UTF_8)
            JSONObject(plain)
        }.getOrNull()
    }

    private fun getOrCreateKey(): SecretKey {
        val ks = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
        (ks.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE_PROVIDER)
        val spec = KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        gen.init(spec)
        return gen.generateKey()
    }

    private companion object {
        const val KEYSTORE_PROVIDER = "AndroidKeyStore"
        const val KEY_ALIAS = "scout_cc_tokens_v1"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val GCM_TAG_BITS = 128
    }
}
