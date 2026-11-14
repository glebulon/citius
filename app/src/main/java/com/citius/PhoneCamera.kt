package com.citius

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Matrix
import android.graphics.RectF
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.media.CamcorderProfile
import android.media.MediaRecorder
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.util.Size
import android.view.Surface
import android.view.TextureView
import android.widget.Toast
import java.io.File
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit

data class PhoneCameraState(
    val enabled: Boolean = false,
    val recording: Boolean = false,
    val busy: Boolean = false,
    val name: String = "",
    val status: String = "Off",
    val audio: Boolean = false
)

/**
 * The phone's built-in camera as a second recorder next to the Insta360:
 * Camera2 preview into a TextureView plus a MediaRecorder writing directly into
 * DCIM/Citius. Sessions retain a small video link. Camera work is serialized on
 * one background thread; state changes are delivered on the main thread.
 *
 * [start]/[stop] are safe to call from the main thread at any time: a stop
 * issued while a start is still opening its capture session cancels that
 * start instead of leaking a recording.
 */
class PhoneCamera(private val app: Context, private val onChanged: (PhoneCameraState) -> Unit) {
    /** Receives phone timestamps bracketing each recorder call; same shape as the Insta360 sink. */
    var timing: InstaCamera.TimingSink? = null
    /** Human-readable camera events for the session event log. */
    var events: ((String) -> Unit)? = null
    /** Display rotation supplier (`Surface.ROTATION_*`), read when a recording starts. */
    var rotation: () -> Int = { Surface.ROTATION_0 }

    @Volatile var state = PhoneCameraState()
        private set

    private val manager = app.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private val main = Handler(Looper.getMainLooper())
    private val thread = HandlerThread("phonecam").apply { start() }
    private val worker = Handler(thread.looper)
    private val openLock = Semaphore(1)

    // Everything below is touched only on the worker thread unless noted.
    private var textureView: TextureView? = null
    private var cameraId: String? = null
    private var characteristics: CameraCharacteristics? = null
    private var lensFacing = CameraCharacteristics.LENS_FACING_BACK
    private var videoSize: Size = Size(1920, 1080)
    private var profile: CamcorderProfile? = null
    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var previewSurface: Surface? = null
    private var recorder: MediaRecorder? = null
    private var preparingRecorder: MediaRecorder? = null
    private var recordingOutput: PhoneVideoGallery.Recording? = null
    private var opening = false
    private var starting = false
    private var cancelRequested = false
    @Volatile private var closed = false
    /**
     * Set synchronously by [enable]/[disable] so worker-side guards are
     * correct even before the main thread applies the matching state update.
     */
    @Volatile private var wantEnabled = false
    private var lastEventSignature: String? = null

    private fun event(line: String) = events?.invoke(line)

    /** Attach the aiming preview. Must be called on the main thread. */
    fun attach(view: TextureView) {
        textureView = view
        view.surfaceTextureListener = surfaceListener
        if (view.isAvailable) {
            view.surfaceTexture?.let { surfaceListener.onSurfaceTextureAvailable(it, view.width, view.height) }
        }
    }

    /** V1 records phone video only while its activity is visible. */
    fun detach() {
        textureView?.surfaceTextureListener = null
        textureView = null
        rotation = { Surface.ROTATION_0 }
        disable()
        worker.post {
            previewSurface?.release()
            previewSurface = null
        }
    }

    fun enable() {
        wantEnabled = true
        worker.post {
            if (closed) return@post
            if (device != null || opening) {
                update { copy(enabled = true, status = "Preview") }
                return@post
            }
            update { copy(enabled = true, busy = true, status = "Opening camera") }
            try {
                pickCamera()
                openLocked()
            } catch (error: Exception) {
                update { copy(enabled = false, busy = false, status = "Error: ${describe(error)}") }
            }
        }
    }

    /** Stops any recording and closes the camera; the toggle returns to Off. */
    fun disable() {
        wantEnabled = false
        worker.post {
            if (closed) return@post
            cancelRequested = true
            stopLocked("off")
            closeLocked()
            update { PhoneCameraState(status = "Off") }
        }
    }

    /** Releases the camera for good; call from the main thread at shutdown. */
    fun close() {
        closed = true
        wantEnabled = false
        worker.post {
            cancelRequested = true
            stopLocked("closed")
            closeLocked()
        }
        thread.quitSafely()
    }

    /**
     * Records into DCIM and links the video to the session's logical [file].
     * If the camera is already recording this is a no-op;
     * if a stop is pending it runs first (same worker queue, so order holds).
     */
    fun start(file: File) {
        if (closed || !wantEnabled || state.recording) return
        // Finalization can run before the worker consumes this request.
        // Publish the pending start now so an immediate Stop cannot close its log.
        update { copy(busy = true, status = "Starting video") }
        worker.post {
            if (closed || !wantEnabled) {
                event("start skipped: phone camera is off")
                update { copy(busy = false) }
                return@post
            }
            if (recorder != null || starting) return@post
            startLocked(file)
        }
    }

    fun stop() = worker.post {
        if (starting) cancelRequested = true
        stopLocked("stop")
    }

    // Worker-thread internals

    private fun pickCamera() {
        val ids = manager.cameraIdList
        check(ids.isNotEmpty()) { "This phone has no camera" }
        val chosen = ids.firstOrNull { id ->
            runCatching {
                manager.getCameraCharacteristics(id)
                    .get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
            }.getOrDefault(false)
        } ?: ids.first()
        cameraId = chosen
        characteristics = manager.getCameraCharacteristics(chosen)
        lensFacing = characteristics!!.get(CameraCharacteristics.LENS_FACING)
            ?: CameraCharacteristics.LENS_FACING_BACK
        profile = chosen.toIntOrNull()?.let { id ->
            runCatching {
                if (CamcorderProfile.hasProfile(id, CamcorderProfile.QUALITY_1080P))
                    CamcorderProfile.get(id, CamcorderProfile.QUALITY_1080P)
                else CamcorderProfile.get(id, CamcorderProfile.QUALITY_HIGH)
            }.getOrNull()
        }
        val sizes = characteristics!!
            .get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            ?.getOutputSizes(MediaRecorder::class.java) ?: emptyArray()
        val profileSize = profile?.let { Size(it.videoFrameWidth, it.videoFrameHeight) }
        videoSize = profileSize
            ?: sizes.filter { it.width <= 1920 }.maxByOrNull { it.width * it.height }
            ?: sizes.firstOrNull() ?: Size(1280, 720)
        event("camera $chosen ${videoSize.width}x${videoSize.height}" +
            (profile?.let { " profile ${it.videoFrameRate}fps ${it.videoBitRate / 1_000_000}Mbps" } ?: ""))
    }

    private fun openLocked() {
        val id = cameraId ?: return
        if (!openLock.tryAcquire(2500, TimeUnit.MILLISECONDS)) {
            update { copy(enabled = false, busy = false, status = "Camera did not release in time") }
            return
        }
        try {
            opening = true
            manager.openCamera(id, deviceCallback, worker)
        } catch (error: SecurityException) {
            opening = false
            openLock.release()
            update { copy(enabled = false, busy = false, status = "Camera permission missing") }
        } catch (error: Exception) {
            opening = false
            openLock.release()
            throw error
        }
    }

    private val deviceCallback = object : CameraDevice.StateCallback() {
        override fun onOpened(opened: CameraDevice) {
            opening = false
            openLock.release()
            if (closed || !wantEnabled) {
                runCatching { opened.close() }
                return
            }
            device = opened
            update {
                copy(busy = false, name = if (lensFacing == CameraCharacteristics.LENS_FACING_BACK)
                    "Rear camera" else "Front camera")
            }
            if (previewSurface != null) startPreviewSession()
            else update { copy(status = "Ready (no preview)") }
        }

        override fun onDisconnected(disconnected: CameraDevice) {
            opening = false
            openLock.release()
            runCatching { disconnected.close() }
            if (device === disconnected) device = null
            event("camera disconnected")
            update { copy(busy = false, recording = false, status = "Camera disconnected") }
        }

        override fun onError(failed: CameraDevice, error: Int) {
            opening = false
            openLock.release()
            runCatching { failed.close() }
            if (device === failed) device = null
            update { copy(enabled = false, busy = false, recording = false, status = "Camera error $error") }
        }
    }

    private val surfaceListener = object : TextureView.SurfaceTextureListener {
        override fun onSurfaceTextureAvailable(texture: SurfaceTexture, width: Int, height: Int) {
            worker.post {
                texture.setDefaultBufferSize(videoSize.width, videoSize.height)
                previewSurface = Surface(texture)
                if (device != null) startPreviewSession()
            }
        }

        override fun onSurfaceTextureSizeChanged(texture: SurfaceTexture, width: Int, height: Int) {
            textureView?.let(::configureTransform)
        }

        override fun onSurfaceTextureDestroyed(texture: SurfaceTexture): Boolean {
            worker.post {
                previewSurface?.release()
                previewSurface = null
            }
            return true
        }

        override fun onSurfaceTextureUpdated(texture: SurfaceTexture) = Unit
    }

    /** Center-crop transform so the 16:9 sensor fills the view without stretching. */
    private fun configureTransform(view: TextureView) {
        val vw = view.width.toFloat()
        val vh = view.height.toFloat()
        if (vw <= 0f || vh <= 0f) return
        val viewRect = RectF(0f, 0f, vw, vh)
        val bufferRect = RectF(0f, 0f, videoSize.height.toFloat(), videoSize.width.toFloat())
        val cx = viewRect.centerX()
        val cy = viewRect.centerY()
        val matrix = Matrix()
        matrix.setRectToRect(viewRect, bufferRect, Matrix.ScaleToFit.FILL)
        val scale = Math.max(vh / bufferRect.height(), vw / bufferRect.width())
        matrix.postScale(scale, scale, cx, cy)
        val rot = rotation()
        if (rot == Surface.ROTATION_90 || rot == Surface.ROTATION_270) {
            matrix.postRotate(90f * (rot - Surface.ROTATION_90), cx, cy)
        }
        view.setTransform(matrix)
    }

    private fun startPreviewSession() {
        val dev = device ?: return
        val preview = previewSurface ?: return
        session?.close()
        try {
            dev.createCaptureSession(listOf(preview), object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(configured: CameraCaptureSession) {
                    if (device !== dev || closed) {
                        configured.close()
                        return
                    }
                    session = configured
                    try {
                        val request = dev.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
                        request.addTarget(preview)
                        request.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                        configured.setRepeatingRequest(request.build(), null, worker)
                        update { copy(status = "Preview") }
                    } catch (error: Exception) {
                        update { copy(status = "Preview error: ${describe(error)}") }
                    }
                }

                override fun onConfigureFailed(failed: CameraCaptureSession) {
                    update { copy(status = "Preview failed") }
                }
            }, worker)
        } catch (error: Exception) {
            update { copy(status = "Preview error: ${describe(error)}") }
        }
    }

    private fun startLocked(file: File) {
        val dev = device ?: run {
            event("start skipped: camera not open")
            update { copy(busy = false, status = "Start failed: camera not open") }
            return
        }
        starting = true
        cancelRequested = false
        // DCIM holds the recorder output from the start. Publish only after a successful stop.
        update { copy(busy = true, status = "Starting video") }
        try {
            val output = PhoneVideoGallery.create(app, file)
            recordingOutput = output
            val withAudio = app.checkSelfPermission(Manifest.permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED
            val rec = buildRecorder(output.descriptor.fileDescriptor, withAudio)
            preparingRecorder = rec
            rec.prepare()
            val surfaces = listOfNotNull(previewSurface, rec.surface)
            dev.createCaptureSession(surfaces, object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(configured: CameraCaptureSession) {
                    if (recordingOutput !== output) {
                        configured.close()
                        runCatching { rec.release() }
                        return
                    }
                    starting = false
                    preparingRecorder = null
                    if (device !== dev || closed || cancelRequested) {
                        configured.close()
                        runCatching { rec.release() }
                        discardRecording()
                        if (!closed && wantEnabled) startPreviewSession()
                        update { copy(busy = false, status = if (wantEnabled) "Preview" else "Off") }
                        return
                    }
                    session = configured
                    try {
                        val request = dev.createCaptureRequest(CameraDevice.TEMPLATE_RECORD)
                        previewSurface?.let(request::addTarget)
                        request.addTarget(rec.surface)
                        request.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                        configured.setRepeatingRequest(request.build(), null, worker)
                    } catch (error: Exception) {
                        failStart(rec, error)
                        return
                    }
                    val before = PhoneStamp.now()
                    var failure: Throwable? = null
                    try {
                        rec.start()
                    } catch (error: Exception) {
                        failure = error
                    }
                    val after = PhoneStamp.now()
                    timing?.record("phone_startCapture", before, after, failure,
                        "file=${file.name}; uri=${output.uri}; audio=$withAudio")
                    if (failure == null) {
                        recorder = rec
                        update {
                            copy(busy = false, recording = true, audio = withAudio,
                                status = "Recording ${file.name}")
                        }
                        event("recording ${file.name}${if (withAudio) "" else " (no audio)"}")
                        if (cancelRequested) stopLocked("cancelled start")
                    } else {
                        failStart(rec, failure)
                    }
                }

                override fun onConfigureFailed(failed: CameraCaptureSession) {
                    if (recordingOutput !== output) {
                        failed.close()
                        runCatching { rec.release() }
                        return
                    }
                    starting = false
                    preparingRecorder = null
                    runCatching { rec.release() }
                    discardRecording()
                    update { copy(busy = false, status = "Capture session failed") }
                    event("start failed: capture session could not be configured")
                    val stamp = PhoneStamp.now()
                    timing?.record("phone_startCapture", stamp, stamp,
                        IllegalStateException("Capture session configuration failed"), "file=${file.name}")
                }
            }, worker)
        } catch (error: Exception) {
            starting = false
            runCatching { preparingRecorder?.release() }
            preparingRecorder = null
            discardRecording()
            val stamp = PhoneStamp.now()
            timing?.record("phone_startCapture", stamp, stamp, error, "file=${file.name}")
            update { copy(busy = false, status = "Start error: ${describe(error)}") }
            event("start failed: ${describe(error)}")
        }
    }

    private fun failStart(rec: MediaRecorder, failure: Throwable?) {
        runCatching { rec.release() }
        discardRecording()
        update { copy(busy = false, status = "Start error: ${describe(failure ?: IllegalStateException())}") }
        event("start failed: ${describe(failure ?: IllegalStateException("unknown"))}")
        startPreviewSession()
    }

    private fun discardRecording() {
        val output = recordingOutput
        recordingOutput = null
        runCatching { output?.discard() }
            .onFailure { event("Could not remove unfinished DCIM video: ${describe(it)}") }
    }

    /** [why] is only for the event log. Safe to call when not recording. */
    private fun stopLocked(why: String) {
        val rec = recorder ?: return
        recorder = null
        val output = recordingOutput
        recordingOutput = null
        val before = PhoneStamp.now()
        var failure: Throwable? = null
        try {
            runCatching { session?.stopRepeating() }
            rec.stop()
        } catch (error: Exception) {
            failure = error
        }
        val after = PhoneStamp.now()
        timing?.record("phone_stopCapture", before, after, failure,
            "file=${output?.sessionFile?.name ?: ""}; uri=${output?.uri ?: ""}; $why")
        runCatching { rec.reset() }
        runCatching { rec.release() }
        if (failure == null && output != null) {
            // Only closes the descriptor, publishes the media entry and stores its session link.
            runCatching { output.finish() }.onFailure { failure = it }
        } else {
            runCatching { output?.discard() }
                .onFailure { event("Could not remove unfinished DCIM video: ${describe(it)}") }
        }
        if (failure != null) {
            event("stop error ($why): ${describe(failure!!)}")
            val error = failure!!
            main.post { Toast.makeText(app, "Phone video could not be finalized: ${describe(error)}",
                Toast.LENGTH_LONG).show() }
        } else event("saved ${output?.uri ?: "video"} ($why)")
        if (wantEnabled && !closed) startPreviewSession()
        update { copy(busy = false, recording = false, status = if (wantEnabled) "Preview" else "Off") }
    }

    private fun orientationHint(): Int {
        val sensor = characteristics?.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
        val displayDeg = when (rotation()) {
            Surface.ROTATION_90 -> 90
            Surface.ROTATION_180 -> 180
            Surface.ROTATION_270 -> 270
            else -> 0
        }
        val sign = if (lensFacing == CameraCharacteristics.LENS_FACING_FRONT) -1 else 1
        return (sensor - displayDeg * sign + 360) % 360
    }

    private fun buildRecorder(output: java.io.FileDescriptor, withAudio: Boolean): MediaRecorder {
        @Suppress("DEPRECATION")
        val rec = if (Build.VERSION.SDK_INT >= 31) MediaRecorder(app) else MediaRecorder()
        try {
            val p = profile
            if (withAudio) rec.setAudioSource(MediaRecorder.AudioSource.CAMCORDER)
            rec.setVideoSource(MediaRecorder.VideoSource.SURFACE)
            rec.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            if (withAudio) {
                rec.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                rec.setAudioEncodingBitRate(p?.audioBitRate ?: 128_000)
                rec.setAudioSamplingRate(p?.audioSampleRate ?: 48_000)
                rec.setAudioChannels(p?.audioChannels ?: 2)
            }
            rec.setVideoEncoder(MediaRecorder.VideoEncoder.H264)
            rec.setVideoEncodingBitRate(p?.videoBitRate ?: 12_000_000)
            rec.setVideoFrameRate(p?.videoFrameRate ?: 30)
            rec.setVideoSize(videoSize.width, videoSize.height)
            rec.setOrientationHint(orientationHint())
            rec.setOutputFile(output)
            return rec
        } catch (error: Exception) {
            runCatching { rec.release() }
            throw error
        }
    }

    private fun closeLocked() {
        // Closing while Camera2 configures a start must also remove its pending DCIM output.
        runCatching { preparingRecorder?.release() }
        preparingRecorder = null
        if (starting) {
            starting = false
            discardRecording()
        }
        runCatching { session?.close() }
        session = null
        if (device != null) {
            // Wait for a pending openCamera to resolve so its callback can close it.
            try {
                if (!openLock.tryAcquire(2500, TimeUnit.MILLISECONDS)) return
            } catch (_: InterruptedException) {
                return
            }
            runCatching { device?.close() }
            device = null
            openLock.release()
        }
        opening = false
    }

    private fun update(change: PhoneCameraState.() -> PhoneCameraState) {
        val apply = {
            if (!closed) {
                state = state.change()
                onChanged(state)
                val signature = "${state.enabled}|${state.recording}|${state.busy}|${state.status}"
                if (signature != lastEventSignature) {
                    lastEventSignature = signature
                    event("enabled=${state.enabled} rec=${state.recording} " +
                        "status=\"${state.status}\"")
                }
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) apply() else main.post(apply)
    }

    private fun describe(error: Throwable) = error.message ?: error.javaClass.simpleName
}
