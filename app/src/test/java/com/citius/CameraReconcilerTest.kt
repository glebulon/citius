package com.citius

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CameraReconcilerTest {
    private val issued = ArrayList<String>()
    private val settles = ArrayList<() -> Unit>()
    private var busy = false
    private var recording = false
    private val reconciler = CameraReconciler(
        issueStart = { settled -> issued += "start"; settles += settled },
        issueStop = { settled -> issued += "stop"; settles += settled }
    )

    private fun camera(busy: Boolean, recording: Boolean) {
        this.busy = busy
        this.recording = recording
        reconciler.onCameraState(busy, recording)
    }

    private fun settleLast() = settles.removeAt(settles.lastIndex)()

    @Test fun unavailableIdleCannotStartUntilTrustedStateReturns() {
        reconciler.onCameraState(false, false, available = false)
        reconciler.want(true)
        assertTrue(issued.isEmpty())
        assertTrue(reconciler.waitingForCamera)
        reconciler.onCameraState(false, false, available = true)
        assertEquals(listOf("start"), issued)
    }

    @Test fun emptyFinishOrCachedIdleDuringLinkLossCannotRestartCapture() {
        val timers = ArrayList<() -> Unit>()
        val r = scheduled(timers)
        r.want(true)
        r.onCameraState(false, true)
        settleLast()
        r.onCameraState(false, false, available = false)
        timers.toList().forEach { it() }
        assertEquals(listOf("start"), issued)
        r.want(false)
        assertEquals(listOf("start", "stop"), issued)
    }

    @Test fun duplicateStartCompletionCannotReleaseQueuedStop() {
        reconciler.want(true)
        val oldStart = settles.removeAt(0)
        camera(false, true)
        reconciler.want(false)
        oldStart()
        assertEquals(listOf("start", "stop"), issued)
        oldStart()
        assertTrue(reconciler.inFlight)
        assertEquals(listOf("start", "stop"), issued)
        camera(false, false)
        settleLast()
        assertTrue(reconciler.satisfied)
    }

    @Test fun retryDoesNotResetAnActiveCommandOrAnIdleRequest() {
        assertFalse(reconciler.retry())
        reconciler.want(true)
        assertFalse(reconciler.retry())
        settleLast()
        assertTrue(reconciler.retry())
        assertEquals(listOf("start", "start"), issued)
    }

    @Test fun twoRunsInOneArmedSessionStartAndStopIndependently() {
        repeat(2) {
            reconciler.want(true)
            camera(false, true)
            settleLast()
            assertTrue(reconciler.satisfied)
            reconciler.want(false)
            camera(false, false)
            settleLast()
            assertTrue(reconciler.satisfied)
            reconciler.want(null)
        }
        assertEquals(listOf("start", "stop", "start", "stop"), issued)
    }

    @Test fun busyIdleIsNotACompletedStop() {
        camera(true, false)
        reconciler.want(false)
        assertFalse(reconciler.satisfied)
        assertTrue(issued.isEmpty())
        camera(false, false)
        assertTrue(reconciler.satisfied)
    }

    @Test
    fun stopDuringPendingStartIsQueuedNotLost() {
        reconciler.want(true)
        assertEquals(listOf("start"), issued)
        // While the start is still in flight, change our mind.
        reconciler.want(false)
        assertEquals(listOf("start"), issued) // never overlaps
        camera(busy = true, recording = false)
        camera(busy = false, recording = true) // start took effect
        settleLast() // start attempt finished
        assertEquals(listOf("start", "stop"), issued) // queued stop now issues
    }

    @Test
    fun busyCameraQueuesDesiredState() {
        camera(busy = true, recording = false)
        reconciler.want(true)
        assertTrue(issued.isEmpty())
        assertTrue(reconciler.waitingForCamera)
        camera(busy = false, recording = false)
        assertEquals(listOf("start"), issued)
        assertFalse(reconciler.waitingForCamera)
    }

    @Test
    fun failedStartIsNotRetriedOrRearmed() {
        reconciler.want(true)
        assertEquals(listOf("start"), issued)
        camera(busy = false, recording = false) // start failed: still idle
        settleLast()
        assertTrue(reconciler.failed)
        assertEquals(listOf("start"), issued) // no automatic retry
        // A new explicit request retries once.
        reconciler.want(false)
        reconciler.want(true)
        assertEquals(listOf("start", "start"), issued)
    }

    @Test
    fun failedStartRetriesAutomaticallyUpToLimit() {
        val timers = ArrayList<() -> Unit>()
        val r = CameraReconciler(
            issueStart = { settled -> issued += "start"; settles += settled },
            issueStop = { settled -> issued += "stop"; settles += settled },
            schedule = { _, task -> timers += task },
            maxStartRetries = 2
        )
        r.want(true)
        r.onCameraState(busy = false, recording = false)
        settleLast()
        assertEquals(1, timers.size)
        timers.removeAt(0)()
        assertEquals(listOf("start", "start"), issued)
        settleLast()
        timers.removeAt(0)()
        assertEquals(listOf("start", "start", "start"), issued)
        settleLast()
        assertTrue(timers.isEmpty()) // limit reached
        assertTrue(r.failed)
    }

    @Test
    fun pendingRetryIsCancelledWhenDesireChangesOrCameraRecords() {
        val timers = ArrayList<() -> Unit>()
        val r = CameraReconciler(
            issueStart = { settled -> issued += "start"; settles += settled },
            issueStop = { settled -> issued += "stop"; settles += settled },
            schedule = { _, task -> timers += task }
        )
        r.want(true)
        settleLast()
        r.want(null)
        timers.removeAt(0)()
        assertEquals(listOf("start"), issued)
        r.want(true)
        settleLast()
        r.onCameraState(busy = false, recording = true) // late acknowledgement
        timers.removeAt(0)()
        assertEquals(listOf("start", "start"), issued) // no third start
    }

    @Test
    fun endWhileStartPendingDoesNotRearm() {
        reconciler.want(true)
        reconciler.want(null) // session ended mid-pending-start
        camera(busy = false, recording = true) // the start did take effect
        settleLast()
        assertTrue(issued.size == 1) // no stop issued once the desire was released
        assertFalse(reconciler.inFlight)
    }

    @Test
    fun transientIdleDoesNotRestartHealthyRecording() {
        val timers = ArrayList<() -> Unit>()
        val r = scheduled(timers)
        r.want(true)
        settleLast() // early read-back still says idle
        r.onCameraState(false, true) // late recording acknowledgement
        r.onCameraState(false, false) // one bad idle report during capture
        r.onCameraState(false, true)
        timers.toList().forEach { it() }
        assertEquals(listOf("start"), issued)
        assertTrue(r.satisfied)
    }

    @Test
    fun sustainedIdleRestartsAfterConfirmationDelay() {
        val timers = ArrayList<() -> Unit>()
        val r = scheduled(timers)
        r.want(true)
        r.onCameraState(false, true)
        settleLast()
        r.onCameraState(false, false)
        assertEquals(listOf("start"), issued)
        timers.removeAt(0)()
        assertEquals(listOf("start", "start"), issued)
    }

    @Test
    fun endSessionCancelsDelayedRestart() {
        val timers = ArrayList<() -> Unit>()
        val r = scheduled(timers)
        r.want(true)
        r.onCameraState(false, true)
        settleLast()
        r.onCameraState(false, false)
        r.want(false)
        timers.toList().forEach { it() }
        assertEquals(listOf("start"), issued)
    }

    @Test
    fun failedStopRetriesUpToLimitWithoutRestarting() {
        val timers = ArrayList<() -> Unit>()
        val r = scheduled(timers)
        r.onCameraState(false, true)
        r.want(false)
        repeat(3) {
            settleLast()
            assertEquals(1, timers.size)
            timers.removeAt(0)()
        }
        settleLast()
        assertEquals(List(4) { "stop" }, issued)
        assertTrue(timers.isEmpty())
        assertTrue(r.failed)
    }

    @Test
    fun lateStopAcknowledgementCancelsRetry() {
        val timers = ArrayList<() -> Unit>()
        val r = scheduled(timers)
        r.onCameraState(false, true)
        r.want(false)
        settleLast()
        r.onCameraState(false, false)
        timers.removeAt(0)()
        assertEquals(listOf("stop"), issued)
        assertTrue(r.satisfied)
    }

    private fun scheduled(timers: MutableList<() -> Unit>) = CameraReconciler(
        issueStart = { settled -> issued += "start"; settles += settled },
        issueStop = { settled -> issued += "stop"; settles += settled },
        schedule = { _, task -> timers += task }
    )

    @Test
    fun stopDuringUnconfirmedStartStillIssuesStopAfterStartSettles() {
        reconciler.want(true)
        reconciler.onCameraState(true, false, available = false)
        reconciler.want(false)
        reconciler.onCameraState(false, false, available = false)
        settleLast()
        assertEquals(listOf("start", "stop"), issued)
        reconciler.onCameraState(false, false, available = true)
        settleLast()
        assertTrue(reconciler.satisfied)
    }

    @Test
    fun lostLinkCannotSatisfyStopWithCachedIdle() {
        reconciler.onCameraState(false, false, available = false)
        reconciler.want(false)
        assertEquals(listOf("stop"), issued)
        settleLast()
        assertTrue(reconciler.failed)
        assertFalse(reconciler.satisfied)
        reconciler.onCameraState(false, false, available = true)
        assertTrue(reconciler.satisfied)
    }

    @Test
    fun satisfiedOnlyWhenCameraMatches() {
        reconciler.want(true)
        assertFalse(reconciler.satisfied)
        camera(busy = false, recording = true)
        settleLast()
        assertTrue(reconciler.satisfied)
    }
}
