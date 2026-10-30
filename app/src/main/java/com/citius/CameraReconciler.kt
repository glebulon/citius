package com.citius

/**
 * Single-flight desired-state reconciler for camera recording, free of Android
 * types so it stays JVM-testable.
 *
 * The app declares what it *wants* ([want]) and reports what the camera is
 * doing ([onCameraState]). The reconciler issues at most one capture command
 * at a time through [issueStart]/[issueStop]; a desired-state change arriving
 * while a command is in flight or the camera is busy is queued and applied as
 * soon as the camera settles — a stop requested during a pending start is
 * never lost and never overlaps the start, and a failed attempt is not
 * retried unless the desired state changes again.
 *
 * All methods must be called from one thread (the app's main thread).
 */
class CameraReconciler(
    private val issueStart: (settled: () -> Unit) -> Unit,
    private val issueStop: (settled: () -> Unit) -> Unit
) {
    /** Desired recording state; null means "no request" (leave the camera alone). */
    var desired: Boolean? = null
        private set

    /** A start/stop command we issued has not finished yet. */
    var inFlight = false
        private set

    /** Desired state differs but the camera is busy or busy finishing a command. */
    var waitingForCamera = false
        private set

    /** Last command failed to reach the desired state; cleared when desired changes. */
    var failed = false
        private set

    private var cameraBusy = false
    private var cameraRecording = false
    private var attemptedDesired: Boolean? = null

    /** Request a recording state. [recording]=true starts, false stops, null releases the request. */
    fun want(recording: Boolean?) {
        if (desired != recording) failed = false
        desired = recording
        pump()
    }

    /** Report the latest observed camera state (busy flag from the SDK wrapper, recording flag). */
    fun onCameraState(busy: Boolean, recording: Boolean) {
        cameraBusy = busy
        cameraRecording = recording
        pump()
    }

    /** Explicit user retry after [failed]; not called automatically. */
    fun retry() {
        failed = false
        attemptedDesired = null
        pump()
    }

    /** True once the camera reports the desired state (or no request is pending). */
    val satisfied get() = desired == null || desired == cameraRecording && !inFlight

    private fun pump() {
        val want = desired
        if (want == null || inFlight) {
            waitingForCamera = want != null && want != cameraRecording
            return
        }
        if (want == cameraRecording) {
            waitingForCamera = false
            attemptedDesired = null
            return
        }
        if (cameraBusy) {
            waitingForCamera = true // queue: applied when the camera reports idle again
            return
        }
        if (failed && attemptedDesired == want) {
            waitingForCamera = false // do not retry a failed attempt automatically
            return
        }
        attemptedDesired = want
        inFlight = true
        waitingForCamera = false
        val settle: () -> Unit = {
            inFlight = false
            failed = want != cameraRecording
            pump()
        }
        try {
            if (want) issueStart(settle) else issueStop(settle)
        } catch (error: RuntimeException) {
            inFlight = false
            failed = true
            waitingForCamera = false
        }
    }
}
