package com.citius

import org.junit.Assert.*
import org.junit.Test

class CameraClockDiagnosticTest {
    private fun sample(raw: Long, deltaMs: Long = 0, anchor: CameraClockDiagnostic? = null) =
        CameraClockDiagnostic.measure(PhoneStamp(1_000_000 + deltaMs, 1_000_000_000 + deltaMs * 1_000_000),
            PhoneStamp(1_000_020 + deltaMs, 1_020_000_000 + deltaMs * 1_000_000), raw, anchor)

    @Test fun detectsMillisecondsAndUsesTheBracketMidpointWithSignedOffset() {
        val first = sample(1_000_015)
        assertNull(first.offsetMs)
        val measured = sample(1_000_215, 200, first)
        assertEquals("ms", measured.unit)
        assertEquals(5.0, measured.offsetMs!!, 1e-8)
        assertEquals(10.5, measured.uncertaintyMs!!, 1e-8)
        assertEquals("measured", measured.status)
        assertTrue(measured.detail("test").contains("wall_clock_verified=false"))
    }

    @Test fun detectsMicrosecondsWithoutTreatingMediaClockAsWallTime() {
        val measured = sample(1_000_205_000, 200, sample(1_000_005_000))
        assertEquals("us", measured.unit)
        assertEquals(-5.0, measured.offsetMs!!, 1e-8)
    }

    @Test fun zeroFrozenAndUnknownClocksHaveNoOffset() {
        assertNull(sample(0).offsetMs)
        assertNull(sample(50, 200, sample(50)).offsetMs)
        assertNull(sample(600, 200, sample(50)).offsetMs)
    }

    @Test fun changingPhoneWallClockDuringProbeInvalidatesMeasurement() {
        val result = CameraClockDiagnostic.measure(PhoneStamp(1000, 1000000000),
            PhoneStamp(5000, 1020000000), 10, null)
        assertEquals("unavailable", result.status)
        assertNull(result.offsetMs)
    }
}
