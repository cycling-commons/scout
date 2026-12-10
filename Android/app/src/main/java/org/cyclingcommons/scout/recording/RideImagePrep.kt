package org.cyclingcommons.scout.recording

import android.Manifest
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.media.ExifInterface
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.core.content.ContextCompat
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.roundToInt

data class PhotoExifMeta(
    val lat: Double? = null,
    val lon: Double? = null,
    val bearingDeg: Double? = null,
    val capturedAtMs: Long? = null,
)

/**
 * Prepares gallery and camera images for storage and upload.
 *
 * Original JPEG files within the upload byte limit are kept verbatim so EXIF metadata
 * (GPS, direction, DateTimeOriginal) reaches the server intact; the server strips EXIF
 * after reading it. Non-JPEG or oversized images are transcoded to JPEG with essential
 * EXIF tags copied over.
 */
object RideImagePrep {
    const val MAX_EDGE_PX = 2048
    const val JPEG_QUALITY = 85
    const val MAX_UPLOAD_BYTES = 15_728_640L

    private val EXIF_DATE_FMT: DateTimeFormatter =
        DateTimeFormatter.ofPattern("yyyy:MM:dd HH:mm:ss")
    private val GALLERY_FILE_FMT: DateTimeFormatter =
        DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss")

    /**
     * Saves a copy of a camera-captured JPEG (with its EXIF intact) into the phone's
     * shared `Pictures/Scout` gallery folder. No runtime storage permission is needed on
     * Android 10+ (API 29+). Returns true on success.
     */
    fun saveJpegToGallery(
        context: Context,
        jpegBytes: ByteArray,
        capturedAtMs: Long,
    ): Boolean = runCatching {
        val stamp = Instant.ofEpochMilli(capturedAtMs)
            .atZone(ZoneId.systemDefault())
            .format(GALLERY_FILE_FMT)
        val displayName = "Scout_$stamp.jpg"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, displayName)
                put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                put(MediaStore.Images.Media.DATE_TAKEN, capturedAtMs)
                put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/Scout")
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }
            val resolver = context.contentResolver
            val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                ?: return@runCatching false
            try {
                resolver.openOutputStream(uri)?.use { out ->
                    out.write(jpegBytes)
                } ?: run {
                    resolver.delete(uri, null, null)
                    return@runCatching false
                }
                val done = ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }
                resolver.update(uri, done, null, null)
                true
            } catch (e: Exception) {
                resolver.delete(uri, null, null)
                throw e
            }
        } else {
            val granted = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.WRITE_EXTERNAL_STORAGE,
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) return@runCatching false
            @Suppress("DEPRECATION")
            val dir = File(
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES),
                "Scout",
            ).apply { mkdirs() }
            File(dir, displayName).writeBytes(jpegBytes)
            true
        }
    }.getOrDefault(false)

    /**
     * Copies a `content://` or `file://` URI into [destFile] in a single open/read pass.
     *
     * On Android 10+ (API 29+), when [Manifest.permission.ACCESS_MEDIA_LOCATION] is granted,
     * attempts to resolve and open the original unredacted bytes via
     * [MediaStore.getMediaUri] + [MediaStore.setRequireOriginal], falling back to [uri].
     */
    fun copyUriToFile(context: Context, uri: Uri, destFile: File): File {
        destFile.parentFile?.mkdirs()
        if (uri.scheme == "file") {
            val src = File(uri.path ?: error("Missing file path"))
            src.copyTo(destFile, overwrite = true)
            return destFile
        }
        val opened = openOriginalInputStream(context, uri)
            ?: context.contentResolver.openInputStream(uri)
            ?: context.contentResolver.openAssetFileDescriptor(uri, "r")?.createInputStream()
            ?: error("Could not open picked image")
        opened.use { input ->
            destFile.outputStream().buffered().use { output ->
                input.copyTo(output)
            }
        }
        if (!destFile.isFile || destFile.length() == 0L) {
            error("Picked image was empty")
        }
        return destFile
    }

    private fun openOriginalInputStream(context: Context, uri: Uri): InputStream? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
        val granted = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.ACCESS_MEDIA_LOCATION,
        ) == PackageManager.PERMISSION_GRANTED
        if (!granted) return null

        val candidateUri = runCatching {
            when (uri.authority) {
                MediaStore.AUTHORITY -> MediaStore.setRequireOriginal(uri)
                "com.android.providers.media.documents" ->
                    MediaStore.getMediaUri(context, uri)?.let { MediaStore.setRequireOriginal(it) }
                else -> null
            }
        }.getOrNull() ?: return null

        return runCatching {
            context.contentResolver.openInputStream(candidateUri)
        }.getOrNull()
    }

    /** Returns true when [file] starts with the JPEG SOI marker (`FF D8`). */
    fun isJpegFile(file: File): Boolean {
        if (!file.isFile || file.length() < 3L) return false
        return runCatching {
            file.inputStream().use { inp ->
                val b0 = inp.read()
                val b1 = inp.read()
                b0 == 0xFF && b1 == 0xD8
            }
        }.getOrDefault(false)
    }

    /**
     * Returns bytes suitable for storing and uploading:
     * - If [sourceFile] is already a JPEG within [maxBytes], returns the **original bytes verbatim**
     *   so all EXIF metadata stays intact.
     * - Otherwise (HEIC/PNG/WebP or JPEG larger than [maxBytes]), transcodes/scales to JPEG and
     *   copies essential EXIF metadata (GPS, direction, DateTimeOriginal) onto the output.
     */
    fun prepareJpegForStorage(sourceFile: File, maxBytes: Long = MAX_UPLOAD_BYTES): ByteArray {
        if (isJpegFile(sourceFile) && sourceFile.length() in 1L..maxBytes) {
            return sourceFile.readBytes()
        }
        val compressed = compressFile(sourceFile)
        val tmpOut = File(sourceFile.parentFile ?: File("."), "transcoded_${System.nanoTime()}.jpg")
        return try {
            tmpOut.writeBytes(compressed)
            copyEssentialExif(sourceFile, tmpOut)
            tmpOut.readBytes()
        } finally {
            tmpOut.delete()
        }
    }

    /**
     * Embeds GPS, camera direction (`GPSImgDirection`), and `DateTimeOriginal` into a camera-captured
     * JPEG when those tags are missing, without re-encoding image pixels.
     */
    fun embedMissingExif(
        jpegFile: File,
        capturedAtMs: Long,
        lat: Double?,
        lon: Double?,
        bearingDeg: Double?,
    ) {
        if (!isJpegFile(jpegFile)) return
        runCatching {
            val exif = ExifInterface(jpegFile.absolutePath)
            var dirty = false

            val existingLatLon = FloatArray(2)
            val hasGps = exif.getLatLong(existingLatLon) &&
                isValidGpsCoord(existingLatLon[0].toDouble(), existingLatLon[1].toDouble())
            if (!hasGps && lat != null && lon != null && isValidGpsCoord(lat, lon)) {
                exif.setAttribute(ExifInterface.TAG_GPS_LATITUDE, formatExifDms(abs(lat)))
                exif.setAttribute(ExifInterface.TAG_GPS_LATITUDE_REF, if (lat >= 0.0) "N" else "S")
                exif.setAttribute(ExifInterface.TAG_GPS_LONGITUDE, formatExifDms(abs(lon)))
                exif.setAttribute(ExifInterface.TAG_GPS_LONGITUDE_REF, if (lon >= 0.0) "E" else "W")
                dirty = true
            }

            if (exif.getAttribute(ExifInterface.TAG_GPS_IMG_DIRECTION).isNullOrBlank() &&
                bearingDeg != null && bearingDeg.isFinite()
            ) {
                val norm = ((bearingDeg % 360.0) + 360.0) % 360.0
                val tenths = (norm * 10.0).roundToInt()
                exif.setAttribute(ExifInterface.TAG_GPS_IMG_DIRECTION, "$tenths/10")
                exif.setAttribute(ExifInterface.TAG_GPS_IMG_DIRECTION_REF, "T")
                dirty = true
            }

            if (exif.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL).isNullOrBlank()) {
                val (dt, offset) = formatExifDateTime(capturedAtMs)
                exif.setAttribute(ExifInterface.TAG_DATETIME_ORIGINAL, dt)
                exif.setAttribute(ExifInterface.TAG_DATETIME, dt)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    exif.setAttribute(ExifInterface.TAG_OFFSET_TIME_ORIGINAL, offset)
                }
                dirty = true
            }

            if (dirty) exif.saveAttributes()
        }
    }

    private fun copyEssentialExif(srcFile: File, dstFile: File) {
        runCatching {
            val src = ExifInterface(srcFile.absolutePath)
            val dst = ExifInterface(dstFile.absolutePath)
            val tags = buildList {
                add(ExifInterface.TAG_GPS_LATITUDE)
                add(ExifInterface.TAG_GPS_LATITUDE_REF)
                add(ExifInterface.TAG_GPS_LONGITUDE)
                add(ExifInterface.TAG_GPS_LONGITUDE_REF)
                add(ExifInterface.TAG_GPS_ALTITUDE)
                add(ExifInterface.TAG_GPS_ALTITUDE_REF)
                add(ExifInterface.TAG_GPS_IMG_DIRECTION)
                add(ExifInterface.TAG_GPS_IMG_DIRECTION_REF)
                add(ExifInterface.TAG_DATETIME_ORIGINAL)
                add(ExifInterface.TAG_DATETIME)
                add(ExifInterface.TAG_DATETIME_DIGITIZED)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    add(ExifInterface.TAG_OFFSET_TIME_ORIGINAL)
                }
            }
            var dirty = false
            for (tag in tags) {
                val v = src.getAttribute(tag)
                if (!v.isNullOrBlank()) {
                    dst.setAttribute(tag, v)
                    dirty = true
                }
            }
            if (dirty) dst.saveAttributes()
        }
    }

    /** Extract GPS coordinates, camera direction (`GPSImgDirection`), and `DateTimeOriginal` from EXIF. */
    fun readExifMeta(file: File): PhotoExifMeta = runCatching {
        val exif = ExifInterface(file.absolutePath)
        val latLong = FloatArray(2)
        val hasLatLong = exif.getLatLong(latLong) &&
            isValidGpsCoord(latLong[0].toDouble(), latLong[1].toDouble())
        val dirRaw = exif.getAttribute(ExifInterface.TAG_GPS_IMG_DIRECTION)
        val bearing = parseExifRational(dirRaw)?.takeIf { it.isFinite() }?.let { deg ->
            val mod = deg % 360.0
            if (mod < 0.0) mod + 360.0 else mod
        }
        val dtRaw = exif.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL)
            ?: exif.getAttribute(ExifInterface.TAG_DATETIME)
        val offsetRaw = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            exif.getAttribute(ExifInterface.TAG_OFFSET_TIME_ORIGINAL)
        } else {
            null
        }
        PhotoExifMeta(
            lat = if (hasLatLong) latLong[0].toDouble() else null,
            lon = if (hasLatLong) latLong[1].toDouble() else null,
            bearingDeg = bearing,
            capturedAtMs = parseExifDateTimeMs(dtRaw, offsetRaw),
        )
    }.getOrDefault(PhotoExifMeta())

    internal fun isValidGpsCoord(lat: Double, lon: Double): Boolean {
        if (!lat.isFinite() || !lon.isFinite()) return false
        if (abs(lat) > 90.0 || abs(lon) > 180.0) return false
        // Reject redacted/uninitialized EXIF "Null Island" (0.0, 0.0)
        if (abs(lat) < 1e-5 && abs(lon) < 1e-5) return false
        return true
    }

    internal fun formatExifDms(absDegrees: Double): String {
        val deg = floor(absDegrees).toInt()
        val minFloat = (absDegrees - deg) * 60.0
        val min = floor(minFloat).toInt()
        val secScaled = ((minFloat - min) * 60.0 * 10_000.0).roundToInt()
        return "$deg/1,$min/1,$secScaled/10000"
    }

    internal fun formatExifDateTime(epochMs: Long, zone: ZoneId = ZoneId.systemDefault()): Pair<String, String> {
        val zdt = Instant.ofEpochMilli(epochMs).atZone(zone)
        val dt = zdt.format(EXIF_DATE_FMT)
        val offset = zdt.offset.id.let { if (it == "Z") "+00:00" else it }
        return dt to offset
    }

    internal fun parseExifDateTimeMs(
        dateTimeRaw: String?,
        offsetRaw: String? = null,
        fallbackZone: ZoneId = ZoneId.systemDefault(),
    ): Long? {
        val trimmed = dateTimeRaw?.trim()?.takeIf { it.length >= 19 } ?: return null
        return runCatching {
            val ldt = LocalDateTime.parse(trimmed.substring(0, 19), EXIF_DATE_FMT)
            val zone: ZoneId = offsetRaw?.trim()?.takeIf { it.isNotEmpty() }
                ?.let { runCatching { ZoneOffset.of(it) }.getOrNull() }
                ?: fallbackZone
            ldt.atZone(zone).toInstant().toEpochMilli()
        }.getOrNull()
    }

    fun compressToJpeg(context: Context, uri: Uri): ByteArray {
        if (uri.scheme == "file") {
            val path = uri.path ?: error("Could not open image")
            return compressFile(File(path))
        }
        val tmp = File(context.cacheDir, "camera/pick_${System.nanoTime()}.tmp")
        return try {
            copyUriToFile(context, uri, tmp)
            compressFile(tmp)
        } finally {
            tmp.delete()
        }
    }

    fun compressFile(file: File): ByteArray {
        if (Build.VERSION.SDK_INT >= 28) {
            val decoded = runCatching { compressWithImageDecoder(file) }.getOrNull()
            if (decoded != null) return decoded
        }
        return compressWithBitmapFactory(file)
    }

    private fun compressWithImageDecoder(file: File): ByteArray {
        val source = ImageDecoder.createSource(file)
        val bitmap = ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            val w = info.size.width
            val h = info.size.height
            val longest = max(w, h)
            if (longest > MAX_EDGE_PX) {
                val scale = MAX_EDGE_PX.toFloat() / longest.toFloat()
                decoder.setTargetSize(
                    (w * scale).roundToInt().coerceAtLeast(1),
                    (h * scale).roundToInt().coerceAtLeast(1),
                )
            }
        }
        try {
            val out = ByteArrayOutputStream()
            if (!bitmap.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, out)) {
                error("Could not compress image")
            }
            return out.toByteArray()
        } finally {
            bitmap.recycle()
        }
    }

    private fun compressWithBitmapFactory(file: File): ByteArray {
        val orientation = runCatching {
            ExifInterface(file.absolutePath).getAttributeInt(
                ExifInterface.TAG_ORIENTATION,
                ExifInterface.ORIENTATION_NORMAL,
            )
        }.getOrNull() ?: ExifInterface.ORIENTATION_NORMAL

        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        val width = bounds.outWidth
        val height = bounds.outHeight
        if (width <= 0 || height <= 0) error("Could not decode image")
        val decode = BitmapFactory.Options().apply {
            inSampleSize = sampleSize(width, height, MAX_EDGE_PX)
        }
        val bitmap = BitmapFactory.decodeFile(file.absolutePath, decode)
            ?: error("Could not decode image")
        return compressBitmap(bitmap, orientation)
    }

    private fun compressBitmap(bitmap: Bitmap, orientation: Int): ByteArray {
        val oriented = applyExifOrientation(bitmap, orientation)
        try {
            val scaled = scaleToMax(oriented, MAX_EDGE_PX)
            try {
                val out = ByteArrayOutputStream()
                if (!scaled.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, out)) {
                    error("Could not compress image")
                }
                return out.toByteArray()
            } finally {
                if (scaled !== oriented) scaled.recycle()
            }
        } finally {
            if (oriented !== bitmap) oriented.recycle()
            bitmap.recycle()
        }
    }

    private fun applyExifOrientation(bitmap: Bitmap, orientation: Int): Bitmap {
        val matrix = Matrix()
        when (orientation) {
            ExifInterface.ORIENTATION_ROTATE_90 -> matrix.postRotate(90f)
            ExifInterface.ORIENTATION_ROTATE_180 -> matrix.postRotate(180f)
            ExifInterface.ORIENTATION_ROTATE_270 -> matrix.postRotate(270f)
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.postScale(-1f, 1f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.postScale(1f, -1f)
            ExifInterface.ORIENTATION_TRANSPOSE -> {
                matrix.postRotate(90f)
                matrix.postScale(-1f, 1f)
            }
            ExifInterface.ORIENTATION_TRANSVERSE -> {
                matrix.postRotate(270f)
                matrix.postScale(-1f, 1f)
            }
            else -> return bitmap
        }
        return Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
    }

    internal fun parseExifRational(raw: String?): Double? {
        if (raw.isNullOrBlank()) return null
        val trimmed = raw.trim()
        val slash = trimmed.indexOf('/')
        if (slash < 0) return trimmed.toDoubleOrNull()
        val num = trimmed.substring(0, slash).toDoubleOrNull() ?: return null
        val den = trimmed.substring(slash + 1).toDoubleOrNull() ?: return null
        return if (den == 0.0) null else num / den
    }

    internal fun sampleSize(width: Int, height: Int, maxEdge: Int): Int {
        var sample = 1
        var longest = max(width, height)
        while (longest / 2 >= maxEdge) {
            longest /= 2
            sample *= 2
        }
        return sample
    }

    private fun scaleToMax(bitmap: Bitmap, maxEdge: Int): Bitmap {
        val longest = max(bitmap.width, bitmap.height)
        if (longest <= maxEdge) return bitmap
        val scale = maxEdge.toFloat() / longest.toFloat()
        val w = (bitmap.width * scale).roundToInt().coerceAtLeast(1)
        val h = (bitmap.height * scale).roundToInt().coerceAtLeast(1)
        return Bitmap.createScaledBitmap(bitmap, w, h, true)
    }
}
