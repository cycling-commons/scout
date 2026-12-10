package org.cyclingcommons.scout.cc

import org.cyclingcommons.scout.domain.Duration
import org.cyclingcommons.scout.domain.PoiType
import org.cyclingcommons.scout.domain.Surface
import org.cyclingcommons.scout.fit.ParsedFitRecord
import org.cyclingcommons.scout.recording.RidePhoto
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class RideDraftExtractorTest {

    @Test
    fun extractsTagsAppliesUndoAndEndsStretchOnOtherTag() {
        val t0 = 1_726_680_000_000L
        val records = listOf(
            // Start cobbles stretch
            ParsedFitRecord(t0, 50.8467, 4.3525, PoiType.SURFACE, Surface.COBBLES),
            ParsedFitRecord(t0 + 1000, 50.8470, 4.3530, 0, 0),
            // Closure tag inside stretch -> closes cobbles stretch here AND emits closure tag!
            ParsedFitRecord(t0 + 2000, 50.8475, 4.3540, PoiType.CLOSURE, Duration.WEEKS),
            // Two NOTICE taps within 3 s -> cancelled by undo rule
            ParsedFitRecord(t0 + 10_000, 50.8480, 4.3550, PoiType.DANGER, 1),
            ParsedFitRecord(t0 + 12_000, 50.8482, 4.3555, PoiType.DANGER, 1),
            // Legacy WATER tag -> normalized to resupply detail 1
            ParsedFitRecord(t0 + 20_000, 50.8490, 4.3560, PoiType.WATER, 0),
            // Unterminated gravel stretch left open at ride end
            ParsedFitRecord(t0 + 30_000, 50.8500, 4.3570, PoiType.SURFACE, Surface.GRAVEL),
            ParsedFitRecord(t0 + 31_000, 50.8510, 4.3580, 0, 0),
            ParsedFitRecord(t0 + 32_000, 50.8520, 4.3590, 0, 0),
        )

        val extracted = RideDraftExtractor.extract(records, emptyList())
        assertEquals(3, extracted.readyDrafts.size)

        val stretch = extracted.readyDrafts[0] as ScoutDraftItem.SurfaceStretch
        assertEquals("cobblestone", stretch.osmSurface)
        assertEquals(3, stretch.line.size)

        val closure = extracted.readyDrafts[1] as ScoutDraftItem.PointTag
        assertEquals("closure", closure.tag)
        assertEquals(Duration.WEEKS, closure.detail)

        val resupply = extracted.readyDrafts[2] as ScoutDraftItem.PointTag
        assertEquals("resupply", resupply.tag)
        assertEquals(1, resupply.detail)

        // Open gravel stretch is not sent until end is chosen
        assertEquals(1, extracted.openStretches.size)
        val open = extracted.openStretches[0]
        assertFalse(open.isResolved)
        assertEquals("gravel", open.osmSurface)
        assertEquals(3, open.candidateLine.size)
        assertEquals(3, extracted.allDraftsToSend().size)

        // Resolving open stretch adds it to allDraftsToSend()
        val resolved = extracted.copy(openStretches = listOf(open.copy(chosenEndIndex = 1)))
        assertEquals(4, resolved.allDraftsToSend().size)
        val resolvedStretch = resolved.allDraftsToSend().last() as ScoutDraftItem.SurfaceStretch
        assertEquals(2, resolvedStretch.line.size)
    }

    @Test
    fun thinLineCapsPointsAndPreservesEndpoints() {
        val points = (0 until 5000).map { i ->
            LatLon(50.0 + i * 0.0001, 4.0 + i * 0.0001)
        }
        val thinned = RideDraftExtractor.thinLine(points, maxPoints = 3000)
        assertEquals(3000, thinned.size)
        assertEquals(points.first(), thinned.first())
        assertEquals(points.last(), thinned.last())
    }

    @Test
    fun attachesMatchedPhotosAndSeparatesUnmatchedAndMissingGps() {
        val t0 = 1_726_680_000_000L
        val records = listOf(
            ParsedFitRecord(t0, 50.8467, 4.3525, PoiType.CLOSURE, Duration.DAYS),
        )
        val matched = RidePhoto(
            id = "p_001", fileName = "p_001.jpg", file = File("p_001.jpg"),
            capturedAtMs = t0 + 1000, lat = 50.8467, lon = 4.3525, accuracyM = 4.0,
            bearingDeg = 90.0, title = "Barrier", note = "Roadworks ahead",
        )
        val unmatched = RidePhoto(
            id = "p_002", fileName = "p_002.jpg", file = File("p_002.jpg"),
            capturedAtMs = t0 + 60_000, lat = 50.85, lon = 4.36, accuracyM = 5.0,
            bearingDeg = 180.0, title = "Canal mill", note = "Morning light",
        )
        val noGps = RidePhoto(
            id = "p_003", fileName = "p_003.jpg", file = File("p_003.jpg"),
            capturedAtMs = t0 + 120_000, lat = null, lon = null, accuracyM = null,
            title = "No fix", note = "",
        )

        val extracted = RideDraftExtractor.extract(records, listOf(matched, unmatched, noGps))
        assertEquals(2, extracted.readyDrafts.size)
        val tag = extracted.readyDrafts[0] as ScoutDraftItem.PointTag
        assertEquals(1, tag.photos.size)
        assertEquals("Barrier — Roadworks ahead", tag.note)

        val photoOnly = extracted.readyDrafts[1] as ScoutDraftItem.PhotoOnly
        assertEquals("Canal mill", photoOnly.title)
        assertEquals("Morning light", photoOnly.description)

        assertEquals(1, extracted.photosMissingLocation.size)
        assertTrue(extracted.photosMissingLocation[0].id == "p_003")
    }
}
