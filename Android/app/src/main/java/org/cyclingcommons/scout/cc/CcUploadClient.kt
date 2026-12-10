package org.cyclingcommons.scout.cc

import kotlinx.coroutines.delay
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.cyclingcommons.scout.instance.InstanceConfig
import org.cyclingcommons.scout.recording.RidePhoto
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.math.BigDecimal
import java.math.RoundingMode
import java.security.MessageDigest
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

data class CcUploadedPhoto(
    val id: String,
    val status: String,
)

data class CcCreatedDraft(
    val id: String,
    val status: String,
    val webUrl: String,
)

sealed interface CcUploadOutcome<out T> {
    data class Success<T>(val value: T) : CcUploadOutcome<T>
    data class AuthRequired(val message: String) : CcUploadOutcome<Nothing>
    data class ActionRequired(
        val errorCode: String,
        val message: String,
        val actionUrl: String?,
    ) : CcUploadOutcome<Nothing>
    data class Failed(
        val httpCode: Int?,
        val errorCode: String?,
        val message: String,
        val retryable: Boolean,
    ) : CcUploadOutcome<Nothing>
}

data class CcBatchProgress(
    val phase: String,
    val completed: Int,
    val total: Int,
)

data class CcBatchResult(
    val draftsSent: Int,
    val photosSent: Int,
    val firstWebUrl: String?,
    val error: CcUploadOutcome<Nothing>? = null,
)

/**
 * Direct authenticated upload client for Cycling Commons:
 * - `POST /v1/photos` (multipart/form-data, `202 Accepted` or `409 duplicate`)
 * - `POST /v1/scout/drafts` (application/json, `201 Created` or `409 duplicate`)
 *
 * Every request sends `Authorization: Bearer`, `Scout-Client: android/<version>`,
 * and `Idempotency-Key: <lowercase hex SHA-256>`.
 */
class CcUploadClient(
    private val http: OkHttpClient,
    private val discovery: CcDiscoveryClient,
    private val auth: CcAuthManager,
    private val scoutClientHeader: String,
    private val sleepMs: suspend (Long) -> Unit = { delay(it) },
) {
    /**
     * Uploads all photos first (`POST /v1/photos`), then submits each draft (`POST /v1/scout/drafts`).
     * Stops immediately on auth/consent errors so the rider can sign in or accept terms/licence.
     */
    suspend fun sendDrafts(
        instance: InstanceConfig,
        drafts: List<ScoutDraftItem>,
        onProgress: (CcBatchProgress) -> Unit = {},
    ): CcBatchResult {
        val server = discovery.resolve(instance)
        val totalPhotos = drafts.sumOf { it.photos.size }
        val totalSteps = totalPhotos + drafts.size
        var completedSteps = 0
        var photosSent = 0
        var draftsSent = 0
        var firstWebUrl: String? = null

        for (draft in drafts) {
            val uploadedPhotoIds = ArrayList<String>(draft.photos.size)
            for (photo in draft.photos.take(server.maxPhotosPerDraft)) {
                onProgress(CcBatchProgress("Uploading photo ${photosSent + 1} of $totalPhotos…", completedSteps, totalSteps))
                val lat = when (draft) {
                    is ScoutDraftItem.PhotoOnly -> photo.lat ?: draft.lat
                    else -> draft.lat
                }
                val lon = when (draft) {
                    is ScoutDraftItem.PhotoOnly -> photo.lon ?: draft.lon
                    else -> draft.lon
                }
                when (val photoRes = uploadPhoto(instance, server, photo, lat, lon)) {
                    is CcUploadOutcome.Success -> {
                        uploadedPhotoIds += photoRes.value.id
                        photosSent++
                        completedSteps++
                    }
                    is CcUploadOutcome.AuthRequired ->
                        return CcBatchResult(draftsSent, photosSent, firstWebUrl, photoRes)
                    is CcUploadOutcome.ActionRequired ->
                        return CcBatchResult(draftsSent, photosSent, firstWebUrl, photoRes)
                    is CcUploadOutcome.Failed ->
                        return CcBatchResult(draftsSent, photosSent, firstWebUrl, photoRes)
                }
            }

            onProgress(CcBatchProgress("Sending draft ${draftsSent + 1} of ${drafts.size}…", completedSteps, totalSteps))
            when (val draftRes = createDraft(instance, server, draft, uploadedPhotoIds)) {
                is CcUploadOutcome.Success -> {
                    if (firstWebUrl == null) firstWebUrl = draftRes.value.webUrl
                    draftsSent++
                    completedSteps++
                }
                is CcUploadOutcome.AuthRequired ->
                    return CcBatchResult(draftsSent, photosSent, firstWebUrl, draftRes)
                is CcUploadOutcome.ActionRequired ->
                    return CcBatchResult(draftsSent, photosSent, firstWebUrl, draftRes)
                is CcUploadOutcome.Failed ->
                    return CcBatchResult(draftsSent, photosSent, firstWebUrl, draftRes)
            }
        }
        onProgress(CcBatchProgress("Done", totalSteps, totalSteps))
        return CcBatchResult(
            draftsSent = draftsSent,
            photosSent = photosSent,
            firstWebUrl = firstWebUrl ?: instance.inboxUrl,
        )
    }

    suspend fun uploadPhoto(
        instance: InstanceConfig,
        server: CcServerConfig,
        photo: RidePhoto,
        lat: Double,
        lon: Double,
    ): CcUploadOutcome<CcUploadedPhoto> {
        if (!photo.file.isFile) {
            return CcUploadOutcome.Failed(null, "missing_file", "Photo file is missing on this phone.", retryable = false)
        }
        val bytes = photo.file.readBytes()
        if (bytes.size.toLong() > server.maxPhotoBytes) {
            return CcUploadOutcome.Failed(
                413,
                "payload_too_large",
                "Photo exceeds the ${server.maxPhotoBytes / (1024 * 1024)} MB limit.",
                retryable = false,
            )
        }
        val idempotencyKey = sha256Hex(bytes)

        return executeAuthorized(
            instance = instance,
            idempotencyKey = idempotencyKey,
            buildRequest = { token ->
                val mp = MultipartBody.Builder()
                    .setType(MultipartBody.FORM)
                    .addFormDataPart(
                        "photo",
                        photo.fileName,
                        bytes.toRequestBody(MEDIA_JPEG),
                    )
                    .addFormDataPart("lat", formatCoord(lat))
                    .addFormDataPart("lon", formatCoord(lon))
                photo.bearingDeg?.let { mp.addFormDataPart("bearing_deg", formatDecimal(it, 1)) }
                photo.accuracyM?.let { mp.addFormDataPart("accuracy_m", formatDecimal(it, 1)) }

                Request.Builder()
                    .url(server.photoUploadEndpoint)
                    .applyCcAuth(instance, token)
                    .header("Scout-Client", scoutClientHeader)
                    .header("Idempotency-Key", idempotencyKey)
                    .header("Accept", "application/json")
                    .post(mp.build())
                    .build()
            },
            parseSuccess = { code, body ->
                if (code == 202 || code == 200 || code == 201 || code == 409) {
                    val json = JSONObject(body)
                    val id = json.optString("id")
                    if (id.isBlank()) {
                        CcUploadOutcome.Failed(code, "bad_response", "Server returned no photo id.", retryable = false)
                    } else {
                        CcUploadOutcome.Success(
                            CcUploadedPhoto(
                                id = id,
                                status = json.optString("status").ifBlank { "pending_scan" },
                            ),
                        )
                    }
                } else {
                    null
                }
            },
        )
    }

    suspend fun createDraft(
        instance: InstanceConfig,
        server: CcServerConfig,
        draft: ScoutDraftItem,
        photoIds: List<String>,
    ): CcUploadOutcome<CcCreatedDraft> {
        val jsonBody = buildDraftJson(draft, photoIds, server.maxSegmentPoints)
        val bodyBytes = jsonBody.toByteArray(Charsets.UTF_8)
        if (bodyBytes.size > MAX_DRAFT_JSON_BYTES) {
            return CcUploadOutcome.Failed(
                413,
                "payload_too_large",
                "Draft exceeds the 128 KB limit.",
                retryable = false,
            )
        }
        val idempotencyKey = sha256Hex(bodyBytes)

        return executeAuthorized(
            instance = instance,
            idempotencyKey = idempotencyKey,
            buildRequest = { token ->
                Request.Builder()
                    .url(server.draftsEndpoint)
                    .applyCcAuth(instance, token)
                    .header("Scout-Client", scoutClientHeader)
                    .header("Idempotency-Key", idempotencyKey)
                    .header("Accept", "application/json")
                    .post(bodyBytes.toRequestBody(MEDIA_JSON))
                    .build()
            },
            parseSuccess = { code, body ->
                if (code == 201 || code == 200 || code == 409) {
                    val json = JSONObject(body)
                    val id = json.optString("id")
                    val webUrl = json.optString("web_url").ifBlank { instance.inboxUrl }
                    if (id.isBlank()) {
                        CcUploadOutcome.Failed(code, "bad_response", "Server returned no draft id.", retryable = false)
                    } else {
                        CcUploadOutcome.Success(
                            CcCreatedDraft(
                                id = id,
                                status = json.optString("status").ifBlank { "draft" },
                                webUrl = webUrl,
                            ),
                        )
                    }
                } else {
                    null
                }
            },
        )
    }

    private suspend fun <T> executeAuthorized(
        instance: InstanceConfig,
        @Suppress("UNUSED_PARAMETER") idempotencyKey: String,
        buildRequest: (accessToken: String) -> Request,
        parseSuccess: (code: Int, body: String) -> CcUploadOutcome<T>?,
    ): CcUploadOutcome<T> {
        var didRefresh = false
        var attempt = 0
        while (attempt < MAX_ATTEMPTS) {
            attempt++
            val token = try {
                auth.getValidAccessToken(instance)
            } catch (e: CcAuthException) {
                return if (e.requiresReauth) {
                    CcUploadOutcome.AuthRequired(e.message ?: "Please sign in again.")
                } else {
                    CcUploadOutcome.Failed(null, "auth_error", e.message ?: "Authentication error.", retryable = true)
                }
            }

            val resp = try {
                http.newCall(buildRequest(token)).execute()
            } catch (e: IOException) {
                if (attempt < MAX_ATTEMPTS) {
                    sleepMs(backoffMs(attempt))
                    continue
                }
                return CcUploadOutcome.Failed(
                    null,
                    "network_error",
                    "Network error: ${e.message ?: "could not reach server"}",
                    retryable = true,
                )
            }

            val code: Int
            val body: String
            val retryAfterSec: Long?
            val wwwAuth: String?
            resp.use {
                code = it.code
                body = it.body?.string().orEmpty()
                retryAfterSec = it.header("Retry-After")?.trim()?.toLongOrNull()
                wwwAuth = it.header("WWW-Authenticate")
            }

            parseSuccess(code, body)?.let { return it }

            val errJson = runCatching { JSONObject(body) }.getOrNull()
            val errCode = errJson?.optString("error")?.ifBlank { null }
            val errMessage = errJson?.optString("message")?.ifBlank { null }
                ?: defaultErrorMessage(code)
            val rawErrUrl = errJson?.optString("url")?.ifBlank { null }
            val errUrl = rawErrUrl?.let { u ->
                if (u.startsWith("/")) "${instance.baseUrl}$u" else u
            }

            when (code) {
                401 -> {
                    if (isBasicAuthChallenge(wwwAuth)) {
                        return CcUploadOutcome.Failed(
                            httpCode = 401,
                            errorCode = "staging_auth_failed",
                            message = "Staging HTTP password rejected (401). Check .env.staging.local.",
                            retryable = false,
                        )
                    }
                    if (!didRefresh) {
                        didRefresh = true
                        try {
                            auth.getValidAccessToken(
                                instance = instance,
                                forceRefresh = true,
                                failedAccessToken = token,
                            )
                            attempt-- // refresh doesn't consume retry budget
                            continue
                        } catch (e: CcAuthException) {
                            return CcUploadOutcome.AuthRequired(
                                e.message ?: "Your sign-in expired. Please sign in again.",
                            )
                        }
                    }
                    return CcUploadOutcome.AuthRequired(errMessage)
                }
                403 -> {
                    if (errCode == "terms_not_accepted" || errCode == "photo_consent_required") {
                        return CcUploadOutcome.ActionRequired(
                            errorCode = errCode,
                            message = errMessage,
                            actionUrl = errUrl,
                        )
                    }
                    return CcUploadOutcome.Failed(code, errCode, errMessage, retryable = false)
                }
                400, 413, 415, 422 -> {
                    return CcUploadOutcome.Failed(code, errCode, errMessage, retryable = false)
                }
                429 -> {
                    val waitSec = (retryAfterSec ?: 2L).coerceIn(1L, MAX_RETRY_AFTER_SEC)
                    if (attempt < MAX_ATTEMPTS && (retryAfterSec == null || retryAfterSec <= MAX_RETRY_AFTER_SEC)) {
                        sleepMs(waitSec * 1000L)
                        continue
                    }
                    return CcUploadOutcome.Failed(code, errCode ?: "rate_limited", errMessage, retryable = true)
                }
                in 500..599 -> {
                    if (attempt < MAX_ATTEMPTS) {
                        val waitMs = if (code == 503 && retryAfterSec != null) {
                            retryAfterSec.coerceIn(1L, MAX_RETRY_AFTER_SEC) * 1000L
                        } else {
                            backoffMs(attempt)
                        }
                        sleepMs(waitMs)
                        continue
                    }
                    return CcUploadOutcome.Failed(code, errCode, errMessage, retryable = true)
                }
                else -> {
                    return CcUploadOutcome.Failed(code, errCode, errMessage, retryable = false)
                }
            }
        }
        return CcUploadOutcome.Failed(null, "retry_exhausted", "Upload failed after retries.", retryable = true)
    }

    private fun backoffMs(attempt: Int): Long = 1000L * (1L shl (attempt - 1))

    private fun defaultErrorMessage(code: Int): String = when (code) {
        401 -> "Your sign-in expired. Please sign in again."
        403 -> "Permission denied by server."
        413 -> "Upload is too large for the server."
        429 -> "Too many uploads right now. Please try again later."
        in 500..599 -> "Server error ($code). Your local copy is safe — try again later."
        else -> "Upload failed (HTTP $code)."
    }

    companion object {
        const val MAX_DRAFT_JSON_BYTES = 131_072
        private const val MAX_ATTEMPTS = 3
        private const val MAX_RETRY_AFTER_SEC = 15L
        private val MEDIA_JPEG = "image/jpeg".toMediaType()
        private val MEDIA_JSON = "application/json; charset=utf-8".toMediaType()
        private val ISO_UTC: DateTimeFormatter =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss'Z'").withZone(ZoneOffset.UTC)

        internal val ALLOWED_DRAFT_KEYS = setOf(
            "tag", "detail", "lat", "lon", "at",
            "note", "title", "description", "segment", "photo_ids",
        )

        internal val FORBIDDEN_DRAFT_KEYS = setOf(
            "track", "points", "trkpt", "polyline", "records",
            "route", "coordinates", "gpx", "fit",
        )

        internal fun buildDraftJson(
            draft: ScoutDraftItem,
            photoIds: List<String>,
            maxSegmentPoints: Int = 3000,
        ): String {
            var pointCap = maxSegmentPoints
            while (true) {
                val obj = JSONObject()
                when (draft) {
                    is ScoutDraftItem.PointTag -> {
                        obj.put("tag", draft.tag)
                        if (draft.detail != null) obj.put("detail", draft.detail)
                        obj.put("lat", roundCoord(draft.lat))
                        obj.put("lon", roundCoord(draft.lon))
                        obj.put("at", formatIsoUtc(draft.atMs))
                        draft.note?.trim()?.take(RideDraftExtractor.TAG_NOTE_MAX)?.takeIf { it.isNotEmpty() }?.let {
                            obj.put("note", it)
                        }
                        if (photoIds.isNotEmpty()) {
                            obj.put("photo_ids", JSONArray(photoIds))
                        }
                    }

                    is ScoutDraftItem.SurfaceStretch -> {
                        require(draft.detail in 1..8) { "Surface detail must be 1..8, was ${draft.detail}" }
                        val thinned = RideDraftExtractor.thinLine(draft.line, pointCap)
                        val start = thinned.first()
                        val end = thinned.last()
                        obj.put("tag", "surface")
                        obj.put("detail", draft.detail)
                        obj.put("lat", roundCoord(start.lat))
                        obj.put("lon", roundCoord(start.lon))
                        obj.put("at", formatIsoUtc(draft.atMs))
                        draft.note?.trim()?.take(RideDraftExtractor.TAG_NOTE_MAX)?.takeIf { it.isNotEmpty() }?.let {
                            obj.put("note", it)
                        }
                        if (photoIds.isNotEmpty()) {
                            obj.put("photo_ids", JSONArray(photoIds))
                        }
                        val lineArr = JSONArray()
                        for (pt in thinned) {
                            lineArr.put(JSONArray().put(roundCoord(pt.lon)).put(roundCoord(pt.lat)))
                        }
                        val segment = JSONObject()
                            .put("a", JSONArray().put(roundCoord(start.lon)).put(roundCoord(start.lat)))
                            .put("b", JSONArray().put(roundCoord(end.lon)).put(roundCoord(end.lat)))
                            .put("line", lineArr)
                        obj.put("segment", segment)
                    }

                    is ScoutDraftItem.PhotoOnly -> {
                        obj.put("lat", roundCoord(draft.lat))
                        obj.put("lon", roundCoord(draft.lon))
                        obj.put("at", formatIsoUtc(draft.atMs))
                        draft.title?.trim()?.take(RideDraftExtractor.PHOTO_TITLE_MAX)?.takeIf { it.isNotEmpty() }?.let {
                            obj.put("title", it)
                        }
                        draft.description?.trim()?.take(RideDraftExtractor.PHOTO_DESCRIPTION_MAX)?.takeIf { it.isNotEmpty() }?.let {
                            obj.put("description", it)
                        }
                        obj.put("photo_ids", JSONArray(photoIds))
                    }
                }

                // Contract guard: only keys in the spec table are allowed (others -> 422 invalid_field).
                val keys = obj.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    check(k !in FORBIDDEN_DRAFT_KEYS) { "Forbidden draft key: $k" }
                    check(k in ALLOWED_DRAFT_KEYS) { "Unexpected draft key: $k" }
                }

                val serialized = obj.toString()
                if (
                    draft is ScoutDraftItem.SurfaceStretch &&
                    serialized.toByteArray(Charsets.UTF_8).size > MAX_DRAFT_JSON_BYTES &&
                    pointCap > 20
                ) {
                    pointCap = (pointCap * 3) / 4
                    continue
                }
                return serialized
            }
        }

        internal fun formatIsoUtc(epochMs: Long): String =
            Instant.ofEpochMilli(epochMs).atOffset(ZoneOffset.UTC).withNano(0).format(ISO_UTC)

        internal fun sha256Hex(bytes: ByteArray): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
            val sb = StringBuilder(digest.size * 2)
            for (b in digest) {
                sb.append("%02x".format(b.toInt() and 0xFF))
            }
            return sb.toString()
        }

        private fun roundCoord(v: Double): Double =
            BigDecimal.valueOf(v).setScale(6, RoundingMode.HALF_UP).toDouble()

        private fun formatCoord(v: Double): String =
            BigDecimal.valueOf(v).setScale(6, RoundingMode.HALF_UP).toPlainString()

        private fun formatDecimal(v: Double, scale: Int): String =
            BigDecimal.valueOf(v).setScale(scale, RoundingMode.HALF_UP).toPlainString()
    }
}
