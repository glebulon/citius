package com.citius

import android.app.Application
import android.os.Handler
import android.os.Looper
import com.arashivision.inskmp.insble.data.BleDeviceCore
import com.arashivision.sdk.camera.InstaCameraSDK
import com.arashivision.sdk.camera.api.CameraDevice
import com.arashivision.sdk.camera.core.callback.BleScanCallback
import com.arashivision.sdk.camera.core.model.ConnectType
import com.arashivision.sdk.camera.core.model.FunctionMode
import com.arashivision.sdk.camera.core.model.option.LocalTime
import java.util.TimeZone
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout

data class CameraState(
    val connected: Boolean = false,
    val scanning: Boolean = false,
    val busy: Boolean = false,
    val recording: Boolean = false,
    val name: String = "",
    val status: String = "Not connected",
    val clockStatus: String = "Phone clock not synchronized"
)

/**
 * Insta360 camera control over BLE only (no camera Wi-Fi) through Insta360 Android SDK 2.1.5.
 * Tested with an Ace Pro. All state changes happen on the main thread.
 */
class InstaCamera(private val app: Application, private val onChanged: (CameraState) -> Unit) {
    /** Receives phone timestamps bracketing each recording SDK call. */
    fun interface TimingSink {
        fun record(action: String, before: PhoneStamp, after: PhoneStamp, failure: Throwable?, detail: String)
    }

    var timing: TimingSink? = null
    /**
     * Receives each media-clock probe: phone stamps bracketing a
     * `fetchMediaTime` call, the raw camera value, and the phase that
     * scheduled it ("start" | "recording" | "stop").
     */
    var clock: ((before: PhoneStamp, after: PhoneStamp, mediaTime: Long, phase: String) -> Unit)? = null
    var state = CameraState()
        private set

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val main = Handler(Looper.getMainLooper())
    private val found = linkedMapOf<String, BleDeviceCore>()
    private var camera: CameraDevice? = null
    private var sdkReady = false
    private var closed = false
    private var lastClockProbeMs = 0L
    private var mediaTimeErrorReported = false

    init {
        scope.launch {
            while (isActive) {
                delay(1500)
                val device = camera
                if (!state.connected || state.busy || device == null) continue
                val working = runCatching { withTimeout(5000) { device.capture.isWorking() } }.getOrNull()
                if (working == null) {
                    if (runCatching { !device.isConnected() }.getOrDefault(false)) {
                        release()
                        update { CameraState(status = "Connection lost") }
                    }
                } else if (working != state.recording) {
                    update { copy(recording = working, status = if (working) "Recording" else "Idle") }
                }
                // While recording, probe the camera media clock every ~10 s so
                // the overlay can map video frames onto the phone clock.
                if (working == true && System.currentTimeMillis() - lastClockProbeMs >= 10_000) {
                    lastClockProbeMs = System.currentTimeMillis()
                    probeMediaTime(device, "recording")
                }
            }
        }
    }

    /** One clock probe: phone stamps bracketing fetchMediaTime. Never throws. */
    private suspend fun probeMediaTime(device: CameraDevice, phase: String) {
        try {
            val before = PhoneStamp.now()
            val mediaTime = withTimeout(1500) { device.system.fetchMediaTime().getOrThrow() }
            val after = PhoneStamp.now()
            // Some BLE firmware returns zero instead of a usable media clock.
            // It is not a clock reference and must not produce empty clock rows.
            if (mediaTime <= 0L) {
                update { copy(clockStatus = "Phone time sent; camera media clock unavailable") }
                if (!mediaTimeErrorReported) {
                    mediaTimeErrorReported = true
                    timing?.record("media_time", before, after,
                        IllegalStateException("Camera returned zero; no camera/phone clock mapping established"), "phase=$phase")
                }
                return
            }
            clock?.invoke(before, after, mediaTime, phase)
        } catch (error: Exception) {
            if (!mediaTimeErrorReported) {
                mediaTimeErrorReported = true
                val stamp = PhoneStamp.now()
                timing?.record("media_time", stamp, stamp, error, "phase=$phase")
            }
            if (error is CancellationException && !kotlin.coroutines.coroutineContext.isActive) throw error
        }
    }

    private suspend fun probeMediaTimeBurst(device: CameraDevice, phase: String) {
        repeat(5) { probeMediaTime(device, phase) }
    }

    fun scan(onFinished: (List<BleDeviceCore>) -> Unit) {
        check(!state.connected && !state.busy && !state.scanning) { "Camera is busy" }
        val device = sdkCamera()
        found.clear()
        update { copy(scanning = true, status = "Scanning for Insta360 cameras (10 s)...") }
        device.scan(10_000L, object : BleScanCallback {
            override fun onStarted() = Unit

            override fun onScanning(bleDevice: BleDeviceCore) {
                main.post { found[bleDevice.address] = bleDevice }
            }

            override fun onFinished(bleDeviceList: List<BleDeviceCore>) {
                main.post {
                    if (closed) return@post
                    bleDeviceList.forEach { found[it.address] = it }
                    update { copy(scanning = false, status = "Found ${found.size} camera(s)") }
                    onFinished(found.values.toList())
                }
            }

            override fun onError(throwable: Throwable) {
                update { copy(scanning = false, status = "Scan failed: ${describe(throwable)}") }
            }
        })
    }

    fun connect(address: String) {
        check(!state.connected && !state.busy) { "Camera already connected" }
        val target = found[address] ?: error("Select a camera from the scan")
        val device = sdkCamera()
        if (state.scanning) {
            device.stopScan()
            update { copy(scanning = false) }
        }
        task("Connecting to ${target.name ?: address} (BLE)") {
            device.connect(target, true).getOrThrow()
            check(device.isConnected()) { "Camera did not confirm the connection" }
            val name = device.system.getCameraType().getOrNull()?.toString() ?: target.name ?: "Insta360"
            val capture = device.capture
            val working = capture.isWorking()
            var warmed = working
            if (!working) {
                // Right after BLE connect the camera can still be initializing and
                // report an unknown lens/module, which makes the SDK throw
                // InvalidLensException. Wait, then retry once before leaving mode
                // setup to startRecording.
                val prepare = suspend {
                    if (capture.functionMode.getValue().getOrNull() != FunctionMode.VIDEO_NORMAL) {
                        capture.functionMode.setValue(FunctionMode.VIDEO_NORMAL).getOrThrow()
                    }
                    capture.syncAllParams()
                }
                delay(1_500)
                warmed = runCatching { prepare() }.isSuccess
                if (!warmed) {
                    delay(2_000)
                    warmed = runCatching { prepare() }.isSuccess
                }
            }
            update {
                copy(connected = true, name = name, recording = working,
                    status = if (working) "Recording"
                        else if (warmed) "Connected"
                        else "Connected (first record may be slower)")
            }
            if (!working) syncPhoneClock(device, "connect")
            else update { copy(clockStatus = "Clock unchanged while camera is recording") }
        }
    }

    /**
     * [onStarted] runs on the main thread right after `startCapture` finishes.
     * [afterAttempt] runs once the whole start attempt (including the read-back)
     * finishes and the camera is no longer busy — used for desired-state
     * reconciliation so a queued stop is never issued concurrently.
     */
    fun startRecording(onStarted: () -> Unit = {}, afterAttempt: () -> Unit = {}) {
        val device = connectedCamera()
        if (state.recording) {
            onStarted()
            afterAttempt()
            return
        }
        task("Starting video recording", afterAttempt) {
            // The SDK's BLE-only connect flag does not synchronize the clock.
            // Refresh while idle, with the run's timing sink installed, before
            // sending the start command. Never rewrite time during a recording.
            check(syncPhoneClock(device, "before_recording")) {
                "Camera phone-time synchronization failed; video start was not sent"
            }
            val capture = device.capture
            if (capture.functionMode.getValue().getOrNull() != FunctionMode.VIDEO_NORMAL) {
                capture.functionMode.setValue(FunctionMode.VIDEO_NORMAL).getOrThrow()
                capture.syncAllParams()
            }
            try {
                timed("startCapture") { capture.startCapture() }
            } finally {
                main.post(onStarted)
            }
            val working = timed("start_isWorking") { capture.isWorking() }
            if (working) {
                lastClockProbeMs = System.currentTimeMillis()
                probeMediaTimeBurst(device, "start")
            }
            update {
                copy(recording = working,
                    status = if (working) "Recording" else "Start sent; camera not reporting recording yet")
            }
        }
    }

    /** [after] runs once the stop attempt finishes, whether or not it succeeded. */
    fun stopRecording(after: () -> Unit = {}) {
        val device = connectedCamera()
        task("Stopping video recording", after) {
            timed("stopCapture") { device.capture.stopCapture() }
            val working = timed("stop_isWorking") { device.capture.isWorking() }
            update {
                copy(recording = working, status = if (working) "Stop sent; camera still recording" else "Idle")
            }
        }
    }

    fun disconnect() {
        check(!state.recording) { "Stop the log (camera recording) before disconnecting the camera" }
        check(!state.busy) { "Wait for the current camera command" }
        release()
        update { CameraState(status = "Disconnected") }
    }

    fun close() {
        closed = true
        scope.cancel()
        release()
    }

    private fun sdkCamera(): CameraDevice {
        if (!sdkReady) {
            InstaCameraSDK.init(app) { cacheDir = app.cacheDir.absolutePath }
            sdkReady = true
        }
        return camera ?: CameraDevice.get(ConnectType.BLE).also { camera = it }
    }

    private fun connectedCamera(): CameraDevice =
        camera?.takeIf { state.connected } ?: error("Connect the camera first")

    private fun release() {
        runCatching { camera?.stopScan() }
        runCatching { camera?.release() }
        camera = null
        mediaTimeErrorReported = false
    }

    private fun update(change: CameraState.() -> CameraState) {
        val apply = {
            if (!closed) {
                state = state.change()
                onChanged(state)
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) apply() else main.post(apply)
    }

    private fun task(message: String, after: () -> Unit = {}, block: suspend () -> Unit) {
        check(!state.busy) { "A camera command is already in progress" }
        update { copy(busy = true, status = message) }
        scope.launch {
            try {
                withTimeout(20_000) { block() }
            } catch (error: Exception) {
                update { copy(status = "Error: ${describe(error)}") }
            } finally {
                update { copy(busy = false) }
                after()
            }
        }
    }

    private suspend fun <T> timed(action: String, call: suspend () -> T): T {
        val before = PhoneStamp.now()
        try {
            return call().also { timing?.record(action, before, PhoneStamp.now(), null, "") }
        } catch (error: Exception) {
            timing?.record(action, before, PhoneStamp.now(), error, "")
            throw error
        }
    }

    private suspend fun syncPhoneClock(device: CameraDevice, phase: String): Boolean {
        val before = PhoneStamp.now()
        val request = CameraClockRequest.fromPhone(before.epochMs, TimeZone.getDefault().getOffset(before.epochMs))
        try {
            withTimeout(5000) {
                device.system.setLocalTime(LocalTime(request.utcSeconds, request.timeZoneSeconds)).getOrThrow()
            }
            timing?.record("setLocalTime", before, PhoneStamp.now(), null, request.logDetail(phase))
            mediaTimeErrorReported = false
            update { copy(clockStatus = "Phone time sent (1 s API); frame sync unverified") }
            return true
        } catch (error: Exception) {
            timing?.record("setLocalTime", before, PhoneStamp.now(), error, request.logDetail(phase))
            update { copy(clockStatus = "Phone clock sync failed: ${describe(error)}") }
            if (error is CancellationException && !kotlin.coroutines.coroutineContext.isActive) throw error
            return false
        }
    }

    private fun describe(error: Throwable) = error.message ?: error.javaClass.simpleName
}
