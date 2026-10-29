package com.citius

/**
 * Lateral and longitudinal acceleration derived from a stream of GPS fixes,
 * as unsmoothed finite differences:
 *
 * - longitudinal = d(speed)/dt; positive means speeding up.
 * - lateral = speed * d(course)/dt; positive means turning right
 *   (course is degrees clockwise from north).
 *
 * dt comes from the fix's own UTC timestamp (`HHMMSS.SSS`): receivers deliver
 * NMEA sentences in bursts, so arrival time can be milliseconds apart for
 * fixes measured a full interval apart, which produces absurd spikes. The
 * monotonic arrival clock is the fallback when a fix has no usable UTC.
 *
 * A component is null when the current or previous fix lacks the fields it
 * needs, and both are null after a gap longer than [maxGapSeconds] so a
 * dropout never smears one delta over a dead interval.
 */
data class GpsAccel(val lateralMps2: Double?, val longitudinalMps2: Double?)

class GpsAccelTracker(private val maxGapSeconds: Double = 3.0) {
    private var lastNanos: Long? = null
    private var lastUtcSec: Double? = null
    private var lastSpeedMps: Double? = null
    private var lastCourseRad: Double? = null

    fun update(fix: GpsFix): GpsAccel {
        val speedMps = fix.speedKmh?.takeIf { it.isFinite() && it >= 0.0 }?.div(3.6)
        val courseRad = fix.courseDeg?.takeIf { it.isFinite() }?.let { Math.toRadians(it) }
        val utcSec = utcSeconds(fix.utc)

        var lateral: Double? = null
        var longitudinal: Double? = null
        val dt = deltaTime(fix.receivedNanos, utcSec)
        if (dt != null) {
            val prevSpeed = lastSpeedMps
            if (speedMps != null && prevSpeed != null) {
                longitudinal = (speedMps - prevSpeed) / dt
            }
            val prevCourse = lastCourseRad
            if (speedMps != null && courseRad != null && prevCourse != null) {
                var delta = (courseRad - prevCourse) % (2.0 * Math.PI)
                if (delta > Math.PI) delta -= 2.0 * Math.PI
                if (delta < -Math.PI) delta += 2.0 * Math.PI
                lateral = speedMps * delta / dt
            }
        }

        lastNanos = fix.receivedNanos
        lastUtcSec = utcSec
        lastSpeedMps = speedMps
        lastCourseRad = courseRad
        return GpsAccel(lateral, longitudinal)
    }

    private fun deltaTime(nanos: Long, utcSec: Double?): Double? {
        val prevUtc = lastUtcSec
        if (utcSec != null && prevUtc != null) {
            val delta = (utcSec - prevUtc + DAY_SECONDS) % DAY_SECONDS
            // Identical timestamps mean two reports of one measurement, not
            // a usable interval -- do not fall back to arrival time here.
            return delta.takeIf { it > 0.0 && it <= maxGapSeconds }
        }
        val prevNanos = lastNanos ?: return null
        val delta = (nanos - prevNanos) / 1e9
        return delta.takeIf { it > 0.0 && it <= maxGapSeconds }
    }

    companion object {
        const val G_MPS2 = 9.80665
        private const val DAY_SECONDS = 86400.0

        /** Seconds-of-day from an `HHMMSS[.SSS]` UTC timestamp, or null. */
        fun utcSeconds(utc: String): Double? {
            if (utc.length < 6) return null
            val h = utc.substring(0, 2).toIntOrNull() ?: return null
            val m = utc.substring(2, 4).toIntOrNull() ?: return null
            val s = utc.substring(4).toDoubleOrNull() ?: return null
            if (h !in 0..23 || m !in 0..59 || s !in 0.0..<60.0) return null
            return h * 3600.0 + m * 60.0 + s
        }
    }
}
