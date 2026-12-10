package org.cyclingcommons.scout.sensors

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test

class BearingSamplerTest {

    @Test
    fun uprightCameraFacingCardinalDirections() {
        // Portrait upright facing North: +X=East, +Y=Up, +Z=South (-Y world)
        val north = floatArrayOf(
            1f, 0f, 0f,
            0f, 0f, -1f,
            0f, 1f, 0f,
        )
        assertEquals(0.0, BearingSampler.cameraAzimuthDegrees(north)!!, 1e-3)

        // Portrait upright facing East: +X=South, +Y=Up, +Z=West (-X world)
        val east = floatArrayOf(
            0f, 0f, -1f,
            -1f, 0f, 0f,
            0f, 1f, 0f,
        )
        assertEquals(90.0, BearingSampler.cameraAzimuthDegrees(east)!!, 1e-3)

        // Portrait upright facing South: +X=West, +Y=Up, +Z=North (+Y world)
        val south = floatArrayOf(
            -1f, 0f, 0f,
            0f, 0f, 1f,
            0f, 1f, 0f,
        )
        assertEquals(180.0, BearingSampler.cameraAzimuthDegrees(south)!!, 1e-3)

        // Portrait upright facing West: +X=North, +Y=Up, +Z=East (+X world)
        val west = floatArrayOf(
            0f, 0f, 1f,
            1f, 0f, 0f,
            0f, 1f, 0f,
        )
        assertEquals(270.0, BearingSampler.cameraAzimuthDegrees(west)!!, 1e-3)
    }

    @Test
    fun flatPhoneFallsBackToTopEdge() {
        // Lying flat, top edge (+Y) pointing East (+X world), +Z=Up
        val flatEast = floatArrayOf(
            0f, 1f, 0f,
            -1f, 0f, 0f,
            0f, 0f, 1f,
        )
        val deg = BearingSampler.cameraAzimuthDegrees(flatEast)
        assertNotNull(deg)
        assertEquals(90.0, deg!!, 1e-3)
    }

    @Test
    fun normalizeAndFormatBearing() {
        assertEquals(350.0, BearingSampler.normalizeDegrees(-10.0), 1e-6)
        assertEquals(10.0, BearingSampler.normalizeDegrees(370.0), 1e-6)
        assertEquals("N", BearingSampler.cardinal(0.0))
        assertEquals("NE", BearingSampler.cardinal(45.0))
        assertEquals("E", BearingSampler.cardinal(90.0))
        assertEquals("SE", BearingSampler.cardinal(135.0))
        assertEquals("S", BearingSampler.cardinal(180.0))
        assertEquals("SW", BearingSampler.cardinal(225.0))
        assertEquals("W", BearingSampler.cardinal(270.0))
        assertEquals("NW", BearingSampler.cardinal(315.0))
        assertEquals("0° N", BearingSampler.format(359.9))
        assertEquals("142° SE", BearingSampler.format(142.2))
    }
}
