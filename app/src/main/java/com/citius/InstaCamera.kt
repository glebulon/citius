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
import com.arashivision.sdk.camera.api.preview.CameraStreamListener
import com.arashivision.sdk.camera.api.preview.PreviewStreamFrame
import com.arashivision.sdk.camera.api.preview.PreviewStreamParamsUpdate
import com.arashivision.sdk.camera.core.model.option.LocalTime
import com.arashivision.sdk.camera.api.param.gps.GpsInfo
import com.arashivision.sdk.camera.api.param.listener.CaptureStatusListener
import com.arashivision.sdk.camera.api.param.listener.DisconnectListener
import com.arashivision.sdk.camera.core.model.capture.CameraCaptureStatus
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
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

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
    val linkLost: Boolean = false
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
    var diagnosticSink: ((CameraClockDiagnostic, String) -> Unit)? = null
    /**
     * Receives human-readable camera event lines (state transitions, command
     * outcomes, raw option reads) for the session event log — everything the
     * status/diagnostics UI shows, persisted so it can be exported.
     */
    var events: ((String) -> Unit)? = null
    /**
     * Supplies the freshest GPS fix for embedding into the MP4's GPS track
     * record (camera aligns the track to frames by `timestampMs`). Called on
     * start/stop capture and ~1.5 s while recording, mirroring the SDK demo.
     */
    var gpsProvider: (() -> GpsInfo?)? = null
    private var lastGpsPushMs = 0L
    private var lastEventSignature: String? = null

    private fun event(line: String) {
        android.util.Log.d("CitiusCam", line)
        events?.invoke(line)
    }
    var diagnostic: CameraClockDiagnostic? = null
        private set
    /** Recent clock checks, oldest first, for the diagnostics dialog. */
    val diagnostics = ArrayDeque<CameraClockDiagnostic>()
    /** Raw values from the SDK's clock-related options, newest last. */
    val optionReads = ArrayDeque<String>()

    private fun noteOptionRead(line: String) {
        optionReads.addLast(line)
        while (optionReads.size > 20) optionReads.removeFirst()
        event("option $line")
    }

    private fun noteDiagnostic(value: CameraClockDiagnostic, phase: String) {
        diagnostics.addLast(value)
        while (diagnostics.size > 30) diagnostics.removeFirst()
        diagnosticSink?.invoke(value, phase)
    }
    private var diagnosticAnchor: CameraClockDiagnostic? = null
    private var streamListener: CameraStreamListener? = null
    /** Frames delivered by the preview stream since it was last started. */
    var streamFramesSeen = 0
        private set
    var state = CameraState()
        private set

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val main = Handler(Looper.getMainLooper())
    private val captureCommands = Mutex()
    private val found = linkedMapOf<String, BleDeviceCore>()
    private var camera: CameraDevice? = null
    private var bleCamera: CameraDevice? = null
    private var captureStatusDevice: CameraDevice? = null
    private var captureStatusListener: CaptureStatusListener? = null
    private var disconnectListener: DisconnectListener? = null
    private var wifiNetworkHandle: Long? = null
    private var bleTarget: BleDeviceCore? = null
    private var lastRelinkMs = 0L
    private var lastRelinkError: String? = null
    private var badHealthPolls = 0
    private var sdkReady = false
    private var closed = false
    private var lastClockProbeMs = 0L
    private var mediaTimeErrorReported = false
    /**
     * False once a probe returned the unsupported (zero) media clock; stops
     * periodic `fetchMediaTime` traffic during recording — BLE firmware that
     * always answers 0 gets no clock feed anyway, and every read is a command
     * sent to a camera that is mid-capture. Re-enabled by [syncPhoneClock].
     */
    private var mediaClockSupported = true

    init {
        scope.launch {
            while (isActive) {
                delay(1500)
                captureCommands.withLock {
                    val device = camera
                    if (!state.connected || state.busy || device == null) return@withLock
                    // isWorking() below answers from SDK memory, so a dead command
                    // channel is invisible to it; ask the connection itself.
                    if (!state.linkLost) {
                        if (linkAlive(device)) badHealthPolls = 0
                        else if (++badHealthPolls >= 2) onLinkLost("connection reports disconnected")
                    }
                    if (state.linkLost) {
                        if (System.currentTimeMillis() - lastRelinkMs >= 4_000) reopenLink("automatic")
                        return@withLock
                    }
                    val working = runCatching {
                        timed("poll_isWorking") { withTimeout(5000) { device.capture.isWorking() } }
                    }.getOrNull()
                    if (working == null) {
                        if (runCatching { !device.isConnected() }.getOrDefault(false)) {
                            release()
                            update { CameraState(status = "Connection lost") }
                        }
                    } else if (working != state.recording) {
                        update { copy(recording = working, status = if (working) "Recording" else "Idle") }
                        // Over WiFi the camera's start acknowledgement lands after
                        // the 750 ms read-back in startRecording, so recording is
                        // detected here instead; the preview clock feed must start
                        // on this late transition too.
                        if (working == true) startPreviewForSync(device) else stopPreviewForSync()
                    }
                    // Feed the GPS track channel while recording (~1.5 s cadence).
                    if (working == true && gpsProvider != null &&
                        System.currentTimeMillis() - lastGpsPushMs >= 1400) {
                        lastGpsPushMs = System.currentTimeMillis()
                        gpsProvider?.invoke()?.let { info ->
                            runCatching { timed("setGpsInfo") { device.capture.setGpsInfo(info) } }
                        }
                    }
                    // While recording, probe the camera media clock every ~10 s so
                    // the overlay can map video frames onto the phone clock.
                    if (working == true && mediaClockSupported &&
                        System.currentTimeMillis() - lastClockProbeMs >= 10_000) {
                        lastClockProbeMs = System.currentTimeMillis()
                        probeMediaTime(device, "recording")
                    }
                }
            }
        }
    }

    /** One clock probe: phone stamps bracketing fetchMediaTime. Never throws. */
    private suspend fun probeMediaTime(device: CameraDevice, phase: String) {
        val before = PhoneStamp.now()
        try {
            val mediaTime = withTimeout(1500) { device.system.fetchMediaTime().getOrThrow() }
            val after = PhoneStamp.now()
            // Some BLE firmware returns zero instead of a usable media clock.
            // It is not a clock reference and must not produce empty clock rows.
            if (mediaTime <= 0L) {
                diagnostic = null
                diagnosticAnchor = null
                if (mediaClockSupported) {
                    mediaClockSupported = false
                    event("media clock unsupported (returned $mediaTime); periodic probes disabled")
                }
                noteDiagnostic(CameraClockDiagnostic.measure(before, after, mediaTime, null), phase)
                update { copy(clockStatus = "Phone time sent; camera media clock unavailable") }
                if (!mediaTimeErrorReported) {
                    mediaTimeErrorReported = true
                    timing?.record("media_time", before, after,
                        IllegalStateException("Camera returned zero; no camera/phone clock mapping established"), "phase=$phase")
                }
                return
            }
            android.util.Log.d("CitiusCam",
                "probe phase=$phase mediaTime=$mediaTime rttMs=${(after.elapsedNs - before.elapsedNs) / 1e6}")
            clock?.invoke(before, after, mediaTime, phase)
            val measured = CameraClockDiagnostic.measure(before, after, mediaTime, diagnosticAnchor)
            diagnostic = measured
            if (diagnosticAnchor == null || measured.midpointNs - diagnosticAnchor!!.midpointNs >= 100_000_000L)
                diagnosticAnchor = measured
            noteDiagnostic(measured, phase)
            update { copy(clockStatus = if (measured.status == "measured")
                "Media clock measured; wall time unverified" else "Media clock unverified; check diagnostics") }
        } catch (error: Exception) {
            diagnostic = null
            diagnosticAnchor = null
            noteDiagnostic(CameraClockDiagnostic.measure(before, PhoneStamp.now(), 0, null), phase)
            update { copy(clockStatus = "Camera clock unavailable: ${describe(error)}") }
            if (!mediaTimeErrorReported) {
                mediaTimeErrorReported = true
                val stamp = PhoneStamp.now()
                timing?.record("media_time", stamp, stamp, error, "phase=$phase")
            }
            if (error is CancellationException && !kotlin.coroutines.coroutineContext.isActive) throw error
        }
    }

    private suspend fun probeMediaTimeBurst(device: CameraDevice, phase: String) {
        repeat(5) {
            if (!mediaClockSupported) return
            probeMediaTime(device, phase)
        }
    }

    /** Read-only: checking the clocks never changes the camera time. */
    fun checkClock() {
        val device = connectedCamera()
        task("Checking camera clock") {
            repeat(3) { index ->
                probeMediaTime(device, "diagnostic")
                if (index < 2) delay(200)
            }
            if (state.recording) {
                // Raw option fetches during a capture correlated with the camera
                // ending the current file; keep them an idle-only diagnostic.
                noteOptionRead("raw option reads skipped while recording")
                return@task
            }
            // Raw reads of every clock-related option the SDK exposes. MEDIA_TIME
            // answers 0 while idle because the media pipeline is not running;
            // the MEDIA_OFFSET family is the camera's own media-clock↔RTC map.
            val reads = listOf<Pair<String, suspend () -> String>>(
                "mediaTime(cached)" to { device.system.getMediaTime().toString() },
                "mediaOffset" to { device.system.fetchMediaOffset().getOrThrow() },
                "mediaOffsetV2" to { device.system.fetchMediaOffsetV2().getOrThrow() },
                "mediaOffsetV3" to { device.system.fetchMediaOffsetV3().getOrThrow() },
                "mediaOffsetV6" to { device.system.fetchMediaOffsetV6().getOrThrow() },
                "activateTime" to { device.system.fetchActivateTime().getOrThrow().toString() },
            )
            for ((name, read) in reads) {
                val value = runCatching { withTimeout(2000) { read() } }
                    .getOrElse { "ERR ${describe(it)}" }
                noteOptionRead("$name=$value")
            }
        }
    }

    fun synchronizeClock() {
        val device = connectedCamera()
        check(!state.recording) { "Stop recording before setting camera time" }
        task("Sending phone time to camera") {
            check(!device.capture.isWorking()) { "Camera is recording; time was not changed" }
            syncPhoneClock(device, "diagnostic")
        }
    }

    /**
     * Over the existing BLE link: ask the camera to enable its WiFi AP, read
     * back SSID + password, then hand them to [onCredentials] on the main
     * thread so the caller can join the phone to that network.
     */
    fun enableCameraWifi(onCredentials: (ssid: String, pwd: String) -> Unit) {
        val device = connectedCamera()
        task("Opening camera WiFi") {
            runCatching { withTimeout(5_000) { device.system.openCameraWiFi(0).getOrThrow() } }
            val data = withTimeout(5_000) { device.system.fetchWifiData().getOrThrow() }
            main.post { onCredentials(data.ssid, data.pwd) }
        }
    }

    /**
     * After the phone has joined the camera AP, move the command channel to a
     * WiFi-connected device. [networkId] is Android's handle for the joined
     * network. The BLE device is then disconnected per the SDK guidance.
     */
    fun connectOverWiFi(networkHandle: Long) {
        val ble = connectedCamera()
        if (state.wifi) {
            wifiNetworkHandle = networkHandle
            task("Reconnecting camera over WiFi") { reopenLink("camera WiFi rejoined", throwOnFailure = true) }
            return
        }
        task("Connecting command transport over WiFi") {
            wifiNetworkHandle = networkHandle
            val wifiDevice = CameraDevice.get(ConnectType.WIFI)
            wifiDevice.connect(networkHandle, false).getOrThrow()
            check(wifiDevice.isConnected()) { "Camera did not confirm the WiFi connection" }
            val working = runCatching { wifiDevice.capture.isWorking() }.getOrDefault(false)
            bleCamera = ble
            camera = wifiDevice
            attachCaptureDiagnostics(wifiDevice)
            update { copy(wifi = true, recording = working, status = "Connected (WiFi)") }
            runCatching { withTimeout(5_000) { ble.disconnect().getOrThrow() } }
        }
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
        bleTarget = target
        val device = sdkCamera()
        if (state.scanning) {
            device.stopScan()
            update { copy(scanning = false) }
        }
        task("Connecting to ${target.name ?: address} (BLE)") {
            device.connect(target, true).getOrThrow()
            check(device.isConnected()) { "Camera did not confirm the connection" }
            attachCaptureDiagnostics(device)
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
        connectedCamera()
        if (state.recording) {
            onStarted()
            afterAttempt()
            return
        }
        task("Starting video recording", afterAttempt) {
            val device = liveDevice()
            // The SDK's BLE-only connect flag does not synchronize the clock.
            // Refresh while idle, with the run's timing sink installed, before
            // sending the start command. Never rewrite time during a recording.
            // A failed sync only costs frame alignment; it must not cost the video.
            if (!syncPhoneClock(device, "before_recording")) {
                event("Camera time sync failed; starting video anyway (clock sync unverified)")
            }
            val capture = device.capture
            if (capture.functionMode.getValue().getOrNull() != FunctionMode.VIDEO_NORMAL) {
                capture.functionMode.setValue(FunctionMode.VIDEO_NORMAL).getOrThrow()
                capture.syncAllParams()
            }
            try {
                val gps = gpsProvider?.invoke()
                timed("startCapture") { capture.startCapture(gps) }
            } finally {
                main.post(onStarted)
            }
            // The camera takes a moment to enter recording; an immediate
            // read-back reports a stale "idle" and marks a good start failed.
            delay(750)
            val working = timed("start_isWorking") { capture.isWorking() }
            if (working) {
                lastClockProbeMs = System.currentTimeMillis()
                startPreviewForSync(device)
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
        connectedCamera()
        task("Stopping video recording", after) {
            val device = liveDevice()
            // SDK 2.1.5 decoded raw GPS doubles as protobuf ExtraMetadata before
            // sending Stop, so a GPS argument threw locally and Stop never reached
            // the camera (run-001). 2.2.6 builds a proper ExtraMetadata; if the
            // GPS variant still fails, retry without GPS so Stop always gets sent.
            // Verify the recording state afterwards before deciding on another Stop.
            val gps = gpsProvider?.invoke()
            try {
                try {
                    timed("stopCapture") { device.capture.stopCapture(gps) }
                } catch (error: Exception) {
                    if (error is CancellationException || gps == null) throw error
                    event("stopCapture with GPS failed: ${describe(error)}; retrying without GPS")
                    timed("stopCapture") { device.capture.stopCapture(null) }
                }
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                event("stopCapture call failed: ${describe(error)}; checking recording state")
            }
            delay(1500)
            val working = timed("stop_isWorking") { device.capture.isWorking() }
            if (!working) stopPreviewForSync()
            update {
                copy(recording = working, status = if (working) "Stop sent; camera still recording" else "Idle")
            }
        }
    }

    /**
     * Over WiFi, preview frames each carry the camera's media timestamp — the
     * same clock family the MP4 trailer uses. Each frame becomes a clock
     * reference row (phone stamp at arrival, no round trip).
     */
    private fun startPreviewForSync(device: CameraDevice) {
        android.util.Log.d("CitiusCam",
            "startPreviewForSync called: wifi=${state.wifi} listener=${streamListener != null}")
        if (streamListener != null || !state.wifi) return
        android.util.Log.d("CitiusCam", "startPreviewForSync: init")
        runCatching {
            device.preview.init(app)
            val listener = object : CameraStreamListener {
                override fun onOpening() { android.util.Log.d("CitiusCam", "preview opening") }
                override fun onOpened() { android.util.Log.d("CitiusCam", "preview opened") }
                override fun onIdle() { android.util.Log.d("CitiusCam", "preview idle") }
                override fun onParamsChanged(paramsUpdate: PreviewStreamParamsUpdate) {
                    android.util.Log.d("CitiusCam", "preview params $paramsUpdate")
                }
                private var logged = 0
                override fun onStreamDataNotify(streamData: PreviewStreamFrame) {
                    if (logged < 20 || streamFramesSeen % 300 == 0) {
                        logged++
                        android.util.Log.d("CitiusCam", "frame ts=${streamData.timestamp} " +
                            "type=${streamData.type} bytes=${streamData.data.size}")
                    }
                    if (streamData.timestamp <= 0) return
                    streamFramesSeen++
                    val stamp = PhoneStamp.now()
                    clock?.invoke(stamp, stamp, streamData.timestamp, "preview_stream")
                    if (streamFramesSeen % 60 == 0) {
                        update { copy(clockStatus = "Stream clock feed: $streamFramesSeen frames") }
                    }
                }
            }
            device.preview.registerCameraStreamListener(listener)
            streamListener = listener
            android.util.Log.d("CitiusCam", "startPreviewForSync: listener registered, startStream")
            device.preview.startStream()
            android.util.Log.d("CitiusCam", "startPreviewForSync: startStream returned")
        }.onFailure {
            streamListener = null
            android.util.Log.e("CitiusCam", "startPreviewForSync FAILED: ${it.message}", it)
            val stamp = PhoneStamp.now()
            timing?.record("preview_stream", stamp, stamp, it, "phase=start")
        }
    }

    private fun stopPreviewForSync() {
        val listener = streamListener ?: return
        streamListener = null
        runCatching { camera?.preview?.unregisterCameraStreamListener(listener) }
        runCatching { camera?.preview?.stopStream() }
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

    private fun linkAlive(device: CameraDevice) = runCatching { device.isConnected() }.getOrDefault(false)

    /** Idempotent. Runs on the main thread; the poll loop (not this call) reopens the link. */
    private fun onLinkLost(reason: String) {
        if (state.linkLost) return
        event("camera link lost: $reason")
        update { copy(linkLost = true, status = "Camera link lost - reconnecting") }
    }

    /** The camera's WiFi network disappeared under the SDK connection. */
    fun onWifiNetworkLost() {
        if (state.connected && state.wifi) onLinkLost("camera WiFi network lost")
    }

    /**
     * Reopen the command channel the camera dropped (it force-disconnects the
     * SDK link shortly after a recording ends, while the WiFi stays up). Releases
     * the old device first, as the SDK demo does, because the camera otherwise
     * still holds the session. Caller holds [captureCommands].
     */
    private suspend fun reopenLink(reason: String, throwOnFailure: Boolean = false) {
        lastRelinkMs = System.currentTimeMillis()
        val wifi = wifiNetworkHandle
        val target = bleTarget
        try {
            check(wifi != null || target != null) { "No camera link to reopen" }
            event("camera reconnect: $reason")
            detachCaptureDiagnostics()
            stopPreviewForSync()
            runCatching { camera?.release() }
            val device = CameraDevice.get(if (wifi != null) ConnectType.WIFI else ConnectType.BLE)
            camera = device
            withTimeout(10_000) {
                (if (wifi != null) device.connect(wifi, false) else device.connect(target!!, true)).getOrThrow()
            }
            check(device.isConnected()) { "Camera did not confirm the reconnection" }
            attachCaptureDiagnostics(device)
            val working = runCatching { device.capture.isWorking() }.getOrDefault(false)
            lastRelinkError = null
            badHealthPolls = 0
            event("camera reconnected")
            update { copy(linkLost = false, recording = working, status = if (working) "Recording" else "Reconnected") }
            if (working) startPreviewForSync(device)
        } catch (error: Exception) {
            if (error is CancellationException && !kotlin.coroutines.coroutineContext.isActive) throw error
            val text = describe(error)
            if (text != lastRelinkError) {
                lastRelinkError = text
                event("camera reconnect failed: $text")
            }
            update { copy(linkLost = true, status = "Camera link lost; reconnect failed: $text") }
            if (throwOnFailure) throw error
        }
    }

    /** The current device with a working command channel, reopening it first if needed. */
    private suspend fun liveDevice(): CameraDevice {
        val current = camera ?: error("Connect the camera first")
        if (!state.linkLost && linkAlive(current)) return current
        reopenLink(if (state.linkLost) "link was lost" else "connection reports disconnected", throwOnFailure = true)
        return camera?.takeIf { !state.linkLost } ?: error("Camera link could not be reopened")
    }

    private fun release() {
        detachCaptureDiagnostics()
        stopPreviewForSync()
        runCatching { camera?.stopScan() }
        runCatching { camera?.release() }
        runCatching { bleCamera?.release() }
        camera = null
        bleCamera = null
        wifiNetworkHandle = null
        bleTarget = null
        lastRelinkError = null
        badHealthPolls = 0
        diagnostic = null
        diagnosticAnchor = null
        mediaTimeErrorReported = false
    }

    /** Observe the documented SDK callbacks without turning a callback into another command. */
    private fun attachCaptureDiagnostics(device: CameraDevice) {
        detachCaptureDiagnostics()
        fun note(name: String, mode: FunctionMode, detail: String = "") {
            main.post {
                if (!closed && camera === device) event("SDK $name mode=$mode $detail".trim())
            }
        }
        val listener = object : CaptureStatusListener {
            override fun onCaptureStarting(functionMode: FunctionMode) = note("capture starting", functionMode)
            override fun onCaptureWorking(functionMode: FunctionMode) = note("capture working", functionMode)
            override fun onCaptureStopping(functionMode: FunctionMode) = note("capture stopping", functionMode)
            override fun onCaptureFinish(functionMode: FunctionMode, filePaths: List<String>) =
                note("capture finished", functionMode, "files=${filePaths.joinToString()}")
            override fun onCaptureError(functionMode: FunctionMode, throwable: Throwable) =
                note("capture error", functionMode, throwable.stackTraceToString())
            override fun onCaptureTimeChanged(functionMode: FunctionMode, captureTime: Long) = Unit
            override fun onCaptureCountChanged(functionMode: FunctionMode, captureCount: Int) = Unit
            override fun onCaptureSubStatusChanged(functionMode: FunctionMode, subStatus: CameraCaptureStatus.SubStatus) =
                note("capture sub-status", functionMode, subStatus.toString())
        }
        device.capture.registerCaptureStatusListener(listener)
        captureStatusDevice = device
        captureStatusListener = listener
        // The camera force-disconnects the SDK link without any capture callback.
        val onDrop = object : DisconnectListener {
            override fun onDisconnect(throwable: Throwable?) {
                main.post {
                    if (!closed && camera === device) onLinkLost("SDK disconnect: ${throwable?.message ?: "no reason given"}")
                }
            }
        }
        device.registerDisconnectListener(onDrop)
        disconnectListener = onDrop
    }

    private fun detachCaptureDiagnostics() {
        disconnectListener?.let { listener ->
            runCatching { captureStatusDevice?.unregisterDisconnectListener(listener) }
        }
        disconnectListener = null
        captureStatusListener?.let { listener ->
            runCatching { captureStatusDevice?.capture?.unregisterCaptureStatusListener(listener) }
        }
        captureStatusListener = null
        captureStatusDevice = null
    }

    private fun update(change: CameraState.() -> CameraState) {
        val apply = {
            if (!closed) {
                state = state.change()
                onChanged(state)
                val signature = "${state.connected}|${state.recording}|${state.wifi}|${state.linkLost}|" +
                    "${state.name}|${state.status}|${state.clockStatus}"
                if (signature != lastEventSignature) {
                    lastEventSignature = signature
                    event("connected=${state.connected} link=${if (state.linkLost) "LOST" else "ok"} rec=${state.recording} " +
                        "wifi=${state.wifi} name=${state.name.ifEmpty { "-" }} " +
                        "status=\"${state.status}\" clock=\"${state.clockStatus}\"")
                }
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) apply() else main.post(apply)
    }

    private fun task(message: String, after: () -> Unit = {}, block: suspend () -> Unit) {
        check(!state.busy) { "A camera command is already in progress" }
        update { copy(busy = true, status = message) }
        scope.launch {
            try {
                withTimeout(20_000) { captureCommands.withLock { block() } }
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
            return call().also {
                val detail = if (it is Boolean) "recording=$it" else ""
                timing?.record(action, before, PhoneStamp.now(), null, detail)
            }
        } catch (error: Exception) {
            timing?.record(action, before, PhoneStamp.now(), error, "")
            throw error
        }
    }

    private suspend fun syncPhoneClock(device: CameraDevice, phase: String): Boolean {
        val before = PhoneStamp.now()
        val request = CameraClockRequest.fromPhone(before.epochMs, TimeZone.getDefault().getOffset(before.epochMs))
        diagnostic = null
        diagnosticAnchor = null
        try {
            withTimeout(5000) {
                device.system.setLocalTime(LocalTime(request.utcSeconds, request.timeZoneSeconds)).getOrThrow()
            }
            timing?.record("setLocalTime", before, PhoneStamp.now(), null, request.logDetail(phase))
            mediaTimeErrorReported = false
            mediaClockSupported = true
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
