package com.citius

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Regression: learned sector gates must round-trip. Two bugs lived here:
 * gate times included the lap endpoints twice (Index 12 out of bounds for
 * length 12 on every non-reference lap) and radian headings were written
 * into degree fields.
 */
class SectorGatesRoundTripTest {
    private val dir = File("src/test/resources/sample-session")

    @Test
    fun learnedGatesRoundTrip() {
        val laps = SectorTelemetry.readSession(dir)
        val auto = SectorAnalysis.analyze(laps, null, null)
        assertTrue("auto-detect should generate gates", auto.generatedGates.isNotEmpty())
        auto.generatedGates.forEach { g ->
            assertTrue("heading in degrees, got ${'$'}{g.headingDeg}", g.headingDeg in 0.0..360.0)
        }
        val stored = SectorAnalysis.analyze(laps, null, auto.generatedGates)
        assertEquals(auto.sectors.size, stored.sectors.size)
        assertTrue(stored.warnings.none { it.startsWith("Stored track sector gates do not match") })
        val excluded = stored.laps.count { it.durationSeconds == null }
        assertTrue("no lap should be excluded by its own learned gates", excluded == 0)
    }
}
