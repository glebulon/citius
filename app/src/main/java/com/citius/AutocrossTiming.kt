package com.citius

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.roundToLong
import kotlin.math.sin

/** WGS84 position used by the autocross timing engine. Free of Android types. */
data class GeoPoint(val latitude: Double, val longitude: Double) {
    init {
        require(latitude.isFinite() && latitude in -90.0..90.0) { "Invalid latitude" }
        require(longitude.isFinite() && longitude in -180.0..180.0) { "Invalid longitude" }
    }
}

/**
 * A timing gate: an infinite line through [center], perpendicular to
 * [headingDeg] (direction of travel, degrees clockwise from north), limited to
 * [widthMeters] across. Crossing it means moving from the approach side
 * (negative along-heading distance) to the far side.
 */
data class TimingLine(
    val center: GeoPoint,
    val headingDeg: Double,
    val widthMeters: Double = 10.0
) {
    init {
        require(headingDeg.isFinite()) { "Heading must be finite" }
        require(widthMeters.isFinite() && widthMeters in 0.1..1000.0) {
            "Gate width must be between 0.1 and 1000 meters"
        }
    }
}

/**
 * Autocross course: separate [start] and [finish] timing lines plus a
 * [staging] area where recording begins, even while stationary. Timing runs
 * exactly from start to finish; recording ends [bufferMeters] after finish.
 * Older courses without staging retain the pre-start buffer trigger.
 */
data class Course(
    val start: TimingLine,
    val finish: TimingLine,
    val bufferMeters: Double = 3.048,
    val staging: GeoPoint? = null,
    val stagingRadiusMeters: Double = 20.0,
    /** Optional split gates stored with the track; sectors are computed between consecutive gates. */
    val sectors: List<TimingLine> = emptyList(),
    /**
     * True for circuit/track-day courses: [start] is the Start/Finish trap,
     * laps chain continuously at each crossing, and recording runs until the
     * session is ended. False keeps the autocross stage→start→finish flow.
     */
    val lapping: Boolean = false
) {
    init {
        require(stagingRadiusMeters.isFinite() && stagingRadiusMeters in 1.0..100.0) {
            "Staging radius must be between 1 and 100 meters"
        }
        require(bufferMeters.isFinite() && bufferMeters > 0.0 && bufferMeters <= 100.0) {
            "Buffer must be between 0 and 100 meters"
        }
    }
}

/** Events emitted by [AutocrossTiming.feed]. All times are interpolated at the gate crossing. */
sealed interface AutoEvent {
    /** 1-based run number within the armed session. */
    val runIndex: Int

    /** Interpolated GPS UTC time-of-day in seconds (unwrapped; may exceed 86400 past midnight). */
    val utcSeconds: Double

    /** Interpolated phone monotonic `elapsedRealtimeNanos` at the crossing; use for log markers. */
    val receivedNanos: Long

    /** Entered staging, staged manually, or crossed a legacy pre-start trigger. */
    data class RecordingStarted(
        override val runIndex: Int,
        override val utcSeconds: Double,
        override val receivedNanos: Long
    ) : AutoEvent

    /** Crossed the start line; timing begins exactly here (buffer excluded). */
    data class TimingStarted(
        override val runIndex: Int,
        override val utcSeconds: Double,
        override val receivedNanos: Long
    ) : AutoEvent

    /** Crossed the finish line; [durationSeconds] excludes both buffers. */
    data class TimingFinished(
        override val runIndex: Int,
        override val utcSeconds: Double,
        override val receivedNanos: Long,
        val durationSeconds: Double
    ) : AutoEvent

    /** Crossed the post-finish trigger gate; recording should stop now. */
    data class RecordingStopped(
        override val runIndex: Int,
        override val utcSeconds: Double,
        override val receivedNanos: Long
    ) : AutoEvent
}

/**
 * Autocross run-timing engine. Feed validated [GpsFix]es; it detects
 * interpolated line crossings on a local tangent plane and emits [AutoEvent]s.
 * The engine stays armed after each run until [disarm] — each post-finish
 * crossing resets it for the next run.
 *
 * Robustness rules:
 * - fixes must have strictly increasing GPS UTC and monotonic receivedNanos.
 *   UTC wraps only at a real midnight boundary (previous fix late in the day,
 *   next early in the next day); any other backward step is rejected without
 *   disturbing the last accepted time or position. The unwrapped day context
 *   survives trajectory resets so an active run's clock stays correct;
 * - a gap longer than [maxGapSeconds] in either the GPS UTC stream OR the
 *   monotonic arrival stream breaks continuity — gates inside a dead or
 *   backfilled (queued) interval are never inferred, though a run already
 *   TIMING keeps its clock;
 * - implied segment speed above [maxSpeedMps] is rejected as an implausible
 *   jump and never bridged;
 * - a segment is only evaluated for crossings when it shows genuine motion:
 *   more than an epsilon of position change, and — when the receiver reports
 *   a speed — not near-stationary ([minReportedSpeedKmh]). Slow but real
 *   approaches (walking pace, crawl to the line) still trigger gates;
 * - several ordered gates may fall inside one GPS segment; they are processed
 *   in geometric order so a coarse sample cannot skip the timing start. A
 *   segment never starts a new run after also ending one.
 *
 * Timing uses the fix's own GPS UTC, never the phone clock. Not thread-safe;
 * feed from one thread (the app's main thread).
 */
class AutocrossTiming(
    val course: Course,
    private val maxGapSeconds: Double = 2.0,
    private val maxGapNanos: Long = 2_000_000_000L,
    private val minReportedSpeedKmh: Double = 0.5,
    private val maxSpeedMps: Double = 100.0,
    /** Seed for [runIndex] when resuming a session with runs already on disk. */
    initialRunIndex: Int = 0,
    /** After the finish, recording also stops once the car has been stationary this long. */
    private val postFinishStopSeconds: Double = 10.0
) {
    enum class State { ARMED, RECORDING_PRE_START, TIMING, RECORDING_POST_FINISH }

    var state = State.ARMED
        private set
    var runIndex = initialRunIndex
        private set

    private class Gate(val x: Double, val y: Double, val hx: Double, val hy: Double, val halfWidth: Double)

    private val lat0 = (course.start.center.latitude + course.finish.center.latitude) / 2.0
    private val metersPerDegLat = 111_320.0
    private val metersPerDegLon = 111_320.0 * cos(Math.toRadians(lat0))
    private val lon0 = course.start.center.longitude

    private fun project(p: GeoPoint): DoubleArray = doubleArrayOf(
        (p.longitude - lon0) * metersPerDegLon,
        (p.latitude - lat0) * metersPerDegLat
    )

    private fun gate(line: TimingLine, offsetAlongHeading: Double): Gate {
        val c = project(line.center)
        val rad = Math.toRadians(line.headingDeg)
        val hx = sin(rad) // east component
        val hy = cos(rad) // north component
        return Gate(c[0] + hx * offsetAlongHeading, c[1] + hy * offsetAlongHeading,
            hx, hy, line.widthMeters / 2.0)
    }

    // Ordered trigger sequence: buffer gate before start, start, finish, buffer gate after finish.
    private val preStart = gate(course.start, -course.bufferMeters)
    private val start = gate(course.start, 0.0)
    private val finish = gate(course.finish, 0.0)
    private val postFinish = gate(course.finish, +course.bufferMeters)

    // Time context: survives trajectory resets so an active run's clock and
    // the day-unwrap stay correct across gaps and breakContinuity().
    private var lastRawUtc = Double.NaN
    private var lastUtcSec = Double.NaN
    private var lastNanos = 0L
    private var hasAccepted = false

    // Trajectory anchor for crossing detection; cleared by gaps/breakContinuity.
    private var prevX = 0.0
    private var prevY = 0.0
    private var prevUtcSec = 0.0
    private var prevNanos = 0L
    private var hasPrev = false

    private var timingStartUtc = 0.0
    /**
     * After a staged run begins, the car must leave the staging circle before
     * it can re-stage — otherwise a car parked in staging after an abort or a
     * finished run would instantly open the next run on the very next fix.
     */
    private var stagingLatch = false

    /** Unwrapped GPS time the car first stood still after the finish; null while moving. */
    private var stoppedSinceUtc: Double? = null

    /** Drops the trajectory anchor only; the next fix re-anchors and cannot trigger a gate. */
    fun breakContinuity() {
        hasPrev = false
    }

    fun disarm() {
        state = State.ARMED
        hasPrev = false
        stagingLatch = false
    }

    /** Start recording while waiting in staging; the timer still waits for the start gate. */
    fun stage(utcSeconds: Double, receivedNanos: Long): AutoEvent.RecordingStarted? {
        if (state != State.ARMED || !utcSeconds.isFinite()) return null
        runIndex++
        state = State.RECORDING_PRE_START
        stagingLatch = true
        return AutoEvent.RecordingStarted(runIndex, utcSeconds, receivedNanos)
    }

    /**
     * Consumes one fix and returns the events it triggered (possibly several in
     * one segment, in crossing order). Rejected or non-triggering fixes return
     * an empty list.
     */
    fun feed(fix: GpsFix): List<AutoEvent> {
        val rawUtc = GpsAccelTracker.utcSeconds(fix.utc) ?: run {
            hasPrev = false // fix without usable UTC cannot extend continuity
            return emptyList()
        }

        // Global ordering checks against the last ACCEPTED fix. Rejections here
        // leave both time context and trajectory anchor untouched.
        if (hasAccepted) {
            if (fix.receivedNanos <= lastNanos) return emptyList() // non-monotonic arrival
            val rawDelta = rawUtc - lastRawUtc
            val wrapsMidnight = lastRawUtc > DAY_SECONDS - 3600.0 && rawUtc < 3600.0
            val delta = when {
                rawDelta > 0.0 -> rawDelta
                wrapsMidnight -> rawDelta + DAY_SECONDS
                else -> return emptyList() // backward or duplicate GPS timestamp
            }
            accept(fix, rawUtc, lastUtcSec + delta)
        } else {
            accept(fix, rawUtc, rawUtc)
        }

        val p = project(GeoPoint(fix.latitude, fix.longitude))
        if (!course.lapping) course.staging?.let { staging ->
            val s = project(staging)
            val inside = kotlin.math.hypot(p[0] - s[0], p[1] - s[1]) <= course.stagingRadiusMeters
            if (!inside) stagingLatch = false
            if (state == State.ARMED && inside && !stagingLatch) {
                anchor(p[0], p[1])
                return listOfNotNull(stage(lastUtcSec, fix.receivedNanos))
            }
        }
        val delta = lastUtcSec - prevUtcSec
        val arrivalGap = fix.receivedNanos - prevNanos
        if (!hasPrev || delta > maxGapSeconds || arrivalGap > maxGapNanos) {
            // No continuity (or a dead/queued interval): re-anchor only. The
            // unwrapped clock keeps its day context; a TIMING run keeps running
            // but no trajectory is bridged across the gap.
            anchor(p[0], p[1])
            return emptyList()
        }
        val dx = p[0] - prevX
        val dy = p[1] - prevY
        val moved = kotlin.math.hypot(dx, dy)
        if (moved / delta > maxSpeedMps) {
            anchor(p[0], p[1])
            return emptyList() // implausible jump: do not bridge
        }
        val stationary = moved < 1e-6 ||
            (fix.speedKmh != null && fix.speedKmh < minReportedSpeedKmh)
        val prevUtc = prevUtcSec
        val prevNanos = prevNanos
        val prevX = prevX
        val prevY = prevY
        anchor(p[0], p[1])
        if (state == State.RECORDING_POST_FINISH && !course.lapping) {
            if (!stationary) {
                stoppedSinceUtc = null
            } else {
                val since = stoppedSinceUtc ?: lastUtcSec.also { stoppedSinceUtc = it }
                if (lastUtcSec - since >= postFinishStopSeconds) {
                    state = State.ARMED
                    stoppedSinceUtc = null
                    return listOf(AutoEvent.RecordingStopped(runIndex, lastUtcSec, fix.receivedNanos))
                }
            }
        }
        if (stationary) return emptyList()

        // All gates this segment crosses, in geometric order along the segment.
        val crossings = listOf(preStart, start, finish, postFinish)
            .mapIndexedNotNull { index, g ->
                crossingFraction(prevX, prevY, p[0], p[1], g)?.let { it to index }
            }
            .sortedBy { it.first }

        val events = ArrayList<AutoEvent>()
        for ((t, gateIndex) in crossings) {
            val utc = prevUtc + delta * t
            val nanos = prevNanos + ((fix.receivedNanos - prevNanos) * t).roundToLong()
            if (course.lapping) {
                // Track-day mode: the start gate is the Start/Finish trap. The
                // first crossing opens the stint and starts lap 1; every later
                // crossing closes the running lap and opens the next in one
                // step. Nothing GPS-side stops recording — END SESSION does.
                when (state) {
                    State.ARMED -> when (gateIndex) {
                        0 -> {
                            runIndex++
                            state = State.RECORDING_PRE_START
                            events += AutoEvent.RecordingStarted(runIndex, utc, nanos)
                        }
                        1 -> {
                            runIndex++
                            state = State.TIMING
                            timingStartUtc = utc
                            events += AutoEvent.RecordingStarted(runIndex, utc, nanos)
                            events += AutoEvent.TimingStarted(runIndex, utc, nanos)
                        }
                        else -> Unit
                    }
                    State.RECORDING_PRE_START -> if (gateIndex == 1) {
                        state = State.TIMING
                        timingStartUtc = utc
                        events += AutoEvent.TimingStarted(runIndex, utc, nanos)
                    }
                    State.TIMING -> if (gateIndex == 1) {
                        events += AutoEvent.TimingFinished(runIndex, utc, nanos, utc - timingStartUtc)
                        runIndex++
                        timingStartUtc = utc
                        events += AutoEvent.TimingStarted(runIndex, utc, nanos)
                    }
                    State.RECORDING_POST_FINISH -> Unit
                }
            } else when (state) {
                State.ARMED -> if (gateIndex == 0 && course.staging == null) {
                    runIndex++
                    state = State.RECORDING_PRE_START
                    events += AutoEvent.RecordingStarted(runIndex, utc, nanos)
                }
                State.RECORDING_PRE_START -> when (gateIndex) {
                    1 -> {
                        state = State.TIMING
                        timingStartUtc = utc
                        events += AutoEvent.TimingStarted(runIndex, utc, nanos)
                    }
                    2 -> { // finish without a start crossing: abort the run
                        state = State.ARMED
                        events += AutoEvent.RecordingStopped(runIndex, utc, nanos)
                    }
                    else -> Unit
                }
                State.TIMING -> if (gateIndex == 2) {
                    state = State.RECORDING_POST_FINISH
                    stoppedSinceUtc = null
                    events += AutoEvent.TimingFinished(runIndex, utc, nanos, utc - timingStartUtc)
                }
                State.RECORDING_POST_FINISH -> if (gateIndex == 3) {
                    state = State.ARMED
                    events += AutoEvent.RecordingStopped(runIndex, utc, nanos)
                }
            }
            // A run that just ended must not retrigger inside the same segment.
            if (events.lastOrNull() is AutoEvent.RecordingStopped) break
        }
        return events
    }

    private fun accept(fix: GpsFix, rawUtc: Double, utcSec: Double) {
        lastRawUtc = rawUtc
        lastUtcSec = utcSec
        lastNanos = fix.receivedNanos
        hasAccepted = true
    }

    private fun anchor(x: Double, y: Double) {
        prevX = x
        prevY = y
        prevUtcSec = lastUtcSec
        prevNanos = lastNanos
        hasPrev = true
    }

    /**
     * Segment-fraction `t` in (0,1] where the path (x0,y0)→(x1,y1) crosses
     * gate [g], or null. Requires a forward-only crossing (approach side to
     * far side) inside the gate's finite width.
     */
    private fun crossingFraction(x0: Double, y0: Double, x1: Double, y1: Double, g: Gate): Double? {
        val s0 = (x0 - g.x) * g.hx + (y0 - g.y) * g.hy
        if (s0 >= 0.0) return null // already on/past the far side: no retrigger
        val s1 = (x1 - g.x) * g.hx + (y1 - g.y) * g.hy
        if (s1 < 0.0) return null
        val t = s0 / (s0 - s1)
        if (t <= 0.0 || t > 1.0) return null
        // Lateral offset at the crossing point, gate-perpendicular axis.
        val nx = g.hy
        val ny = -g.hx
        val cx = x0 + (x1 - x0) * t - g.x
        val cy = y0 + (y1 - y0) * t - g.y
        return if (abs(cx * nx + cy * ny) <= g.halfWidth) t else null
    }

    private companion object {
        const val DAY_SECONDS = 86400.0
    }
}
