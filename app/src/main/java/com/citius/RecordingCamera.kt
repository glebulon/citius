package com.citius

data class CameraState(
    val connected: Boolean = false,
    val scanning: Boolean = false,
    val busy: Boolean = false,
    val recording: Boolean = false,
    val name: String = "",
    val status: String = "Not connected",
    val clockStatus: String = "Phone clock not synchronized",
    /** True when commands travel over the camera's WiFi AP instead of BLE. */
    val wifi: Boolean = false,
    /** The SDK dropped the command channel (or the camera network vanished); commands go nowhere until it is reopened. */
    val linkLost: Boolean = false,
    /** A sent Start or lost link has not yet been resolved by capture state or Stop. */
    val captureUncertain: Boolean = false,
    val captureError: String? = null
) {
    val controlAvailable get() = connected && !linkLost && !captureUncertain
}

fun interface CameraTimingSink {
    fun record(action: String, before: PhoneStamp, after: PhoneStamp, failure: Throwable?, detail: String)
}

interface RecordingCamera {
    val state: CameraState
    var timing: CameraTimingSink?
    fun startRecording(onStarted: () -> Unit = {}, afterAttempt: () -> Unit = {})
    fun stopRecording(after: () -> Unit = {})
    fun checkClock() {}
    fun synchronizeClock() {}
    fun disconnect()
}
