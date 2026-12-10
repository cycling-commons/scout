package org.cyclingcommons.scout.cc

import android.content.Context
import org.json.JSONObject
import java.io.File

data class SentInboxRecord(
    val sentAtMs: Long,
    val draftsSent: Int,
    val photosSent: Int,
    val webUrl: String,
)

/**
 * Local-only bookkeeping of what this phone has sent to the Cycling Commons Scout inbox.
 * Never polls CC for review state — only stores the returned `web_url` so the rider
 * can jump straight to their inbox.
 */
class CcSentStore(private val file: File) {
    constructor(context: Context) : this(File(context.applicationContext.filesDir, "cc_sent.json"))

    fun get(key: String): SentInboxRecord? = loadAll()[key]

    fun loadAll(): Map<String, SentInboxRecord> {
        if (!file.isFile) return emptyMap()
        return runCatching {
            val root = JSONObject(file.readText())
            val map = LinkedHashMap<String, SentInboxRecord>()
            val keys = root.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val obj = root.optJSONObject(k) ?: continue
                map[k] = SentInboxRecord(
                    sentAtMs = obj.optLong("sent_at_ms"),
                    draftsSent = obj.optInt("drafts_sent"),
                    photosSent = obj.optInt("photos_sent"),
                    webUrl = obj.optString("web_url"),
                )
            }
            map
        }.getOrDefault(emptyMap())
    }

    fun record(key: String, entry: SentInboxRecord) {
        val all = loadAll().toMutableMap()
        all[key] = entry
        val root = JSONObject()
        for ((k, v) in all) {
            root.put(
                k,
                JSONObject()
                    .put("sent_at_ms", v.sentAtMs)
                    .put("drafts_sent", v.draftsSent)
                    .put("photos_sent", v.photosSent)
                    .put("web_url", v.webUrl),
            )
        }
        file.parentFile?.mkdirs()
        file.writeText(root.toString())
    }

    fun remove(key: String) {
        val all = loadAll().toMutableMap()
        if (all.remove(key) != null) {
            val root = JSONObject()
            for ((k, v) in all) {
                root.put(
                    k,
                    JSONObject()
                        .put("sent_at_ms", v.sentAtMs)
                        .put("drafts_sent", v.draftsSent)
                        .put("photos_sent", v.photosSent)
                        .put("web_url", v.webUrl),
                )
            }
            file.writeText(root.toString())
        }
    }

    companion object {
        fun rideKey(fitFileName: String): String = "ride:$fitFileName"
        fun photoKey(photoId: String): String = "photo:$photoId"
        fun ridePhotoKey(fitFileName: String, photoId: String): String = "ridephoto:$fitFileName:$photoId"
    }
}
