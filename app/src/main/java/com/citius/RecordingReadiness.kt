package com.citius

/** Shared by manual start, automatic staging, and diagnostic start. */
internal fun recordingReadinessError(
    stopUnconfirmed: Boolean,
    connected: Boolean,
    available: Boolean,
    busy: Boolean,
    recording: Boolean,
    scanning: Boolean
): String? = when {
    stopUnconfirmed || !available && connected -> "Recover and stop the camera before starting another run."
    busy || scanning -> "Wait for the camera command to finish before staging."
    recording -> "Stop the existing camera recording before starting another run."
    else -> null // A deliberately disconnected camera permits a telemetry-only run.
}

/** A cached idle value cannot prove that an active capture was saved. */
internal fun stopConfirmed(
    wasRecording: Boolean,
    stopSent: Boolean,
    savedFileReceived: Boolean,
    recording: Boolean,
    linkAlive: Boolean
): Boolean = linkAlive && !recording &&
    (savedFileReceived || !wasRecording && stopSent)

/** SDK idle memory alone cannot establish that a previously active clip saved. */
internal fun captureUncertainAfterPoll(wasRecording: Boolean, working: Boolean, uncertain: Boolean): Boolean =
    !working && (wasRecording || uncertain)
