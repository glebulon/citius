package com.citius

/** External camera failure must never hold telemetry files open forever. */
class RecordingFinalization(private val timeoutNanos: Long = 30_000_000_000L) {
    enum class Decision { WAIT, COMPLETE, CAMERA_UNCONFIRMED, PHONE_UNCONFIRMED }
    private var startedNanos: Long? = null

    fun begin(nowNanos: Long) { startedNanos = nowNanos }
    fun clear() { startedNanos = null }

    fun decide(nowNanos: Long, cameraAvailable: Boolean, cameraRecording: Boolean,
               cameraBusy: Boolean, commandInFlight: Boolean, phoneBusy: Boolean): Decision {
        val started = startedNanos ?: return Decision.WAIT
        // An unfinished local video remains .mp4.part and cannot be shared.
        // A stuck camera worker must not keep telemetry files open forever.
        if (phoneBusy) return if (nowNanos - started >= timeoutNanos)
            Decision.PHONE_UNCONFIRMED else Decision.WAIT
        if (cameraAvailable && !cameraRecording && !cameraBusy && !commandInFlight)
            return Decision.COMPLETE
        return if (nowNanos - started >= timeoutNanos) Decision.CAMERA_UNCONFIRMED else Decision.WAIT
    }
}
