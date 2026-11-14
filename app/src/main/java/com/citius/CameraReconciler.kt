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
 * never lost and never overlaps the start. With a scheduler, failed commands
 * get bounded retries and an unexpected idle report gets a confirmation delay.
 *
 * All methods must be called from one thread (the app's main thread).
 */
class CameraReconciler(
    private val issueStart: (settled: () -> Unit) -> Unit,
    private val issueStop: (settled: () -> Unit) -> Unit,
    /** Runs a task after a delay on the app's thread; null disables retries and idle confirmation. */
    private val schedule: ((delayMs: Long, task: () -> Unit) -> Unit)? = null,
    private val maxStartRetries: Int = 3,
    private val retryDelayMs: Long = 3_000,
    private val maxStopRetries: Int = 3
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
    private var cameraAvailable = true
    private var attemptedDesired: Boolean? = null
    private var startRetries = 0
    private var stopRetries = 0
    private var generation = 0
    private var observedRecording = false
    private var idleConfirmationPending = false
    private var idleGeneration = 0

    /** Request a recording state. [recording]=true starts, false stops, null releases the request. */
    fun want(recording: Boolean?) {
        if (desired != recording) {
            failed = false
            startRetries = 0
            stopRetries = 0
            generation++
            idleConfirmationPending = false
            observedRecording = false
            idleGeneration++
        }
        desired = recording
        pump()
    }

    /** Report the latest observed camera state (busy flag from the SDK wrapper, recording flag). */
    fun onCameraState(busy: Boolean, recording: Boolean, available: Boolean = true) {
        cameraBusy = busy
        cameraRecording = recording
        cameraAvailable = available
        if (recording) {
            observedRecording = true
            idleConfirmationPending = false
            idleGeneration++
        }
        pump()
    }

    /** Explicit user retry after [failed]; not called automatically. */
    fun retry(): Boolean {
        if (!failed || inFlight || desired == null) return false
        failed = false
        attemptedDesired = null
        startRetries = 0
        stopRetries = 0
        generation++
        idleConfirmationPending = false
        idleGeneration++
        pump()
        return true
    }

    private fun scheduleStartRetry() {
        val timer = schedule ?: return
        if (startRetries >= maxStartRetries) return
        startRetries++
        val gen = generation
        timer(retryDelayMs) {
            if (gen == generation && desired == true && failed && !inFlight) {
                failed = false
                attemptedDesired = null
                pump()
            }
        }
    }

    private fun scheduleStopRetry() {
        val timer = schedule ?: return
        if (stopRetries >= maxStopRetries) return
        stopRetries++
        val gen = generation
        timer(retryDelayMs) {
            if (gen == generation && desired == false && failed && !inFlight) {
                failed = false
                attemptedDesired = null
                pump()
            }
        }
    }

    /** True once the camera reports the desired state (or no request is pending). */
    val satisfied get() = desired == null || cameraAvailable && desired == cameraRecording && !inFlight && !cameraBusy

    private fun pump() {
        val want = desired
        if (want == null || inFlight) {
            waitingForCamera = want != null && want != cameraRecording
            return
        }
        if (want == cameraRecording && cameraAvailable && !cameraBusy) {
            waitingForCamera = false
            attemptedDesired = null
            failed = false
            if (want) observedRecording = true
            return
        }
        if (want && !cameraAvailable) {
            // An uncertain idle report or missing link cannot authorize another
            // Start. Stop/reconnection must establish trustworthy state first.
            waitingForCamera = true
            return
        }
        // One idle reply during a healthy recording must not immediately send
        // another start. Give subsequent polls a chance to confirm recording.
        if (want && observedRecording && schedule != null && !failed) {
            if (!idleConfirmationPending) {
                idleConfirmationPending = true
                val gen = generation
                val idleGen = ++idleGeneration
                schedule.invoke(retryDelayMs) {
                    if (gen == generation && idleGen == idleGeneration && idleConfirmationPending && !cameraRecording) {
                        idleConfirmationPending = false
                        observedRecording = false
                        pump()
                    }
                }
            }
            waitingForCamera = true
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
        var settled = false
        val settle: () -> Unit = {
            // An old SDK completion must never release a newer command's flight.
            if (!settled) {
                settled = true
                inFlight = false
                failed = !cameraAvailable || want != cameraRecording
                if (failed && want && desired == true) scheduleStartRetry()
                if (failed && !want && desired == false) scheduleStopRetry()
                pump()
            }
        }
        try {
            if (want) issueStart(settle) else issueStop(settle)
        } catch (error: RuntimeException) {
            if (!settled) {
                settled = true
                inFlight = false
                failed = true
                waitingForCamera = false
                if (want) scheduleStartRetry()
                else scheduleStopRetry()
            }
        }
    }
}
