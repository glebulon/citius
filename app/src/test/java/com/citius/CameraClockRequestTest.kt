package com.citius

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CameraClockRequestTest {
    @Test fun sendsUnixSecondsAndTimezoneSecondsWithoutAddingTheTimezoneToUtc() {
        val request = CameraClockRequest.fromPhone(1794000772089L, -5 * 60 * 60 * 1000)
        assertEquals(1794000772L, request.utcSeconds)
        assertEquals(-18000, request.timeZoneSeconds)
        assertEquals(1794000772089L, request.phoneUtcMs)
        assertTrue(request.logDetail("before_recording").contains("api_resolution_ms=1000"))
        assertTrue(request.logDetail("before_recording").contains("frame_sync_verified=false"))
    }
    @Test fun supportsFractionalHourZonesAndSecondBoundaries() {
        assertEquals(19800, CameraClockRequest.fromPhone(1000L, 19800000).timeZoneSeconds)
        assertEquals(0L, CameraClockRequest.fromPhone(999L, 0).utcSeconds)
        assertEquals(1L, CameraClockRequest.fromPhone(1000L, 0).utcSeconds)
    }
}
