package com.citius

import org.junit.Assert.assertEquals
import org.junit.Test

class SectorFormatTest {
    @Test fun `unavailable metrics stay dashes`() {
        assertEquals("--", SectorFormat.seconds(null))
        assertEquals("--", SectorFormat.speedKmh(null))
        assertEquals("--", SectorFormat.meters(null))
        assertEquals("--", SectorFormat.g(null))
        assertEquals("--", SectorFormat.deltaSeconds(41.2, null))
        assertEquals("--", SectorFormat.deltaSeconds(null, 41.2))
    }

    @Test fun `units are labeled`() {
        assertEquals("41.235 s", SectorFormat.seconds(41.2346))
        assertEquals("97.2 km/h", SectorFormat.speedKmh(27.0))
        assertEquals("123.5 m", SectorFormat.meters(123.45))
        assertEquals("1.12 g", SectorFormat.g(1.123))
    }

    @Test fun `delta to best is slower positive`() {
        assertEquals("+0.413 s", SectorFormat.deltaSeconds(41.613, 41.2))
        assertEquals("best", SectorFormat.deltaSeconds(41.2, 41.2))
    }

    @Test fun `metric rows keep engine order and labels`() {
        val rows = SectorFormat.metricRows(SectorMetrics(sectorIndex = 2, timeSeconds = 9.5))
        assertEquals(21, rows.size)
        assertEquals("Sector time" to "9.500 s", rows[0])
        assertEquals("Braking point (GPS proxy)", rows[5].first)
        assertEquals("--", rows[5].second)
        assertEquals("Gas pickup (pedal)" to "--", rows[7])
        assertEquals("Full pedal (>70%)", rows[8].first)
        assertEquals("Time in turns" to "--", rows[19])
    }
}
