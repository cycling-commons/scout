package org.cyclingcommons.scout.cc

import org.cyclingcommons.scout.domain.PoiType
import org.cyclingcommons.scout.domain.Resupply
import org.cyclingcommons.scout.domain.Surface
import org.cyclingcommons.scout.domain.Timings
import org.cyclingcommons.scout.fit.ParsedFitRecord
import org.cyclingcommons.scout.fit.ScoutFitReader
import org.cyclingcommons.scout.recording.RidePhoto
import org.cyclingcommons.scout.recording.RidePhotoStore
import java.io.File
import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

data class LatLon(val lat: Double, val lon: Double)

sealed interface ScoutDraftItem {
    val localId: String
    val atMs: Long
    val lat: Double
    val lon: Double
    val photos: List<RidePhoto>

    data class PointTag(
        override val localId: String,
        val tag: String,
        val detail: Int?,
        override val atMs: Long,
        override val lat: Double,
        override val lon: Double,
        val note: String?,
        override val photos: List<RidePhoto>,
    ) : ScoutDraftItem

    data class SurfaceStretch(
        override val localId: String,
        val detail: Int,
        val osmSurface: String?,
        override val atMs: Long,
        override val lat: Double,
        override val lon: Double,
        val line: List<LatLon>,
        val note: String?,
        override val photos: List<RidePhoto>,
    ) : ScoutDraftItem

    data class PhotoOnly(
        override val localId: String,
        override val atMs: Long,
        override val lat: Double,
        override val lon: Double,
        val title: String?,
        val description: String?,
        override val photos: List<RidePhoto>,
    ) : ScoutDraftItem
}

/**
 * A surface stretch that had no END tap and no later tag before ride end.
 * Shown on the "Set the end" map screen so the rider picks where it ended
 * (or leaves it open so it is skipped).
 */
data class OpenSurfaceStretch(
    val localId: String,
    val detail: Int,
    val osmSurface: String?,
    val startAtMs: Long,
    /** Valid GPS points from stretch start to ride end (at least 2). */
    val candidateLine: List<LatLon>,
    val note: String?,
    val photos: List<RidePhoto>,
    /** Chosen end index into [candidateLine] (`1..candidateLine.lastIndex`), or null if still open. */
    val chosenEndIndex: Int? = null,
) {
    val isResolved: Boolean get() = chosenEndIndex != null && chosenEndIndex in 1 until candidateLine.size

    fun toSurfaceDraft(maxSegmentPoints: Int = DEFAULT_MAX_SEGMENT_POINTS): ScoutDraftItem.SurfaceStretch? {
        val endIdx = chosenEndIndex ?: return null
        if (endIdx !in 1 until candidateLine.size) return null
        val sub = candidateLine.subList(0, endIdx + 1)
        val thinned = RideDraftExtractor.thinLine(sub, maxSegmentPoints)
        if (thinned.size < 2) return null
        return ScoutDraftItem.SurfaceStretch(
            localId = localId,
            detail = detail,
            osmSurface = osmSurface,
            atMs = startAtMs,
            lat = thinned.first().lat,
            lon = thinned.first().lon,
            line = thinned,
            note = note,
            photos = photos,
        )
    }

    companion object {
        const val DEFAULT_MAX_SEGMENT_POINTS = 3000
    }
}

data class ExtractedRideDrafts(
    val readyDrafts: List<ScoutDraftItem>,
    val openStretches: List<OpenSurfaceStretch>,
    /** Photos skipped because they have no GPS coordinates (CC requires lat/lon). */
    val photosMissingLocation: List<RidePhoto>,
) {
    fun allDraftsToSend(maxSegmentPoints: Int = OpenSurfaceStretch.DEFAULT_MAX_SEGMENT_POINTS): List<ScoutDraftItem> {
        val resolved = openStretches.mapNotNull { it.toSurfaceDraft(maxSegmentPoints) }
        return (readyDrafts + resolved).sortedBy { it.atMs }
    }

    fun unresolvedOpenCount(): Int = openStretches.count { !it.isResolved }
}

/**
 * Extracts raw Cycling Commons drafts from a local Scout FIT file + companion photos.
 * Never uploads or exposes the full route — only tag points, bounded surface stretches
 * (thinned to <= `maxSegmentPoints`), and photos.
 */
object RideDraftExtractor {
    private const val PHOTO_MATCH_WINDOW_MS = 5_000L
    private const val EARTH_RADIUS_M = 6_371_000.0
    const val TAG_NOTE_MAX = 200
    const val PHOTO_TITLE_MAX = 120
    const val PHOTO_DESCRIPTION_MAX = 300

    fun extractFromRide(
        fitFile: File,
        maxSegmentPoints: Int = 3000,
        maxPhotosPerDraft: Int = 6,
    ): ExtractedRideDrafts {
        val records = ScoutFitReader.readFile(fitFile)
        val photos = RidePhotoStore.list(fitFile)
        return extract(records, photos, maxSegmentPoints, maxPhotosPerDraft)
    }

    fun extractStandalonePhotos(photos: List<RidePhoto>): ExtractedRideDrafts {
        val ready = mutableListOf<ScoutDraftItem>()
        val missingGps = mutableListOf<RidePhoto>()
        for (photo in photos) {
            if (photo.lat != null && photo.lon != null) {
                ready += ScoutDraftItem.PhotoOnly(
                    localId = "photo_${photo.id}",
                    atMs = photo.capturedAtMs,
                    lat = photo.lat,
                    lon = photo.lon,
                    title = photo.title.trim().take(PHOTO_TITLE_MAX).ifEmpty { null },
                    description = photo.note.trim().take(PHOTO_DESCRIPTION_MAX).ifEmpty { null },
                    photos = listOf(photo),
                )
            } else {
                missingGps += photo
            }
        }
        return ExtractedRideDrafts(
            readyDrafts = ready,
            openStretches = emptyList(),
            photosMissingLocation = missingGps,
        )
    }

    fun extract(
        records: List<ParsedFitRecord>,
        photos: List<RidePhoto>,
        maxSegmentPoints: Int = 3000,
        maxPhotosPerDraft: Int = 6,
    ): ExtractedRideDrafts {
        val rawTags = collectAndApplyUndo(records)

        data class PendingSurface(
            val startIdx: Int,
            val startRecord: ParsedFitRecord,
            val detail: Int,
        )

        val drafts = mutableListOf<ScoutDraftItem>()
        val openStretches = mutableListOf<OpenSurfaceStretch>()
        var openSurface: PendingSurface? = null
        var seq = 0

        fun closeSurfaceAt(endIdx: Int) {
            val pending = openSurface ?: return
            openSurface = null
            val pts = gpsLine(records, pending.startIdx, endIdx)
            if (pts.size < 2) return
            val thinned = thinLine(pts, maxSegmentPoints)
            drafts += ScoutDraftItem.SurfaceStretch(
                localId = "surface_${++seq}",
                detail = pending.detail,
                osmSurface = osmSurfaceFor(pending.detail),
                atMs = pending.startRecord.unixMs,
                lat = thinned.first().lat,
                lon = thinned.first().lon,
                line = thinned,
                note = null,
                photos = emptyList(),
            )
        }

        for (tag in rawTags) {
            if (tag.poiType == PoiType.SURFACE) {
                if (openSurface != null) {
                    closeSurfaceAt(tag.recordIndex)
                }
                if (tag.poiDetail in Surface.ASPHALT..Surface.SAND) {
                    openSurface = PendingSurface(tag.recordIndex, tag.record, tag.poiDetail)
                }
            } else {
                // Rule from CC contract: a tag of another type inside a stretch ends the stretch at that tag.
                if (openSurface != null) {
                    closeSurfaceAt(tag.recordIndex)
                }
                val lat = tag.record.lat
                val lon = tag.record.lon
                val tagName = tagNameFor(tag.poiType)
                if (lat != null && lon != null && tagName != null) {
                    drafts += ScoutDraftItem.PointTag(
                        localId = "tag_${++seq}",
                        tag = tagName,
                        detail = tag.poiDetail.takeIf { it > 0 },
                        atMs = tag.record.unixMs,
                        lat = lat,
                        lon = lon,
                        note = null,
                        photos = emptyList(),
                    )
                }
            }
        }

        // Unterminated surface stretch at ride end -> "Set the end" screen.
        openSurface?.let { pending ->
            val candidate = gpsLine(records, pending.startIdx, records.lastIndex)
            if (candidate.size >= 2) {
                openStretches += OpenSurfaceStretch(
                    localId = "open_surface_${++seq}",
                    detail = pending.detail,
                    osmSurface = osmSurfaceFor(pending.detail),
                    startAtMs = pending.startRecord.unixMs,
                    candidateLine = candidate,
                    note = null,
                    photos = emptyList(),
                )
            }
        }

        // Attach companion photos to matching tags/stretches, or emit photo-only drafts.
        val attachedToReady = HashMap<String, MutableList<RidePhoto>>()
        val attachedToOpen = HashMap<String, MutableList<RidePhoto>>()
        val standaloneFromRide = mutableListOf<ScoutDraftItem.PhotoOnly>()
        val missingGps = mutableListOf<RidePhoto>()

        for (photo in photos.sortedBy { it.capturedAtMs }) {
            val bestReady = drafts
                .filter { kotlin.math.abs(it.atMs - photo.capturedAtMs) <= PHOTO_MATCH_WINDOW_MS }
                .minByOrNull { kotlin.math.abs(it.atMs - photo.capturedAtMs) }
            val bestOpen = openStretches
                .filter { kotlin.math.abs(it.startAtMs - photo.capturedAtMs) <= PHOTO_MATCH_WINDOW_MS }
                .minByOrNull { kotlin.math.abs(it.startAtMs - photo.capturedAtMs) }

            val readyDelta = bestReady?.let { kotlin.math.abs(it.atMs - photo.capturedAtMs) } ?: Long.MAX_VALUE
            val openDelta = bestOpen?.let { kotlin.math.abs(it.startAtMs - photo.capturedAtMs) } ?: Long.MAX_VALUE

            var attached = false
            if (bestReady != null && readyDelta <= openDelta) {
                val bucket = attachedToReady.getOrPut(bestReady.localId) { mutableListOf() }
                if (bucket.size < maxPhotosPerDraft) {
                    bucket += photo
                    attached = true
                }
            } else if (bestOpen != null) {
                val bucket = attachedToOpen.getOrPut(bestOpen.localId) { mutableListOf() }
                if (bucket.size < maxPhotosPerDraft) {
                    bucket += photo
                    attached = true
                }
            }

            if (!attached) {
                if (photo.lat != null && photo.lon != null) {
                    standaloneFromRide += ScoutDraftItem.PhotoOnly(
                        localId = "ride_photo_${photo.id}",
                        atMs = photo.capturedAtMs,
                        lat = photo.lat,
                        lon = photo.lon,
                        title = photo.title.trim().take(PHOTO_TITLE_MAX).ifEmpty { null },
                        description = photo.note.trim().take(PHOTO_DESCRIPTION_MAX).ifEmpty { null },
                        photos = listOf(photo),
                    )
                } else {
                    missingGps += photo
                }
            }
        }

        val enrichedDrafts = drafts.map { item ->
            val ps = attachedToReady[item.localId].orEmpty()
            if (ps.isEmpty()) {
                item
            } else {
                val note = firstCombinedTagNote(ps)
                when (item) {
                    is ScoutDraftItem.PointTag -> item.copy(photos = ps, note = note)
                    is ScoutDraftItem.SurfaceStretch -> item.copy(photos = ps, note = note)
                    is ScoutDraftItem.PhotoOnly -> item
                }
            }
        } + standaloneFromRide

        val enrichedOpen = openStretches.map { open ->
            val ps = attachedToOpen[open.localId].orEmpty()
            if (ps.isEmpty()) open else open.copy(photos = ps, note = firstCombinedTagNote(ps))
        }

        return ExtractedRideDrafts(
            readyDrafts = enrichedDrafts.sortedBy { it.atMs },
            openStretches = enrichedOpen,
            photosMissingLocation = missingGps,
        )
    }

    private data class NormalizedTag(
        val recordIndex: Int,
        val record: ParsedFitRecord,
        val poiType: Int,
        val poiDetail: Int,
    )

    private fun collectAndApplyUndo(records: List<ParsedFitRecord>): List<NormalizedTag> {
        val kept = ArrayList<NormalizedTag>()
        for (i in records.indices) {
            val rec = records[i]
            if (rec.poiType == PoiType.NONE || rec.poiType == 255) continue
            val (normType, normDetail) = normalizePoi(rec.poiType, rec.poiDetail)
            if (normType != PoiType.SURFACE) {
                val prevIdx = kept.indexOfLast { it.poiType == normType }
                if (prevIdx >= 0 && rec.unixMs - kept[prevIdx].record.unixMs <= Timings.UNDO_MS) {
                    kept.removeAt(prevIdx)
                    continue
                }
            }
            kept += NormalizedTag(i, rec, normType, normDetail)
        }
        return kept
    }

    private fun normalizePoi(type: Int, detail: Int): Pair<Int, Int> = when (type) {
        PoiType.WATER -> PoiType.RESUPPLY to Resupply.WATER
        PoiType.FOOD -> PoiType.RESUPPLY to Resupply.FOOD
        PoiType.MECHANICAL -> PoiType.RESUPPLY to Resupply.MECHANICAL
        else -> type to detail
    }

    internal fun tagNameFor(poiType: Int): String? = when (poiType) {
        PoiType.RESUPPLY -> "resupply"
        PoiType.CLOSURE -> "closure"
        PoiType.SURFACE -> "surface"
        PoiType.DANGER -> "notice"
        PoiType.SCENERY -> "scenery"
        PoiType.OTHER -> "other"
        else -> null
    }

    internal fun osmSurfaceFor(detail: Int): String? = when (detail) {
        Surface.ASPHALT -> "asphalt"
        Surface.CONCRETE -> "concrete"
        Surface.PAVING -> "paving_stones"
        Surface.SETT -> "sett"
        Surface.COBBLES -> "cobblestone"
        Surface.GRAVEL -> "gravel"
        Surface.DIRT -> "dirt"
        Surface.SAND -> "sand"
        else -> null
    }

    fun surfaceLabelFor(detail: Int): String = when (detail) {
        Surface.ASPHALT -> "Asphalt"
        Surface.CONCRETE -> "Concrete"
        Surface.PAVING -> "Paving"
        Surface.SETT -> "Sett"
        Surface.COBBLES -> "Cobbles"
        Surface.GRAVEL -> "Gravel"
        Surface.DIRT -> "Dirt"
        Surface.SAND -> "Sand"
        else -> "Surface"
    }

    private fun gpsLine(records: List<ParsedFitRecord>, fromIdx: Int, toIdx: Int): List<LatLon> {
        val out = ArrayList<LatLon>()
        val start = fromIdx.coerceAtLeast(0)
        val end = toIdx.coerceAtMost(records.lastIndex)
        for (i in start..end) {
            val r = records[i]
            val lat = r.lat
            val lon = r.lon
            if (lat != null && lon != null) {
                val pt = LatLon(lat, lon)
                if (out.isEmpty() || out.last() != pt) {
                    out += pt
                }
            }
        }
        return out
    }

    /**
     * Thin a polyline to at most [maxPoints] while always keeping both exact endpoints.
     * Samples evenly by arc length so a 90 km stretch becomes ~1 point every 30 m at 3000 pts.
     */
    fun thinLine(points: List<LatLon>, maxPoints: Int = 3000): List<LatLon> {
        val cap = maxPoints.coerceAtLeast(2)
        if (points.size <= cap) return points

        val cum = DoubleArray(points.size)
        for (i in 1 until points.size) {
            cum[i] = cum[i - 1] + distanceMeters(points[i - 1], points[i])
        }
        val total = cum.last()
        val out = ArrayList<LatLon>(cap)
        out += points.first()

        if (total <= 0.0) {
            for (k in 1 until cap - 1) {
                val idx = ((k.toLong() * (points.size - 1)) / (cap - 1)).toInt()
                out += points[idx]
            }
        } else {
            var srcIdx = 1
            for (k in 1 until cap - 1) {
                val targetDist = total * k / (cap - 1)
                while (srcIdx < points.size - 2 && cum[srcIdx] < targetDist) {
                    srcIdx++
                }
                out += points[srcIdx]
            }
        }
        out += points.last()
        return out
    }

    fun polylineDistanceMeters(points: List<LatLon>): Double {
        var total = 0.0
        for (i in 1 until points.size) {
            total += distanceMeters(points[i - 1], points[i])
        }
        return total
    }

    fun distanceMeters(a: LatLon, b: LatLon): Double {
        val dLat = Math.toRadians(b.lat - a.lat)
        val dLon = Math.toRadians(b.lon - a.lon)
        val lat1 = Math.toRadians(a.lat)
        val lat2 = Math.toRadians(b.lat)
        val h = sin(dLat / 2).pow(2) + cos(lat1) * cos(lat2) * sin(dLon / 2).pow(2)
        return 2.0 * EARTH_RADIUS_M * asin(sqrt(h.coerceIn(0.0, 1.0)))
    }

    private fun firstCombinedTagNote(photos: List<RidePhoto>): String? {
        for (p in photos) {
            val t = p.title.trim()
            val n = p.note.trim()
            val combined = when {
                t.isNotEmpty() && n.isNotEmpty() -> "$t — $n"
                t.isNotEmpty() -> t
                else -> n
            }.replace('\n', ' ').trim()
            if (combined.isNotEmpty()) return combined.take(TAG_NOTE_MAX)
        }
        return null
    }
}
