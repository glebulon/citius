package com.citius

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class GpsAccelTest {
    @Test fun brakingAndLeftTurnsAreNegativeIncludingNorthWrap() {
        val tracker = GpsAccelTracker()
        tracker.update(fix(39.6, 1.0, "123519.10", 1_000_000_000L))
        val accel = tracker.update(fix(36.0, 359.0, "123519.20", 1_100_000_000L))
        assertEquals(-10.0, accel.longitudinalMps2!!, 1e-9)
        assertEquals(-10.0 * Math.toRadians(2.0) / 0.1, accel.lateralMps2!!, 1e-9)
    }
    private fun fix(speedKmh: Double?, courseDeg: Double?, utc: String, nanos: Long) =
        GpsFix(42.5, -71.25, speedKmh, utc, nanos, courseDeg)

    @Test
    fun firstFixYieldsNoAcceleration() {
        val accel = GpsAccelTracker().update(fix(36.0, 90.0, "123519.10", 1_000_000_000L))
        assertNull(accel.lateralMps2)
        assertNull(accel.longitudinalMps2)
    }

    @Test
    fun constantSpeedStraightLineIsZero() {
        val tracker = GpsAccelTracker()
        tracker.update(fix(36.0, 90.0, "123519.10", 1_000_000_000L))
        val accel = tracker.update(fix(36.0, 90.0, "123519.20", 1_100_000_000L))
        assertEquals(0.0, accel.longitudinalMps2!!, 1e-9)
        assertEquals(0.0, accel.lateralMps2!!, 1e-9)
    }

    @Test
    fun speedIncreaseIsPositiveLongitudinal() {
        val tracker = GpsAccelTracker()
        tracker.update(fix(36.0, 90.0, "123519.10", 1_000_000_000L))
        // +3.6 km/h = +1 m/s over 0.1 s = +10 m/s^2.
        val accel = tracker.update(fix(39.6, 90.0, "123519.20", 1_100_000_000L))
        assertEquals(10.0, accel.longitudinalMps2!!, 1e-9)
    }

    @Test
    fun rightTurnIsPositiveLateral() {
        val tracker = GpsAccelTracker()
        tracker.update(fix(36.0, 90.0, "123519.10", 1_000_000_000L))
        // 36 km/h = 10 m/s; +9 deg over 0.1 s = pi/2 rad/s -> 10 * pi/2 m/s^2.
        val accel = tracker.update(fix(36.0, 99.0, "123519.20", 1_100_000_000L))
        assertEquals(10.0 * Math.PI / 2.0, accel.lateralMps2!!, 1e-9)
        assertEquals(0.0, accel.longitudinalMps2!!, 1e-9)
    }

    @Test
    fun headingWrapsAcrossNorth() {
        val tracker = GpsAccelTracker()
        tracker.update(fix(36.0, 359.0, "123519.10", 1_000_000_000L))
        // 359 -> 1 deg is a +2 deg right turn, not -358 deg.
        val accel = tracker.update(fix(36.0, 1.0, "123519.20", 1_100_000_000L))
        assertEquals(10.0 * Math.toRadians(2.0) / 0.1, accel.lateralMps2!!, 1e-9)
    }

    @Test
    fun utcWrapsAcrossMidnight() {
        val tracker = GpsAccelTracker()
        tracker.update(fix(36.0, 90.0, "235959.90", 1_000_000_000L))
        val accel = tracker.update(fix(39.6, 90.0, "000000.10", 1_500_000_000L))
        assertEquals(5.0, accel.longitudinalMps2!!, 1e-9)
    }

    @Test
    fun burstDeliveryUsesFixTimeNotArrivalTime() {
        val tracker = GpsAccelTracker()
        tracker.update(fix(36.0, 90.0, "123519.10", 1_000_000_000L))
        // Second fix arrives only 5 ms later but was measured 0.5 s after the
        // first: dt must come from utc, not the arrival clock.
        val accel = tracker.update(fix(39.6, 90.0, "123519.60", 1_005_000_000L))
        assertEquals(1.0 / 0.5, accel.longitudinalMps2!!, 1e-9)
    }

    @Test
    fun duplicateFixTimestampYieldsNoAcceleration() {
        val tracker = GpsAccelTracker()
        tracker.update(fix(36.0, 90.0, "123519.10", 1_000_000_000L))
        val accel = tracker.update(fix(39.6, 90.0, "123519.10", 1_005_000_000L))
        assertNull(accel.longitudinalMps2)
        assertNull(accel.lateralMps2)
    }

    @Test
    fun missingUtcFallsBackToArrivalClock() {
        val tracker = GpsAccelTracker()
        tracker.update(fix(36.0, 90.0, "", 1_000_000_000L))
        val accel = tracker.update(fix(39.6, 90.0, "", 1_100_000_000L))
        assertEquals(10.0, accel.longitudinalMps2!!, 1e-9)
    }

    @Test
    fun missingFieldsYieldMissingComponents() {
        val tracker = GpsAccelTracker()
        tracker.update(fix(36.0, 90.0, "123519.10", 1_000_000_000L))
        // No speed: neither component can be computed.
        var accel = tracker.update(fix(null, 90.0, "123519.20", 1_100_000_000L))
        assertNull(accel.longitudinalMps2)
        assertNull(accel.lateralMps2)
        // Speed returns but previous fix had none: still no delta.
        accel = tracker.update(fix(36.0, 90.0, "123519.30", 1_200_000_000L))
        assertNull(accel.longitudinalMps2)
        assertEquals(0.0, accel.lateralMps2!!, 1e-9)
    }

    @Test
    fun longGapResetsInsteadOfSmearing() {
        val tracker = GpsAccelTracker()
        tracker.update(fix(36.0, 90.0, "123519.10", 1_000_000_000L))
        val accel = tracker.update(fix(180.0, 270.0, "123529.10", 11_000_000_000L))
        assertNull(accel.longitudinalMps2)
        assertNull(accel.lateralMps2)
        // The fix after the gap becomes the new baseline.
        val next = tracker.update(fix(183.6, 270.0, "123529.20", 11_100_000_000L))
        assertEquals(10.0, next.longitudinalMps2!!, 1e-9)
    }
}
