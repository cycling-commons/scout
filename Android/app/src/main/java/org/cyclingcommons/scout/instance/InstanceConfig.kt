package org.cyclingcommons.scout.instance

import android.content.Context
import org.json.JSONObject

/** Which Atlas instance this build is wired to. Bundled from Android/.env.* at compile time. */
data class InstanceConfig(
    val instanceUrl: String,
    val instanceName: String,
    val oauthClientId: String = DEFAULT_CLIENT_ID,
    /**
     * Optional `Basic <base64>` header for staging htpasswd protection.
     * Only ever bundled in the `staging` build type — always null in production.
     */
    val basicAuthHeader: String? = null,
) {
    /** Base URL with no trailing slash — safe to append `/.well-known/scout-upload.json`. */
    val baseUrl: String get() = instanceUrl.trimEnd('/')

    /** Browser review page: choose or drop a FIT / Scout zip. */
    val reviewUrl: String get() = "$baseUrl/scout/review"

    /** Browser Scout inbox where uploaded drafts are finished. */
    val inboxUrl: String get() = "$baseUrl/scout/inbox"

    /** Discovery descriptor URL. */
    val discoveryUrl: String get() = "$baseUrl/.well-known/scout-upload.json"

    companion object {
        const val DEFAULT_CLIENT_ID = "scout-android"
    }
}

/** Loads `assets/instance.json` (see Android/.env.example). */
object InstanceConfigLoader {
    private const val ASSET = "instance.json"

    fun load(context: Context): InstanceConfig? = runCatching {
        context.assets.open(ASSET).use { stream ->
            parse(JSONObject(stream.readBytes().decodeToString()))
        }
    }.getOrNull()

    internal fun parse(root: JSONObject): InstanceConfig = InstanceConfig(
        instanceUrl = root.getString("instance_url"),
        instanceName = root.getString("instance_name"),
        oauthClientId = root.optString("oauth_client_id").ifBlank { InstanceConfig.DEFAULT_CLIENT_ID },
        basicAuthHeader = root.optString("basic_auth").ifBlank { null },
    )
}
