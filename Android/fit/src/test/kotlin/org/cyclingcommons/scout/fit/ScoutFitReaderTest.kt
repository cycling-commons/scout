package org.cyclingcommons.scout.fit

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class ScoutFitReaderTest {

    @Test
    fun roundTripsEncodedSamples() {
        val t0 = ScoutSample.unixMsToFit(1_726_680_000_000L)
        val samples = listOf(
            ScoutSample(
                timestampFit = t0,
                latSemi = ScoutSample.degreesToSemi(50.8467),
                lonSemi = ScoutSample.degreesToSemi(4.3525),
                speedMmPerS = 7000,
                poiType = 5,
                poiDetail = 3,
            ),
            ScoutSample(
                timestampFit = t0 + 1,
                latSemi = null,
                lonSemi = null,
                poiType = 0,
                poiDetail = 0,
            ),
        )
        val bytes = ScoutFitWriter.encode(samples)
        val parsed = ScoutFitReader.readBytes(bytes)
        assertEquals(2, parsed.size)
        assertEquals(1_726_680_000_000L, parsed[0].unixMs)
        assertEquals(50.8467, parsed[0].lat!!, 1e-5)
        assertEquals(4.3525, parsed[0].lon!!, 1e-5)
        assertEquals(5, parsed[0].poiType)
        assertEquals(3, parsed[0].poiDetail)

        assertEquals(1_726_680_001_000L, parsed[1].unixMs)
        assertNull(parsed[1].lat)
        assertNull(parsed[1].lon)
        assertEquals(0, parsed[1].poiType)
    }

    @Test
    fun rejectsCorruptedCrc() {
        val bytes = ScoutFitWriter.encode(
            listOf(ScoutSample(timestampFit = 1_000_000_000L)),
        )
        bytes[bytes.lastIndex] = (bytes[bytes.lastIndex].toInt() xor 0xFF).toByte()
        assertThrows(IllegalStateException::class.java) {
            ScoutFitReader.readBytes(bytes)
        }
    }
}
