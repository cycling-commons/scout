package org.cyclingcommons.scout.recording

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * One captured photo, stored either next to a ride FIT (`files/rides/<stem>/`) or in
 * the standalone photos directory (`files/photos/`). Field names are the future
 * authenticated-upload payload — keep them stable.
 */
data class RidePhoto(
    val id: String,
    val fileName: String,
    val file: File,
    val capturedAtMs: Long,
    val lat: Double?,
    val lon: Double?,
    val accuracyM: Double?,
    val bearingDeg: Double? = null,
    val title: String = "",
    val note: String = "",
) {
    /** Backwards-compatible alias for callers expecting the previous single-field name. */
    val caption: String get() = note
}

/**
 * On-device photo sidecar: `<dir>/photos.json` + JPEGs.
 * - Ride photos live in `files/rides/<stem>/` and export in the Scout ride bundle ([RideZipPackager]).
 * - Standalone photos (taken outside a recording) live in `files/photos/`.
 */
object RidePhotoStore {
    const val MANIFEST_NAME = "photos.json"
    const val TITLE_MAX = 120
    const val NOTE_MAX = 300
    const val CAPTION_MAX = 200

    fun standaloneDir(context: Context): File =
        File(context.filesDir, "photos")

    fun companionDir(fitFile: File): File =
        File(requireNotNull(fitFile.parentFile), stem(fitFile))

    fun stem(fitFile: File): String =
        fitFile.name
            .removeSuffix(".fit")
            .removeSuffix(".FIT")

    fun count(fitFile: File): Int = countInDir(companionDir(fitFile))

    fun list(fitFile: File): List<RidePhoto> = listInDir(companionDir(fitFile))

    fun countStandalone(context: Context): Int = countInDir(standaloneDir(context))

    fun listStandalone(context: Context): List<RidePhoto> = listInDir(standaloneDir(context))

    fun countInDir(dir: File): Int = listInDir(dir).size

    fun listInDir(dir: File): List<RidePhoto> {
        val manifest = File(dir, MANIFEST_NAME)
        if (!manifest.isFile) return emptyList()
        return runCatching { parseManifest(manifest.readText(), dir) }
            .getOrDefault(emptyList())
            .filter { it.file.isFile }
    }

    fun addPreparedJpeg(
        fitFile: File,
        jpegBytes: ByteArray,
        capturedAtMs: Long,
        lat: Double?,
        lon: Double?,
        accuracyM: Double?,
        caption: String = "",
        bearingDeg: Double? = null,
        title: String = "",
        note: String = caption,
    ): RidePhoto = addPreparedJpegToDir(
        dir = companionDir(fitFile),
        jpegBytes = jpegBytes,
        capturedAtMs = capturedAtMs,
        lat = lat,
        lon = lon,
        accuracyM = accuracyM,
        bearingDeg = bearingDeg,
        title = title,
        note = note,
    )

    fun addStandaloneJpeg(
        context: Context,
        jpegBytes: ByteArray,
        capturedAtMs: Long,
        lat: Double?,
        lon: Double?,
        accuracyM: Double?,
        bearingDeg: Double? = null,
        title: String = "",
        note: String = "",
    ): RidePhoto = addPreparedJpegToDir(
        dir = standaloneDir(context),
        jpegBytes = jpegBytes,
        capturedAtMs = capturedAtMs,
        lat = lat,
        lon = lon,
        accuracyM = accuracyM,
        bearingDeg = bearingDeg,
        title = title,
        note = note,
    )

    fun addPreparedJpegToDir(
        dir: File,
        jpegBytes: ByteArray,
        capturedAtMs: Long,
        lat: Double?,
        lon: Double?,
        accuracyM: Double?,
        bearingDeg: Double? = null,
        title: String = "",
        note: String = "",
    ): RidePhoto {
        dir.mkdirs()
        val existing = listInDir(dir)
        val next = nextId(existing)
        val fileName = "$next.jpg"
        val jpeg = File(dir, fileName)
        jpeg.writeBytes(jpegBytes)
        val photo = RidePhoto(
            id = next,
            fileName = fileName,
            file = jpeg,
            capturedAtMs = capturedAtMs,
            lat = lat,
            lon = lon,
            accuracyM = accuracyM,
            bearingDeg = bearingDeg?.let(::normalizeBearing),
            title = title.trim().take(TITLE_MAX),
            note = note.trim().take(NOTE_MAX),
        )
        writeManifest(dir, existing + photo)
        return photo
    }

    fun updatePhotoMeta(
        fitFile: File,
        photoId: String,
        title: String,
        note: String,
    ): RidePhoto? = updateMetaInDir(companionDir(fitFile), photoId, title, note)

    fun updateStandaloneMeta(
        context: Context,
        photoId: String,
        title: String,
        note: String,
    ): RidePhoto? = updateMetaInDir(standaloneDir(context), photoId, title, note)

    fun updateMetaInDir(
        dir: File,
        photoId: String,
        title: String,
        note: String,
    ): RidePhoto? {
        val existing = listInDir(dir)
        var updated: RidePhoto? = null
        val next = existing.map { photo ->
            if (photo.id == photoId) {
                photo.copy(
                    title = title.trim().take(TITLE_MAX),
                    note = note.trim().take(NOTE_MAX),
                ).also { updated = it }
            } else {
                photo
            }
        }
        if (updated != null) {
            writeManifest(dir, next)
        }
        return updated
    }

    fun deletePhoto(fitFile: File, photoId: String): Boolean =
        deletePhotoInDir(companionDir(fitFile), photoId)

    fun deleteStandalonePhoto(context: Context, photoId: String): Boolean =
        deletePhotoInDir(standaloneDir(context), photoId)

    fun deletePhotoInDir(dir: File, photoId: String): Boolean {
        val existing = listInDir(dir)
        val target = existing.firstOrNull { it.id == photoId } ?: return false
        target.file.delete()
        val remaining = existing.filterNot { it.id == photoId }
        if (remaining.isEmpty()) {
            File(dir, MANIFEST_NAME).delete()
            dir.delete()
        } else {
            writeManifest(dir, remaining)
        }
        return true
    }

    fun deleteCompanion(fitFile: File): Boolean {
        val dir = companionDir(fitFile)
        if (!dir.exists()) return true
        dir.walkBottomUp().forEach { child ->
            if (child != dir) child.delete()
        }
        return dir.delete() || !dir.exists()
    }

    internal fun encodeManifest(photos: List<RidePhoto>): String {
        val array = JSONArray()
        for (photo in photos) {
            val obj = JSONObject()
            obj.put("id", photo.id)
            obj.put("file", photo.fileName)
            obj.put("capturedAtMs", photo.capturedAtMs)
            if (photo.lat != null) obj.put("lat", photo.lat)
            if (photo.lon != null) obj.put("lon", photo.lon)
            if (photo.accuracyM != null) obj.put("accuracyM", photo.accuracyM)
            if (photo.bearingDeg != null) obj.put("bearingDeg", photo.bearingDeg)
            obj.put("title", photo.title)
            obj.put("note", photo.note)
            array.put(obj)
        }
        return JSONObject().put("photos", array).toString()
    }

    internal fun parseManifest(json: String, dir: File): List<RidePhoto> {
        val root = JSONObject(json)
        val array = root.optJSONArray("photos") ?: return emptyList()
        val photos = ArrayList<RidePhoto>(array.length())
        for (i in 0 until array.length()) {
            val obj = array.optJSONObject(i) ?: continue
            val id = obj.optString("id")
            if (id.isBlank()) continue
            val fileName = obj.optString("file").ifBlank { "$id.jpg" }
            val note = if (obj.has("note")) obj.optString("note") else obj.optString("caption")
            photos += RidePhoto(
                id = id,
                fileName = fileName,
                file = File(dir, fileName),
                capturedAtMs = obj.optLong("capturedAtMs"),
                lat = obj.optionalDouble("lat"),
                lon = obj.optionalDouble("lon"),
                accuracyM = obj.optionalDouble("accuracyM"),
                bearingDeg = obj.optionalDouble("bearingDeg")?.let(::normalizeBearing),
                title = obj.optString("title"),
                note = note,
            )
        }
        return photos
    }

    private fun normalizeBearing(deg: Double): Double {
        val mod = deg % 360.0
        return if (mod < 0.0) mod + 360.0 else mod
    }

    private fun writeManifest(dir: File, photos: List<RidePhoto>) {
        File(dir, MANIFEST_NAME).writeText(encodeManifest(photos))
    }

    private fun nextId(existing: List<RidePhoto>): String {
        val max = existing.mapNotNull { photo ->
            photo.id.removePrefix("p_").toIntOrNull()
        }.maxOrNull() ?: 0
        return "p_%03d".format(max + 1)
    }

    private fun JSONObject.optionalDouble(key: String): Double? =
        if (has(key) && !isNull(key)) optDouble(key).takeUnless { it.isNaN() } else null
}
