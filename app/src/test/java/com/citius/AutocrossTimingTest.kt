package com.citius

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AutocrossTimingTest {
    // Course on the equator: 1 deg ~ 111320 m in both axes.
    // Start and finish lines both face east (heading 90), so travel east (+lon).
    private val start = TimingLine(GeoPoint(0.001, 0.0), 90.0, 10.0)
    private val finish = TimingLine(GeoPoint(0.001, 0.002), 90.0, 10.0)
    private val course = Course(start, finish, 3.048)
    private val finishX = 0.002 * METERS_PER_DEG // 222.64 m

    private var nanos = 1_000_000_000_000L

    @Test fun stationaryStagingStartsRecordingBeforeAnyStartCrossing() {
        val engine = AutocrossTiming(course.copy(staging = GeoPoint(0.001, -30.0 / METERS_PER_DEG),
            stagingRadiusMeters = 5.0))
        val events = engine.feed(fixSpeed(-30.0, 43000.0, 0.0))
        assertEquals(listOf(AutoEvent.RecordingStarted::class), events.map { it::class })
        assertEquals(AutocrossTiming.State.RECORDING_PRE_START, engine.state)
        nanos += 1_000_000_000L
        assertTrue(engine.feed(fixSpeed(-30.0, 43001.0, 0.0)).isEmpty())
        val (run, _) = drive(engine, -25.0, finishX + 10, 43002.0)
        assertEquals(1, run.filterIsInstance<AutoEvent.TimingStarted>().size)
        assertEquals(1, run.filterIsInstance<AutoEvent.TimingFinished>().size)
        assertEquals(0, run.filterIsInstance<AutoEvent.RecordingStarted>().size)
        assertEquals(AutocrossTiming.State.ARMED, engine.state)
    }

    @Test fun configuredStagingDoesNotStartRecordingAtTheLatePreStartBuffer() {
        val engine = AutocrossTiming(course.copy(staging = GeoPoint(0.002, 0.0), stagingRadiusMeters = 5.0))
        val (events, _) = drive(engine, -10.0, 10.0, 43000.0)
        assertTrue(events.isEmpty())
        assertEquals(AutocrossTiming.State.ARMED, engine.state)
    }

    @Test fun stagingAgainAfterFinishStartsANewRecordingInTheSameSession() {
        val engine = AutocrossTiming(course.copy(
            staging = GeoPoint(0.001, -30.0 / METERS_PER_DEG), stagingRadiusMeters = 5.0))
        val commands = mutableListOf<String>()
        val completions = ArrayDeque<() -> Unit>()
        val camera = CameraReconciler(
            issueStart = { commands += "start"; completions.addLast(it) },
            issueStop = { commands += "stop"; completions.addLast(it) })
        fun accept(events: List<AutoEvent>) {
            for (event in events) when (event) {
                is AutoEvent.RecordingStarted -> {
                    camera.want(true)
                    camera.onCameraState(false, true)
                    completions.removeFirst()()
                }
                is AutoEvent.RecordingStopped -> {
                    camera.want(false)
                    camera.onCameraState(false, false)
                    completions.removeFirst()()
                    camera.want(null) // service releases the closed run's control
                    engine.breakContinuity()
                }
                else -> Unit
            }
        }
        val firstStage = engine.feed(fixSpeed(-30.0, 43000.0, 0.0))
        accept(firstStage)
        nanos += 1_000_000_000L
        val (firstRun, utc) = drive(engine, -25.0, finishX + 10.0, 43001.0)
        accept(firstRun)
        assertEquals(AutocrossTiming.State.ARMED, engine.state)
        assertEquals(listOf("start", "stop"), commands)

        // Simulate returning to staging after the first run's finalization.
        nanos += 30_000_000_000L
        val secondStage = engine.feed(fixSpeed(-30.0, utc + 30.0, 0.0))
        assertEquals(2, secondStage.filterIsInstance<AutoEvent.RecordingStarted>().single().runIndex)
        accept(secondStage)
        nanos += 1_000_000_000L
        val (secondRun, _) = drive(engine, -25.0, finishX + 10.0, utc + 31.0)
        accept(secondRun)
        assertEquals(listOf("start", "stop", "start", "stop"), commands)
        assertTrue(secondRun.all { it.runIndex == 2 })
        assertEquals(1, secondRun.filterIsInstance<AutoEvent.TimingFinished>().size)
        assertEquals(AutocrossTiming.State.ARMED, engine.state)
    }

    @Test fun manualStagingIsIdempotentAndTimerStillWaitsForStart() {
        val engine = AutocrossTiming(course)
        assertTrue(engine.stage(43000.0, nanos) is AutoEvent.RecordingStarted)
        assertNull(engine.stage(43000.1, nanos + 1))
        assertEquals(1, engine.runIndex)
        val (events, _) = drive(engine, -20.0, finishX + 10, 43001.0)
        assertEquals(1, events.filterIsInstance<AutoEvent.TimingStarted>().size)
        assertEquals(1, events.filterIsInstance<AutoEvent.TimingFinished>().size)
        assertEquals(0, events.filterIsInstance<AutoEvent.RecordingStarted>().size)
    }

    private fun utcString(sec: Double): String {
        // Round to whole milliseconds first so 59.9999 does not render as "60.000".
        val ms = Math.round(((sec % 86400.0) + 86400.0) % 86400.0 * 1000.0) % 86_400_000L
        val h = (ms / 3_600_000).toInt()
        val m = (ms % 3_600_000 / 60_000).toInt()
        return String.format(java.util.Locale.US, "%02d%02d%06.3f", h, m, ms % 60_000 / 1000.0)
    }

    private fun fix(xMeters: Double, utcSec: Double, lat: Double = 0.001): GpsFix =
        GpsFix(lat, xMeters / METERS_PER_DEG, 50.0, utcString(utcSec), nanos)

    private fun fixSpeed(xMeters: Double, utcSec: Double, speedKmh: Double): GpsFix =
        GpsFix(0.001, xMeters / METERS_PER_DEG, speedKmh, utcString(utcSec), nanos)

    /** Feeds fixes from x0 to x1 at [dt]-second intervals moving ~[stepMeters] per fix. */
    private fun drive(
        engine: AutocrossTiming, x0: Double, x1: Double,
        utc0: Double, dt: Double = 0.4, stepMeters: Double = 8.0
    ): Pair<List<AutoEvent>, Double> {
        val events = ArrayList<AutoEvent>()
        var x = x0
        var utc = utc0
        events += engine.feed(fix(x, utc))
        while (x < x1) {
            x += stepMeters
            utc += dt
            nanos += (dt * 1e9).toLong()
            events += engine.feed(fix(x, utc))
        }
        return events to utc
    }

    @Test
    fun twoCompletedRunsInOneSession() {
        val engine = AutocrossTiming(course)
        val (first, utc1) = drive(engine, -20.0, finishX + 10.0, 43000.0)
        val runs1 = first.groupBy { it.runIndex }
        assertEquals(1, runs1.keys.size)
        val types = first.map { it::class }
        assertEquals(
            listOf(
                AutoEvent.RecordingStarted::class, AutoEvent.TimingStarted::class,
                AutoEvent.TimingFinished::class, AutoEvent.RecordingStopped::class
            ), types)
        assertEquals(AutocrossTiming.State.ARMED, engine.state)

        // Second approach through the same course produces run 2.
        val (second, _) = drive(engine, -20.0, finishX + 10.0, utc1 + 5.0)
        assertTrue(second.all { it.runIndex == 2 })
        assertEquals(4, second.size)
    }

    @Test
    fun resumedEngineContinuesRunNumbering() {
        // A session resumed with five runs on disk numbers the next run 6.
        val engine = AutocrossTiming(course, initialRunIndex = 5)
        val (events, _) = drive(engine, -20.0, finishX + 10.0, 43000.0)
        assertEquals(4, events.size)
        assertTrue(events.all { it.runIndex == 6 })
        assertEquals(6, engine.runIndex)
    }

    @Test
    fun lappingChainsLapsAcrossStartFinishCrossings() {
        val line = TimingLine(GeoPoint(0.001, 0.0), 90.0, 10.0)
        val engine = AutocrossTiming(Course(line, line, 3.048, lapping = true))
        // Lap 1: crossing the pre-start buffer opens the stint; the S/F line
        // itself starts lap 1's clock.
        val (first, utc1) = drive(engine, -20.0, 100.0, 43000.0)
        assertEquals(
            listOf(AutoEvent.RecordingStarted::class, AutoEvent.TimingStarted::class),
            first.map { it::class })
        assertTrue(first.all { it.runIndex == 1 })
        assertEquals(AutocrossTiming.State.TIMING, engine.state)
        // Drive back around and cross the line again: lap 1 closes, lap 2 opens.
        nanos += 1_000_000_000L
        val (second, utc2) = drive(engine, -20.0, 100.0, utc1 + 5.0)
        assertEquals(
            listOf(AutoEvent.TimingFinished::class, AutoEvent.TimingStarted::class),
            second.map { it::class })
        val finished = second[0] as AutoEvent.TimingFinished
        assertEquals(1, finished.runIndex)
        assertTrue(finished.durationSeconds > 0.0)
        assertEquals(2, second[1].runIndex)
        assertEquals(AutocrossTiming.State.TIMING, engine.state)
        // No GPS-driven stop: the stint only ends on disarm.
        engine.disarm()
        assertEquals(AutocrossTiming.State.ARMED, engine.state)
    }

    @Test
    fun bufferGatesOffsetAroundTimingLines() {
        val engine = AutocrossTiming(course)
        // One coarse segment straddling the pre-start gate only.
        nanos += 400_000_000
        assertTrue(engine.feed(fix(-4.048, 43000.0)).isEmpty())
        nanos += 400_000_000
        val events = engine.feed(fix(-2.048, 43000.4))
        val started = events.single() as AutoEvent.RecordingStarted
        // Crossing at x=-3.048, fraction 0.5 of the 2 m segment.
        assertEquals(43000.2, started.utcSeconds, 1e-6)
        assertEquals(1_000_000_000_000L + 600_000_000L, started.receivedNanos)
    }

    @Test
    fun durationExcludesBuffers() {
        val engine = AutocrossTiming(course)
        val (events, _) = drive(engine, -10.0, finishX + 10.0, 43000.0)
        val start = events.filterIsInstance<AutoEvent.TimingStarted>().single()
        val finish = events.filterIsInstance<AutoEvent.TimingFinished>().single()
        // Distance between the timing lines is finishX; speed is 20 m/s.
        assertEquals(finishX / 20.0, finish.durationSeconds, 0.05)
        assertEquals(finish.utcSeconds - start.utcSeconds, finish.durationSeconds, 1e-9)
        // Recording started ~3.048 m before the start crossing.
        assertEquals(3.048 / 20.0, start.utcSeconds -
            (events.first() as AutoEvent.RecordingStarted).utcSeconds, 0.05)
    }

    @Test
    fun coarseSegmentCrossingMultipleGatesKeepsOrder() {
        val engine = AutocrossTiming(course)
        engine.feed(fix(-20.0, 43000.0))
        nanos += 400_000_000
        // Jumps over pre-start AND start in one segment: both events, in order.
        val events = engine.feed(fix(5.0, 43000.4))
        assertEquals(
            listOf(AutoEvent.RecordingStarted::class, AutoEvent.TimingStarted::class),
            events.map { it::class })
        val timingStart = events[1] as AutoEvent.TimingStarted
        assertEquals(43000.0 + 0.4 * (20.0 / 25.0), timingStart.utcSeconds, 1e-6)
    }

    @Test
    fun crossingBeyondGateWidthIgnored() {
        // Drive east 6 m south of the line center: outside the 10 m gate.
        val engine = AutocrossTiming(course)
        val ev = ArrayList<AutoEvent>()
        var utc = 43000.0
        var x = -20.0
        val offsetLat = 0.001 - 6.0 / METERS_PER_DEG
        ev += engine.feed(GpsFix(offsetLat, x / METERS_PER_DEG, 50.0, utcString(utc), nanos))
        while (x < finishX + 10.0) {
            x += 8.0; utc += 0.4; nanos += 400_000_000
            ev += engine.feed(GpsFix(offsetLat, x / METERS_PER_DEG, 50.0, utcString(utc), nanos))
        }
        assertTrue(ev.isEmpty())
        assertEquals(AutocrossTiming.State.ARMED, engine.state)
    }

    @Test
    fun stationaryAfterFinishStopsRecordingAfterTenSeconds() {
        val engine = AutocrossTiming(course)
        engine.stage(43000.0, nanos)
        val (_, utc0) = drive(engine, -20.0, finishX - 4.0, 43001.0)
        var utc = utc0
        nanos += 400_000_000; utc += 0.4
        val finishEvents = engine.feed(fix(finishX + 1.5, utc))
        assertTrue(finishEvents.any { it is AutoEvent.TimingFinished })
        assertEquals(AutocrossTiming.State.RECORDING_POST_FINISH, engine.state)
        val stopped = ArrayList<AutoEvent>()
        repeat(12) {
            nanos += 1_000_000_000; utc += 1.0
            stopped += engine.feed(fixSpeed(finishX + 1.5, utc, 0.0))
            if (it < 9) assertEquals(AutocrossTiming.State.RECORDING_POST_FINISH, engine.state)
        }
        assertEquals(1, stopped.filterIsInstance<AutoEvent.RecordingStopped>().size)
        assertEquals(AutocrossTiming.State.ARMED, engine.state)
    }

    @Test
    fun movingAfterFinishResetsStationaryTimer() {
        val engine = AutocrossTiming(course)
        engine.stage(43000.0, nanos)
        val (_, utc0) = drive(engine, -20.0, finishX - 4.0, 43001.0)
        var utc = utc0
        nanos += 400_000_000; utc += 0.4
        engine.feed(fix(finishX + 0.5, utc))
        repeat(8) { nanos += 1_000_000_000; utc += 1.0; engine.feed(fixSpeed(finishX + 0.5, utc, 0.0)) }
        nanos += 1_000_000_000; utc += 1.0
        engine.feed(fix(finishX + 1.0, utc)) // creeps forward: not stationary
        repeat(8) { nanos += 1_000_000_000; utc += 1.0; engine.feed(fixSpeed(finishX + 1.0, utc, 0.0)) }
        assertEquals(AutocrossTiming.State.RECORDING_POST_FINISH, engine.state)
    }

    @Test
    fun backwardMovementDoesNotTrigger() {
        val engine = AutocrossTiming(course)
        // Two fixes on the far side of the pre-start gate moving backwards.
        engine.feed(fix(-2.0, 43000.0))
        nanos += 400_000_000
        assertTrue(engine.feed(fix(-3.0, 43000.4)).isEmpty())
        assertEquals(AutocrossTiming.State.ARMED, engine.state)
    }

    @Test
    fun firstFixAlreadyPastGateIgnored() {
        val engine = AutocrossTiming(course)
        // First fix after arming is beyond the start line: only anchors.
        assertTrue(engine.feed(fix(50.0, 43000.0)).isEmpty())
        nanos += 400_000_000
        assertTrue(engine.feed(fix(60.0, 43000.4)).isEmpty())
        assertEquals(AutocrossTiming.State.ARMED, engine.state)
    }

    @Test
    fun duplicateAndOutOfOrderUtcIgnored() {
        val engine = AutocrossTiming(course)
        engine.feed(fix(-5.0, 43000.0))
        // Same UTC, later arrival: rejected, no crossing.
        nanos += 100_000_000
        assertTrue(engine.feed(fix(-1.0, 43000.0)).isEmpty())
        // Backward UTC: breaks continuity; the jump over the gates is not bridged.
        nanos += 100_000_000
        assertTrue(engine.feed(fix(5.0, 42999.0)).isEmpty())
        assertEquals(AutocrossTiming.State.ARMED, engine.state)
        // Continuity resumes from the re-anchored fix; a normal run can still start.
        nanos += 400_000_000
        engine.feed(fix(-5.0, 43001.0))
        nanos += 400_000_000
        assertTrue(engine.feed(fix(0.5, 43001.4)).isNotEmpty())
    }

    @Test
    fun staleGapDoesNotInferCrossings() {
        val engine = AutocrossTiming(course)
        engine.feed(fix(-10.0, 43000.0))
        // 5 s dead interval: the segment reaching the far side must not start a run.
        nanos += 5_000_000_000L
        assertTrue(engine.feed(fix(10.0, 43005.0)).isEmpty())
        assertEquals(AutocrossTiming.State.ARMED, engine.state)
    }

    @Test
    fun timingSurvivesGapButNoBridging() {
        val engine = AutocrossTiming(course)
        drive(engine, -10.0, 40.0, 43000.0, dt = 0.4, stepMeters = 8.0)
        assertEquals(AutocrossTiming.State.TIMING, engine.state)
        // GPS drops for 5 s mid-run: no finish inferred inside the gap...
        nanos += 200_000_000
        engine.feed(fix(60.0, 43003.0))
        nanos += 5_000_000_000L
        assertTrue(engine.feed(fix(finishX + 1.0, 43008.0)).isEmpty())
        // ...but the engine is still timing for an honest finish afterwards? No:
        // continuity broke at the far side of the finish, so no TimingFinished.
        assertEquals(AutocrossTiming.State.TIMING, engine.state)
    }

    @Test
    fun midnightWrapHandled() {
        val engine = AutocrossTiming(course)
        val (events, _) = drive(engine, -10.0, finishX + 10.0, 86398.0, dt = 0.4, stepMeters = 8.0)
        assertEquals(4, events.size)
        val finished = events.filterIsInstance<AutoEvent.TimingFinished>().single()
        assertTrue(finished.utcSeconds > 86400.0) // unwrapped past midnight
        assertEquals(finishX / 20.0, finished.durationSeconds, 0.05)
    }

    @Test
    fun implausibleJumpRejected() {
        val engine = AutocrossTiming(course)
        engine.feed(fix(-10.0, 43000.0))
        nanos += 400_000_000
        // 5 km in 0.4 s: rejected, and not used to bridge the gates.
        assertTrue(engine.feed(fix(5000.0, 43000.4)).isEmpty())
        assertEquals(AutocrossTiming.State.ARMED, engine.state)
    }

    @Test
    fun stationaryJitterDoesNotRetrigger() {
        val engine = AutocrossTiming(course)
        engine.feed(fix(-3.5, 43000.0))
        // GPS jitter of ~0.2 m short of the pre-start gate: no start.
        var utc = 43000.4
        repeat(20) {
            nanos += 400_000_000
            utc += 0.4
            val jitter = if (it % 2 == 0) 0.2 else -0.2
            assertTrue(engine.feed(fix(-3.7 + jitter, utc)).isEmpty())
        }
        assertEquals(AutocrossTiming.State.ARMED, engine.state)
    }

    @Test
    fun abortBeforeFinishLeavesHonestState() {
        val engine = AutocrossTiming(course)
        val (events, _) = drive(engine, -10.0, 20.0, 43000.0)
        assertEquals(
            listOf(AutoEvent.RecordingStarted::class, AutoEvent.TimingStarted::class),
            events.map { it::class })
        assertEquals(AutocrossTiming.State.TIMING, engine.state)
        // Abort: whatever the caller does, there is no fabricated finish.
        engine.disarm()
        assertEquals(AutocrossTiming.State.ARMED, engine.state)
    }

    @Test
    fun abortBeforeTimingStartLeavesHonestState() {
        val engine = AutocrossTiming(course)
        engine.feed(fix(-6.0, 43000.0))
        nanos += 400_000_000
        val events = engine.feed(fix(-2.0, 43000.4))
        assertEquals(listOf(AutoEvent.RecordingStarted::class), events.map { it::class })
        assertEquals(AutocrossTiming.State.RECORDING_PRE_START, engine.state)
        // Driver bails out (session ended mid-recording): nothing is fabricated.
        engine.disarm()
        assertEquals(AutocrossTiming.State.ARMED, engine.state)
    }

    @Test
    fun slowCrawlStillTriggersGates() {
        // Rolling to the line at 1 m/s: 0.1 m per 100 ms fix, speed reported 3.6 km/h.
        val engine = AutocrossTiming(course)
        val events = ArrayList<AutoEvent>()
        var utc = 43000.0
        var x = -3.548
        events += engine.feed(fixSpeed(x, utc, 3.6))
        while (x < 0.5) {
            x += 0.1
            utc += 0.1
            nanos += 100_000_000
            events += engine.feed(fixSpeed(x, utc, 3.6))
        }
        val started = events.filterIsInstance<AutoEvent.RecordingStarted>().single()
        val timing = events.filterIsInstance<AutoEvent.TimingStarted>().single()
        // Pre-start gate at x=-3.048 falls exactly on fix #5.
        assertEquals(43000.5, started.utcSeconds, 1e-6)
        // Start line at x=0 crossed at t=0.48 of the x=-0.048..0.052 segment.
        assertEquals(43003.548, timing.utcSeconds, 1e-6)
        assertEquals(AutocrossTiming.State.TIMING, engine.state)
    }

    @Test
    fun zeroSpeedJitterAcrossGateIgnored() {
        val engine = AutocrossTiming(course)
        // Reported speed 0: even segments straddling the gate are stationary.
        engine.feed(fixSpeed(-3.5, 43000.0, 0.0))
        var utc = 43000.1
        repeat(20) {
            nanos += 100_000_000
            utc += 0.1
            val jitter = if (it % 2 == 0) -2.9 else -3.5 // crosses -3.048 both ways
            assertTrue(engine.feed(fixSpeed(jitter, utc, 0.0)).isEmpty())
        }
        assertEquals(AutocrossTiming.State.ARMED, engine.state)
    }

    @Test
    fun backwardFixWhileTimingRejectedThenFinishNormal() {
        val engine = AutocrossTiming(course)
        val (_, utc) = drive(engine, -10.0, 20.0, 43000.0)
        assertEquals(AutocrossTiming.State.TIMING, engine.state)
        // A backward GPS timestamp is rejected without touching time context.
        nanos += 400_000_000
        assertTrue(engine.feed(fix(24.0, utc - 1.0)).isEmpty())
        // The next valid segment still produces a normal duration.
        nanos += 400_000_000
        val (events, _) = drive(engine, 24.0, finishX + 10.0, utc + 0.4)
        val finished = events.filterIsInstance<AutoEvent.TimingFinished>().single()
        assertTrue(finished.durationSeconds in 1.0..60.0)
        assertTrue(finished.utcSeconds < 86400.0)
    }

    @Test
    fun midnightDropoutKeepsDayContext() {
        val engine = AutocrossTiming(course)
        val (startEvents, utc1) = drive(engine, -10.0, 200.0, 86395.0, dt = 0.4, stepMeters = 8.0)
        assertEquals(AutocrossTiming.State.TIMING, engine.state)
        // 3 s dropout before the finish: the gap is re-anchored, not bridged.
        nanos += 3_000_000_000L
        assertTrue(engine.feed(fix(210.0, utc1 + 3.0)).isEmpty())
        // Resume: the segment after the gap legitimately crosses finish + post-finish.
        nanos += 400_000_000
        val events = engine.feed(fix(235.0, utc1 + 3.4))
        val finished = events.filterIsInstance<AutoEvent.TimingFinished>().single()
        assertTrue("utc=${finished.utcSeconds}", finished.utcSeconds > 86400.0)
        // The 3 s dropout is real elapsed time: honestly included in the run duration.
        assertEquals(finishX / 20.0 + 3.0, finished.durationSeconds, 1.0)
        assertTrue(events.any { it is AutoEvent.RecordingStopped })
        assertEquals(AutocrossTiming.State.ARMED, engine.state)
    }

    @Test
    fun arrivalGapDoesNotBridgeSmallUtcDelta() {
        // Queued stream: GPS time advanced 0.1 s but fixes arrived 3 s apart.
        val engine = AutocrossTiming(course)
        engine.feed(fix(-5.0, 43000.0))
        nanos += 3_000_000_000L
        assertTrue(engine.feed(fix(5.0, 43000.1)).isEmpty())
        assertEquals(AutocrossTiming.State.ARMED, engine.state)
    }

    @Test
    fun runCycleInOneSegmentEndsArmed() {
        // Degenerate course: start and finish share the same line.
        val same = Course(start, TimingLine(GeoPoint(0.001, 0.0), 90.0, 10.0), 3.048)
        val engine = AutocrossTiming(same)
        engine.feed(fix(-6.0, 43000.0))
        nanos += 400_000_000
        val events = engine.feed(fix(6.0, 43000.4))
        assertEquals(
            listOf(
                AutoEvent.RecordingStarted::class, AutoEvent.TimingStarted::class,
                AutoEvent.TimingFinished::class, AutoEvent.RecordingStopped::class
            ), events.map { it::class })
        assertEquals(AutocrossTiming.State.ARMED, engine.state)
        assertEquals(1, engine.runIndex)
    }

    private companion object {
        const val METERS_PER_DEG = 111_320.0
    }
}
