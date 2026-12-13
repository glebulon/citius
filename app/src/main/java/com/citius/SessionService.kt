package com.citius

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.bluetooth.BluetoothDevice
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.location.LocationManager
import android.net.ConnectivityManager
import android.net.Network
import java.io.File
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiNetworkSpecifier
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import java.util.Locale

/** Owns connections, timing and log finalization independently of any activity. */
class SessionService : Service() {
    interface Listener {
        fun onChanged()
        fun onGps(event: NmeaEvent)
        fun onMessage(text: String)
    }

    inner class LocalBinder : Binder() {
        val service get() = this@SessionService
    }

    internal var listener: Listener? = null
    private val handler = Handler(Looper.getMainLooper())
    private var foreground = false
    private var destroying = false
    private var renderPending = false
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiCallback: ConnectivityManager.NetworkCallback? = null
    internal var lastRate: RateSnapshot? = null
    internal var lastQuality: NmeaEvent.Quality? = null
    internal var gpsStatusText = "GPS / NOT CONNECTED"
    internal var obdStatusText = "OBD-II / NOT CONNECTED"
    internal val active get() = session != null || autoEngine != null || pendingRunClose != null || cameraTestLog != null

    private lateinit var insta: InstaCamera
    private lateinit var goPro: GoProCamera
    private lateinit var goProWifi: Hero7Wifi
    private lateinit var goProScanner: GoProBleScanner
    internal lateinit var camera: RecordingCamera
        private set
    internal val activeInsta get() = camera as? InstaCamera
    internal var phoneCamera: PhoneCamera? = null
    internal var phoneCamEnabled = false
    internal var gpsClient: GpsClient? = null
    internal var obdClient: Elm327Client? = null
    @Volatile internal var session: SessionLog? = null
    private var gnssClock: GnssClockReference? = null
    internal var sessionStartNanos = 0L
    internal var lastSavedSession: String? = null
    internal var gpsName = ""
    internal var obdName = ""

    private var rateMeter = GpsRateMeter()
    internal var lastFixNanos = 0L
    internal var rejected = 0
    internal var lastFix: GpsFix? = null
    internal var obdPids: List<ObdPid> = emptyList()
    internal val obdSamples = HashMap<Int, ObdSample>()
    internal val obdUnavailable = HashSet<Int>()

    // Autocross
    internal var autoEngine: AutocrossTiming? = null
    internal var autoSession: AutocrossSession? = null
    internal var autoSessionLabel: String? = null
    internal var autoRunIndex = 0
    private var autoRunStem: String? = null
    private var autoRecordingStartNanos = 0L
    private var autoTimingStartUtc: Double? = null
    internal var autoTimingStartNanos = 0L
    private var autoTimingFinishUtc: Double? = null
    internal var lastAutoResult: String? = null
    internal var autoRunsCommitted = 0
    internal var autoSummaryError = false
    /** Fastest completed lap/run in the active session; drives the live delta. */
    internal var bestLapSeconds: Double? = null
    internal var pendingRunClose: SessionLog? = null
    private var runTimingSink: CameraTimingSink? = null
    internal var cameraArbiter: CameraReconciler? = null
    private val finalization = RecordingFinalization()
    internal var cameraStopUnconfirmed = false
        private set(value) {
            val edit = getSharedPreferences("camera_recovery", MODE_PRIVATE).edit()
            if (value && !field && ::camera.isInitialized) {
                edit.putBoolean("gopro", camera === goPro)
                edit.putString("gopro_id", if (camera === goPro) goPro.cameraId else null)
            }
            field = value
            edit.putBoolean("stop_unconfirmed", value).apply()
        }
    internal var cameraTestLog: SessionLog? = null
        private set
    internal var lastCameraTestPath: String? = null
        private set
    internal val cameraTestLines = ArrayDeque<String>()
    private val testRequestIds = linkedSetOf<String>()
    private var testEnding = false
    private var finalizationTick: Runnable? = null
    private var runUsesCamera = false
    private var restoreCameraOptionsAfterTest = false

    override fun onCreate() {
        super.onCreate()
        cameraStopUnconfirmed = getSharedPreferences("camera_recovery", MODE_PRIVATE)
            .getBoolean("stop_unconfirmed", false)
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, "Recording", NotificationManager.IMPORTANCE_LOW)
        )
        insta = InstaCamera(application) { if (camera === insta) cameraChanged(it) }
        goProScanner = GoProBleScanner(application)
        goProWifi = Hero7Wifi(getSystemService(ConnectivityManager::class.java))
        goPro = GoProCamera(goProWifi::client) {
            if (camera === goPro) cameraChanged(it)
        }
        camera = insta
        insta.diagnosticSink = { value, phase ->
            (session ?: pendingRunClose)?.cameraDiagnostic(value, phase)
            cameraTestLog?.cameraDiagnostic(value, phase)
        }
        insta.events = { line ->
            (session ?: pendingRunClose)?.event("camera", line)
            cameraTestLog?.event("camera", line)
            if (cameraTestLog != null) testLine(line)
        }
        insta.traceTiming = CameraTimingSink { action, before, after, failure, detail ->
            cameraTestLog?.camera(action, before, after, failure, detail)
        }
        goPro.events = insta.events
        goPro.traceTiming = insta.traceTiming
        insta.gpsProvider = {
            freshFix()?.let { fix ->
                com.arashivision.sdk.camera.api.param.gps.GpsInfo(
                    fix.latitude, fix.longitude, fix.altitudeMeters ?: 0.0, System.currentTimeMillis())
            }
        }
        phoneCamera = PhoneCamera(application) {
            maybeFinalizeRunLog()
            changed()
        }.apply {
            timing = CameraTimingSink { action, before, after, failure, detail ->
                (session ?: pendingRunClose)?.camera(action, before, after, failure, detail)
            }
            events = { line -> (session ?: pendingRunClose)?.event("phonecam", line) }
        }
        phoneCamEnabled = getSharedPreferences("phonecam", MODE_PRIVATE).getBoolean("enabled", false)
    }

    override fun onBind(intent: Intent): IBinder = LocalBinder()

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            if (cameraTestLog != null) cameraTestCommand("end")
            else if (autoEngine != null) endAutocross() else stopLog()
        }
        // A delayed start command must not leave an idle started service behind.
        if (!active) {
            releaseIfIdle()
            stopSelfResult(startId)
        }
        // Never silently restart a new recording or reconnect an orphaned camera.
        return START_NOT_STICKY
    }

    /** Called only by a visible activity, after runtime location permission. */
    private fun beginForeground(): Boolean {
        if (foreground) return true
        val manager = getSystemService(LocationManager::class.java)
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED ||
            manager?.isLocationEnabled != true) {
            message("Enable Location and grant precise location permission before starting a session.")
            return false
        }
        return try {
            startForegroundService(Intent(this, SessionService::class.java))
            val notification = notification()
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(NOTIFICATION_ID, notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION or
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
            } else startForeground(NOTIFICATION_ID, notification)
            foreground = true
            wakeLock = getSystemService(PowerManager::class.java)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Citius:session").apply { acquire() }
            true
        } catch (error: Exception) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            foreground = false
            wakeLock?.let { if (it.isHeld) it.release() }
            wakeLock = null
            stopSelf()
            message("Cannot start background recording: ${error.message}")
            false
        }
    }

    private fun notification(): Notification {
        val open = PendingIntent.getActivity(this, 0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(this, 1,
            Intent(this, SessionService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val phase = when {
            pendingRunClose != null -> "Finalizing"
            session != null -> "Recording"
            else -> "Session armed"
        }
        val sources = buildList {
            if (gpsClient != null) add(gpsName.ifEmpty { "GPS" })
            if (obdClient != null) add("OBD")
            if (camera.state.connected) add(camera.state.name.ifEmpty { "Camera" })
        }.joinToString(" · ").ifEmpty { "No sources connected" }
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_recording)
            .setContentTitle("Citius recording session")
            .setContentText("$phase · $sources")
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(Notification.CATEGORY_SERVICE)
            .addAction(Notification.Action.Builder(null, "Stop", stop).build())
            .build()
    }

    private fun releaseIfIdle() {
        if (active || !foreground) return
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
        foreground = false
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun changed() {
        if (destroying || renderPending) return
        renderPending = true
        handler.postDelayed({
            renderPending = false
            if (!destroying) {
                if (foreground && (Build.VERSION.SDK_INT < 33 ||
                        checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED))
                    getSystemService(NotificationManager::class.java)
                    .notify(NOTIFICATION_ID, notification())
                listener?.onChanged()
            }
        }, 100)
    }
    private fun renderLog() = changed()
    private fun renderAuto() = changed()
    private fun updateMapCourse() = changed()
    private fun setGpsStatus(text: String) { gpsStatusText = text; changed() }
    private fun setObdStatus(text: String) { obdStatusText = text; changed() }
    private fun message(text: String) {
        (session ?: pendingRunClose)?.event("recorder", text)
        testLine("recorder: $text")
        listener?.onMessage(text)
    }
    private fun onMain(action: () -> Unit) {
        if (destroying) return
        if (Looper.myLooper() == Looper.getMainLooper()) action()
        else handler.post { if (!destroying) action() }
    }
    private fun runCommand(command: () -> Unit) {
        try { command() } catch (error: IllegalStateException) { message(error.message ?: "Command failed") }
    }

    internal fun startLog() {
        if (!canBeginSession()) return
        if (autoEngine != null) {
            message("A session is armed. End it before starting a manual log.")
            return
        }
        if (pendingRunClose != null) {
            message("A previous log is still finalizing; wait for the camera to settle.")
            return
        }
        if (session != null) return
        // Open the log immediately (never after a camera wait) and bind the
        // timing sink before requesting the start so every camera call is
        // captured against this log.
        if (!beginForeground()) return
        val opened = openSessionLog() ?: run { releaseIfIdle(); return }
        val sink = CameraTimingSink(opened::camera)
        runTimingSink = sink
        camera.timing = sink
        runUsesCamera = camera.state.connected
        activeInsta?.clock = { before, after, mediaTime, phase -> opened.cameraClock(before, after, mediaTime, phase) }
        startGnssClockFor(opened)
        startPhoneCapture(opened)
        if (camera.state.connected && !camera.state.recording) {
            arbiter().onCameraState(camera.state.busy, camera.state.recording, camera.state.controlAvailable)
            arbiter().want(true)
        }
    }

    private fun openSessionLog(): SessionLog? {
        val root = LogFileProvider.sessionsRoot(this)
        val log = try {
            SessionLog.start(root, sessionMetadata())
        } catch (error: Exception) {
            message("Cannot start the log: ${error.message}")
            return null
        }
        session = log
        activeInsta?.diagnostic?.let { log.cameraDiagnostic(it, "session_start", SystemClock.elapsedRealtimeNanos()) }
        writeSetupBaseline(log.dir)
        sessionStartNanos = SystemClock.elapsedRealtimeNanos()
        renderLog()
        return log
    }

    internal fun stopLog() {
        if (autoEngine != null) {
            message("Autocross controls this run. Tap END SESSION to finish the session.")
            return
        }
        val log = session ?: return
        scheduleLogClose(log)
        renderLog()
    }

    private fun sessionMetadata(): Map<String, String> = buildMap {
        put("app", "Citius ${packageManager.getPackageInfo(packageName, 0).versionName}")
        put("phone", "${Build.MANUFACTURER} ${Build.MODEL}")
        put("android", Build.VERSION.RELEASE)
        put("gps", gpsName.ifEmpty { "not connected" })
        put("obd", obdName.ifEmpty { "not connected" })
        put("camera", camera.state.name.ifEmpty { "not connected" })
        put("phone_camera", if (phoneCamEnabled) "phone built-in camera" else "not used")
        activeCar()?.let { put("car", it.name) }
    }

    internal fun carsRoot(): File = File(getExternalFilesDir(null) ?: filesDir, "cars")

    /** The car marked active in the profile editor, if it still exists. */
    internal fun activeCar(): CarStore.Car? {
        val name = getSharedPreferences("cars", MODE_PRIVATE).getString("active", null) ?: return null
        return CarStore.list(getExternalFilesDir(null) ?: filesDir).firstOrNull { it.name == name }
    }

    /**
     * Copies the active car's adjustable values into the session's setup.csv
     * as the run-0 baseline. Never fatal: setup logging must not break
     * recording.
     */
    private fun writeSetupBaseline(dir: File) {
        val car = activeCar() ?: return
        runCatching {
            val baseline = SetupLog.baseline(car.profile)
            if (baseline.isNotEmpty()) SetupLog.write(SetupLog.file(dir), baseline)
        }
    }

    internal fun connectGps(device: BluetoothDevice) {
        if (Build.VERSION.SDK_INT >= 31 &&
            checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
            message("GPS needs Nearby devices permission.")
            return
        }
        disconnectGps()
        rateMeter = GpsRateMeter()
        rejected = 0
        lastFixNanos = 0
        lastFix = null
        gpsName = device.name ?: device.address
        lateinit var client: BluetoothGpsClient
        client = BluetoothGpsClient(device,
            { status ->
                session?.event("gps", status)
                onMain { if (gpsClient === client) setGpsStatus("GPS / $status") }
            },
            { line, received ->
                session?.nmea(received, line)
                NmeaParser.parse(line, received)?.let { handleGpsEvent(client, it) }
            },
            if ((applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0)
                { before, after, bytes, count -> session?.gpsBytes(before, after, bytes, count) }
            else null
        )
        gpsClient = client
        changed()
        client.connect()
    }

    internal fun connectInternalGps() {
        disconnectGps()
        rateMeter = GpsRateMeter()
        rejected = 0
        lastFixNanos = 0
        lastFix = null
        gpsName = "Phone GPS (internal)"
        val manager = getSystemService(LocationManager::class.java)
        if (manager == null) {
            message("This phone does not have a location service.")
            return
        }
        lateinit var client: InternalGpsClient
        client = InternalGpsClient(manager,
            { status ->
                session?.event("gps", status)
                onMain { if (gpsClient === client) setGpsStatus("GPS / $status") }
            },
            { event -> handleGpsEvent(client, event) })
        gpsClient = client
        changed()
        client.connect()
    }

    private fun handleGpsEvent(client: GpsClient, event: NmeaEvent) {
        // Always serialized on the main thread: engine decisions and run-log
        // writes happen here so the fix that opens a run is logged after the
        // run log exists, and the fix that stops it lands before close. The
        // autoEngine check belongs here too so arm/end races cannot drop a
        // fix or write into the wrong log.
        onMain {
            if (gpsClient !== client) return@onMain
            if (autoEngine != null) {
                handleAutoGpsEvent(event)
            } else {
                val log = session
                if (event is NmeaEvent.Fix) log?.fix(event.value)
                if (event is NmeaEvent.Quality) log?.quality(event)
            }
            when (event) {
                is NmeaEvent.Fix -> {
                    lastFix = event.value
                    lastFixNanos = event.value.receivedNanos
                    lastRate = rateMeter.add(event.value)
                }
                is NmeaEvent.Quality -> lastQuality = event
                is NmeaEvent.Invalid -> {
                    rejected++
                    session?.event("gps", "nmea rejected: ${event.reason}" +
                        (event.raw?.let { " | $it" } ?: ""))
                    setGpsStatus("GPS / ${event.reason}")
                }
            }
            listener?.onGps(event)
        }
    }

    private fun handleAutoGpsEvent(event: NmeaEvent) {
        val engine = autoEngine ?: return
        if (event is NmeaEvent.Fix) {
            if (pendingRunClose != null || cameraStopUnconfirmed && session == null) return
            if (session == null && cameraReadinessError() != null) {
                // Do not let the engine consume a staging/start crossing while
                // the camera cannot accept a new recording.
                engine.breakContinuity()
                return
            }
            val deferred = ArrayList<AutoEvent>()
            for (e in engine.feed(event.value)) {
                if (e is AutoEvent.RecordingStarted) openAutoRun(e) else deferred += e
            }
            session?.fix(event.value)
            deferred.forEach(::onAutoEvent)
        }
        if (event is NmeaEvent.Quality) session?.quality(event)
    }

    internal fun disconnectGps() {
        gpsClient?.disconnect()
        gpsClient = null
        gpsName = ""
        setGpsStatus("GPS / NOT CONNECTED")
    }

    internal fun resumeAutocross(info: SessionStore.Info) {
        if (!canBeginSession()) return
        if (autoEngine != null || session != null || pendingRunClose != null) {
            message("A log or session is already active.")
            return
        }
        if (camera.state.connected && (camera.state.recording || camera.state.busy)) {
            message("The camera is already recording or busy; the session cannot take control of it.")
            return
        }
        val course = AutocrossSession.loadCourse(info.dir) ?: run {
            message("${info.dir.name} has no course.txt — it cannot be resumed.")
            return
        }
        if (!beginForeground()) return
        val auto = try { AutocrossSession.load(info.dir) } catch (error: Exception) {
            message("Cannot resume session: ${error.message}")
            releaseIfIdle()
            return
        }
        val highest = auto.highestRunIndex()
        autoSession = auto
        autoSessionLabel = info.displayName
        autoEngine = AutocrossTiming(course, initialRunIndex = highest)
        autoRunIndex = highest
        autoRunStem = null
        autoRunsCommitted = auto.runRecords().size
        bestLapSeconds = auto.runRecords().mapNotNull { it.durationSeconds }.minOrNull()
        autoSummaryError = false
        autoTimingStartUtc = null
        autoTimingStartNanos = 0L
        autoTimingFinishUtc = null
        lastAutoResult = null
        pendingRunClose = null
        updateMapCourse()
        renderAuto()
        freshFix()?.let { handleAutoGpsEvent(NmeaEvent.Fix(it)) }
        message("Resumed ${info.displayName} — ${autoRunsCommitted} " +
            "${if (course.lapping) "lap" else "run"}${if (autoRunsCommitted == 1) "" else "s"} on " +
            "file, course loaded from the session. " +
            if (course.lapping) "Cross Start/Finish to continue lapping, or tap START STINT to " +
                "open a new stint." else "Enter staging or tap STAGE NOW to start the next run.")
    }

    internal fun freshFix(): GpsFix? {
        val fix = lastFix
        if (fix == null || SystemClock.elapsedRealtimeNanos() - lastFixNanos > 2_000_000_000L) return null
        return fix
    }

    internal fun beginAutoSession(course: Course, description: String, trackName: String?): Boolean {
        if (!canBeginSession()) return false
        if (session != null || autoEngine != null || pendingRunClose != null) return false
        if (!beginForeground()) return false
        val root = LogFileProvider.sessionsRoot(this)
        val metadata = if (trackName == null) sessionMetadata()
            else sessionMetadata() + ("track" to trackName)
        val auto = try {
            AutocrossSession.create(root, metadata, course)
        } catch (error: Exception) {
            message("Cannot create the session: ${error.message}")
            releaseIfIdle()
            return false
        }
        autoSession = auto
        autoSessionLabel = auto.dir.name
        writeSetupBaseline(auto.dir)
        autoEngine = AutocrossTiming(course)
        autoRunIndex = 0
        autoRunStem = null
        autoRunsCommitted = 0
        bestLapSeconds = null
        autoSummaryError = false
        autoTimingStartUtc = null
        autoTimingFinishUtc = null
        lastAutoResult = null
        pendingRunClose = null
        updateMapCourse()
        renderAuto()
        freshFix()?.let { handleAutoGpsEvent(NmeaEvent.Fix(it)) }
        message(
            if (course.lapping)
                "Session armed in ${auto.dir.name} with $description. Recording opens at the " +
                    "first Start/Finish crossing (or tap START STINT to start in the pits); each " +
                    "crossing ends a lap and starts the next. Recording runs until END SESSION. " +
                    "Times are GPS-derived estimates, not official timing."
            else
                "Autocross armed in ${auto.dir.name} with $description. Enter staging or tap " +
                    "STAGE NOW to start recording before your run. The timer starts only at START; the " +
                    "session stays armed until END SESSION. Times are GPS-derived estimates, not " +
                    "official timing." +
                    if (trackName == null)
                        " Staging was auto-placed before the start line." else "")
        return true
    }

    internal fun endAutocross() {
        val runLog = session
        if (runLog != null && autoSession != null) commitAutoRun()
        if (runLog != null) scheduleLogClose(runLog)
        autoEngine = null
        lastSavedSession = autoSession?.dir?.name
        autoSession = null
        autoSessionLabel = null
        autoRunStem = null
        bestLapSeconds = null
        releaseIfIdle()
        updateMapCourse()
        renderLog()
        renderAuto()
    }

    private fun canBeginSession(): Boolean {
        val error = if (cameraTestLog != null) "End the camera recording test first." else cameraReadinessError()
        if (error != null) {
            message(error)
            return false
        }
        return true
    }

    private fun cameraReadinessError(): String? {
        if (phoneCamEnabled && phoneCamera?.state?.let { it.busy || it.recording } == true)
            return "Wait for the phone camera to finish before staging."
        return camera.state.let {
        recordingReadinessError(cameraStopUnconfirmed, it.connected, it.controlAvailable,
            it.busy || cameraArbiter?.inFlight == true, it.recording, it.scanning)
        }
    }

    private fun testLine(line: String) {
        val text = "${SystemClock.elapsedRealtime()} $line"
        cameraTestLines.addLast(text)
        while (cameraTestLines.size > 100) cameraTestLines.removeFirst()
        android.util.Log.i("CitiusCamTest", text)
    }

    /** Same service, mutex and reconciler as real sessions; no GPS gate is needed. */
    internal fun cameraTestCommand(command: String, argument: String = "", requestId: String = "") {
        if (requestId.isNotBlank() && !testRequestIds.add(requestId)) {
            testLine("duplicate request ignored: $requestId")
            return
        }
        while (testRequestIds.size > 200) testRequestIds.remove(testRequestIds.first())
        try {
            if (command == "status") {
                testLine(cameraTestStatus())
                cameraTestLog?.event("test", "status ${cameraTestStatus()}")
                return
            }
            check(session == null && autoEngine == null && pendingRunClose == null) {
                "End the active session before running camera tests"
            }
            if (cameraTestLog == null) {
                check(command !in listOf("end", "save")) { "No camera test is open" }
                if (!beginForeground()) {
                    testLine("Camera test could not start; see the foreground-service error above")
                    return
                }
                val root = java.io.File(getExternalFilesDir(null) ?: filesDir, "camera-tests")
                cameraTestLog = SessionLog.start(root, sessionMetadata() + ("track" to "camera-test"))
                val log = cameraTestLog!!
                activeInsta?.clock = { before, after, mediaTime, phase -> log.cameraClock(before, after, mediaTime, phase) }
                lastCameraTestPath = cameraTestLog!!.dir.absolutePath
                testEnding = false
                if (!camera.state.recording && !camera.state.busy) activeInsta?.configureTest(InstaCamera.TestOptions())
                cameraTestLog?.event("test", "opened; ${cameraTestProfile()}")
            }
            testLine("request=$requestId command=$command $argument")
            cameraTestLog?.event("test", "request=$requestId command=$command $argument")
            check(!testEnding || command in listOf("stop", "retry", "save", "note", "end")) { "Test is ending; wait for stop or save its logs" }
            when (command) {
                "open" -> Unit
                "start" -> {
                    check(cameraReadinessError() == null) { cameraReadinessError()!! }
                    check(camera.state.connected) { "Connect the camera first" }
                    arbiter().onCameraState(camera.state.busy, camera.state.recording, camera.state.controlAvailable)
                    arbiter().want(true)
                }
                "stop" -> {
                    check(camera.state.connected) { "Connect the camera first" }
                    arbiter().onCameraState(camera.state.busy, camera.state.recording, camera.state.controlAvailable)
                    if (arbiter().desired == false && arbiter().failed) arbiter().retry()
                    else arbiter().want(false)
                }
                "retry" -> testLine(if (arbiter().retry()) "Retry requested" else "No failed idle command to retry")
                "gopro" -> connectGoPro()
                "gopro-pull" -> {
                    val dest = cameraTestLog?.dir ?: lastCameraTestPath?.let { java.io.File(it) }
                        ?: java.io.File(getExternalFilesDir(null) ?: filesDir, "camera-tests/pull")
                    kotlin.concurrent.thread(name = "gopro-pull") {
                        val result = runCatching { goProWifi.pullLatestClip(dest) }
                        handler.post {
                            result.onSuccess { file ->
                                testLine("PULLED ${file.absolutePath} (${file.length()} bytes)")
                            }.onFailure { err ->
                                testLine("PULL FAILED: ${err.message}")
                            }
                        }
                    }
                }
                "gopro-scan" -> scanGoPro { devices ->
                    if (devices.isEmpty()) {
                        val line = "found 0 GoPro cameras"
                        testLine(line)
                        cameraTestLog?.event("test", line)
                    } else devices.forEach {
                        val line = "found gopro name=${it.name} address=${it.address} bonded=${it.bonded}"
                        testLine(line)
                        cameraTestLog?.event("test", line)
                    }
                }
                "gopro-ble" -> connectGoProBle(goProScanner.singleOrAddress(argument))
                "scan" -> selectInsta().scan { devices -> devices.forEach {
                    val line = "found name=${it.name} address=${it.address}"
                    testLine(line)
                    cameraTestLog?.event("test", line)
                } }
                "connect" -> selectInsta().connect(argument)
                "wifi" -> switchCameraToWifi()
                "ble" -> {
                    check(!camera.state.busy && !camera.state.recording) { "Stop before changing transport" }
                    check(!cameraStopUnconfirmed) { "Camera stop is unconfirmed" }
                    disconnectCamera()
                    testLine("Disconnected; scan and connect to use BLE")
                }
                "minimal", "production", "gps", "preview", "clocks", "poll", "no-poll" -> {
                    check(!camera.state.busy && !camera.state.recording && cameraArbiter?.inFlight != true) { "Stop before changing test options" }
                    check(camera === insta) { "These SDK options apply to Insta360" }
                    arbiter().want(null)
                    val options = insta.testOptions ?: InstaCamera.TestOptions(true, true, true, true)
                    insta.configureTest(when (command) {
                        "minimal" -> InstaCamera.TestOptions()
                        "production" -> null
                        "gps" -> options.copy(gps = argument != "off")
                        "preview" -> options.copy(preview = argument != "off")
                        "clocks" -> options.copy(clocks = argument != "off")
                        else -> options.copy(polling = command == "poll")
                    })
                }
                "note" -> cameraTestLog?.event("observation", argument)
                "end" -> {
                    if (!testEnding) {
                        testEnding = true
                        val log = cameraTestLog
                        handler.postDelayed({ if (cameraTestLog === log && testEnding) finishCameraTest(unconfirmed = true) }, 30_000)
                    }
                    if (camera.state.connected) arbiter().want(false)
                    maybeEndCameraTest()
                }
                "save" -> {
                    // Explicit escape hatch: files can close even with a dead camera.
                    if (camera.state.connected) arbiter().want(false)
                    finishCameraTest(unconfirmed = camera.state.linkLost || camera.state.captureUncertain || camera.state.recording || camera.state.busy || cameraArbiter?.inFlight == true)
                }
                else -> error("Unknown camera test command: $command")
            }
        } catch (error: Exception) {
            val line = "REJECTED $command: ${error.message}"
            testLine(line)
            cameraTestLog?.event("test", line)
            if (cameraTestLog == null) releaseIfIdle()
        }
        changed()
    }

    private fun cameraTestProfile() = if (camera === goPro) "HERO7 ${goPro.transport} status polling"
        else "Insta360 options=${insta.testOptions ?: "production"}"

    internal fun cameraTestStatus(): String {
        val s = camera.state
        return "connected=${s.connected} transport=${if (s.wifi) "WiFi" else "BLE"} link=${if (s.linkLost) "LOST" else "ok"} " +
            "recording=${if (s.linkLost || s.captureUncertain) "UNKNOWN (last=${s.recording})" else s.recording} busy=${s.busy}\n" +
            "desired=${cameraArbiter?.desired} inFlight=${cameraArbiter?.inFlight} failed=${cameraArbiter?.failed} stopUnconfirmed=$cameraStopUnconfirmed\n" +
            "${cameraTestProfile()}\n${s.status}\nlog=${lastCameraTestPath ?: "none"}"
    }

    private fun maybeEndCameraTest() {
        if (!testEnding || cameraTestLog == null) return
        val s = camera.state
        if (!s.busy && !s.linkLost && !s.captureUncertain && !s.recording && cameraArbiter?.inFlight != true)
            finishCameraTest(unconfirmed = false)
    }

    private fun finishCameraTest(unconfirmed: Boolean) {
        val log = cameraTestLog ?: return
        log.event("test", if (unconfirmed) "CAMERA STOP UNCONFIRMED; camera may still be recording" else "Test saved; camera idle")
        cameraStopUnconfirmed = cameraStopUnconfirmed || unconfirmed
        cameraTestLog = null
        insta.clock = null
        testEnding = false
        if (!unconfirmed) cameraArbiter?.want(null)
        if (activeInsta != null) {
            if (!camera.state.recording && !camera.state.busy) insta.configureTest(null)
            else restoreCameraOptionsAfterTest = true
        }
        log.close()
        testLine("SAVED ${log.dir.absolutePath}; cameraStopUnconfirmed=$cameraStopUnconfirmed")
        releaseIfIdle()
        changed()
    }

    internal fun arbiter(): CameraReconciler = cameraArbiter ?: CameraReconciler(
        schedule = { delayMs, task -> handler.postDelayed(task, delayMs) },
        issueStart = { settled ->
            (session ?: pendingRunClose)?.event("camera", "reconciler: start requested")
            try {
                camera.startRecording(afterAttempt = {
                    cameraAttemptSettled(settled)
                })
            } catch (error: IllegalStateException) {
                cameraAttemptSettled(settled)
            }
        },
        issueStop = { settled ->
            (session ?: pendingRunClose)?.event("camera", "reconciler: stop requested")
            try {
                camera.stopRecording {
                    cameraAttemptSettled(settled)
                }
            } catch (error: IllegalStateException) {
                cameraAttemptSettled(settled)
            }
        }
    ).also { cameraArbiter = it }

    private fun cameraAttemptSettled(settled: () -> Unit) {
        settled()
        // busy=false is published before the reconciler clears inFlight.
        // A subsequent unchanged poll need not publish another state, so all
        // close/recovery decisions must also run after command settlement.
        confirmCameraRecovery()
        maybeFinalizeRunLog()
        maybeEndCameraTest()
        changed()
    }

    private fun confirmCameraRecovery() {
        val state = camera.state
        if (cameraStopUnconfirmed && state.controlAvailable && !state.recording &&
            !state.busy && cameraArbiter?.inFlight != true) {
            cameraStopUnconfirmed = false
            cameraArbiter?.want(null)
            autoEngine?.breakContinuity()
            message("Camera reports idle; recording controls are available again.")
        }
    }

    private fun openAutoRun(event: AutoEvent.RecordingStarted) {
        val auto = autoSession ?: return
        val stem = auto.nextRunStem()
        val lapping = autoEngine?.course?.lapping == true
        val log = try {
            SessionLog.startRun(auto.dir, stem,
                sessionMetadata() + mapOf("run" to stem,
                    "mode" to if (lapping) "race" else "autocross"))
        } catch (error: Exception) {
            message("Cannot open run log: ${error.message}")
            endAutocross()
            return
        }
        autoRunIndex = event.runIndex
        autoRunStem = stem
        autoRecordingStartNanos = event.receivedNanos
        autoTimingStartUtc = null
        autoTimingStartNanos = 0L
        autoTimingFinishUtc = null
        session = log
        log.lapIndex = event.runIndex
        runUsesCamera = camera.state.connected
        activeInsta?.diagnostic?.let { log.cameraDiagnostic(it, "session_start", SystemClock.elapsedRealtimeNanos()) }
        sessionStartNanos = SystemClock.elapsedRealtimeNanos()
        log.event("autocross",
            if (lapping) "$stem recording started — lap ${event.runIndex} begins at Start/Finish"
            else "$stem recording started before timed run", event.receivedNanos)
        startPhoneCapture(log)
        if (!camera.state.connected) {
            log.event("camera", "No camera connected; run logged without video")
        } else {
            // Install the timing sink before issuing the start command so every
            // camera call is captured against this run's log.
            val sink = CameraTimingSink { action, before, after, failure, detail ->
                log.camera(action, before, after, failure, detail)
            }
            runTimingSink = sink
            camera.timing = sink
            activeInsta?.clock = { before, after, mediaTime, phase -> log.cameraClock(before, after, mediaTime, phase) }
            arbiter().onCameraState(camera.state.busy, camera.state.recording, camera.state.controlAvailable)
            arbiter().want(true)
        }
        startGnssClockFor(log)
        renderAuto()
    }

    internal fun stageNow() {
        val engine = autoEngine ?: return
        if (pendingRunClose != null || session != null) return
        cameraReadinessError()?.let {
            message("The session is still armed. $it")
            return
        }
        val fix = freshFix() ?: run { message("Connect GPS before staging a run."); return }
        val utc = GpsAccelTracker.utcSeconds(fix.utc) ?: return
        engine.stage(utc, SystemClock.elapsedRealtimeNanos())?.let {
            openAutoRun(it)
            session?.fix(fix)
        }
    }

    private fun onAutoEvent(event: AutoEvent) {
        when (event) {
            is AutoEvent.RecordingStarted -> Unit // handled eagerly in handleAutoGpsEvent
            is AutoEvent.TimingStarted -> {
                session?.lapTiming("start", event.runIndex, event.utcSeconds, event.receivedNanos)
                autoTimingStartUtc = event.utcSeconds
                autoTimingStartNanos = event.receivedNanos
                autoTimingFinishUtc = null // new lap/run clears the previous finish
                autoRunIndex = event.runIndex
                session?.let { it.lapIndex = event.runIndex }
                session?.event("autocross",
                    if (autoEngine?.course?.lapping == true)
                        "lap ${event.runIndex} timing start (GPS)" else "timing start (GPS)",
                    event.receivedNanos)
            }
            is AutoEvent.TimingFinished -> {
                session?.lapTiming("finish", event.runIndex, event.utcSeconds, event.receivedNanos, event.durationSeconds)
                autoTimingFinishUtc = event.utcSeconds
                if (event.durationSeconds > 0.0 &&
                    event.durationSeconds < (bestLapSeconds ?: Double.MAX_VALUE)) {
                    bestLapSeconds = event.durationSeconds
                }
                val lapping = autoEngine?.course?.lapping == true
                session?.event("autocross",
                    String.format(Locale.US, "%s %.3f s (GPS)",
                        if (lapping) "lap ${event.runIndex} finish" else "timing finish",
                        event.durationSeconds),
                    event.receivedNanos)
                lastAutoResult = String.format(Locale.US,
                    "%s %d: %.3f s (GPS timing, not official)",
                    if (lapping) "Lap" else "Run", event.runIndex, event.durationSeconds)
                if (lapping) commitAutoRun() // a completed lap commits its own row
            }
            is AutoEvent.RecordingStopped -> {
                session?.event("autocross", "recording stop at post-finish gate", event.receivedNanos)
                commitAutoRun()
                session?.let(::scheduleLogClose)
            }
        }
        renderAuto()
    }

    private fun commitAutoRun() {
        val auto = autoSession ?: return
        // The stem allocated when the run log opened — not derived from the
        // run index, so resumed/orphaned numbering can never mislabel a row.
        val stem = autoRunStem ?: "run-%03d".format(Locale.US, autoRunIndex)
        val status = if (autoTimingFinishUtc != null) "completed" else "aborted"
        val ok = runCatching {
            auto.commitRun(stem, RunRecord(
                autoRunIndex, stem, autoRecordingStartNanos,
                autoTimingStartUtc, autoTimingFinishUtc,
                if (autoTimingStartUtc != null && autoTimingFinishUtc != null)
                    autoTimingFinishUtc!! - autoTimingStartUtc!! else null,
                status))
        }.isSuccess
        if (ok) {
            autoRunsCommitted++
            session?.event("autocross",
                "${if (autoEngine?.course?.lapping == true) "lap" else "run"} $status",
                SystemClock.elapsedRealtimeNanos())
        } else {
            // Summary write failed: keep the run log itself, but do not claim a saved result.
            autoSummaryError = true
            session?.event("autocross", "WARNING: runs.csv write failed for $stem",
                SystemClock.elapsedRealtimeNanos())
        }
    }

    private fun scheduleLogClose(log: SessionLog) {
        pendingRunClose = log
        if (session === log) session = null
        finalization.begin(SystemClock.elapsedRealtimeNanos())
        finalizationTick?.let(handler::removeCallbacks)
        val tick = object : Runnable {
            override fun run() {
                if (pendingRunClose !== log) return
                maybeFinalizeRunLog()
                if (pendingRunClose === log) handler.postDelayed(this, 500)
            }
        }
        finalizationTick = tick
        handler.postDelayed(tick, 500)
        if (runUsesCamera) cameraArbiter?.want(false)
        if (runUsesCamera && camera.state.connected && (camera.state.recording || camera.state.busy)) {
            arbiter().want(false)
        }
        stopPhoneCapture()
        maybeFinalizeRunLog()
    }

    private fun maybeFinalizeRunLog() {
        val closing = pendingRunClose ?: return
        val state = camera.state
        val decision = finalization.decide(SystemClock.elapsedRealtimeNanos(),
            cameraAvailable = !runUsesCamera || state.controlAvailable,
            cameraRecording = runUsesCamera && state.recording, cameraBusy = runUsesCamera && state.busy,
            commandInFlight = runUsesCamera && cameraArbiter?.inFlight == true,
            phoneBusy = phoneCamera?.state?.let { it.recording || it.busy } == true)
        if (decision == RecordingFinalization.Decision.WAIT) return
        val unconfirmed = runUsesCamera && (!state.controlAvailable || state.recording ||
            state.busy || cameraArbiter?.inFlight == true)
        if (decision == RecordingFinalization.Decision.PHONE_UNCONFIRMED) {
            closing.event("recorder", "PHONE VIDEO UNCONFIRMED: 30 s finalization deadline; telemetry saved. " +
                "Unfinished phone videos excluded from sharing; staging blocked until phone camera settles.")
        }
        if (unconfirmed) {
            cameraStopUnconfirmed = true
            closing.event("recorder", "CAMERA STOP UNCONFIRMED: 30 s finalization deadline; telemetry saved. " +
                "Camera may still be recording. Reconnect or stop it physically.")
            // Preserve the armed session. GPS/manual staging waits for recovery;
            // only END SESSION disarms it.
        } else closing.event("recorder", "Finalization complete; external camera idle or unused")
        pendingRunClose = null
        runUsesCamera = false
        finalization.clear()
        finalizationTick?.let(handler::removeCallbacks)
        finalizationTick = null
        val sink = runTimingSink
        runTimingSink = null
        if (camera.timing === sink) {
            camera.timing = null
            insta.clock = null
        }
        gnssClock?.stop()
        gnssClock = null
        // Keep bounded Stop recovery alive independently of the now-saved files.
        if (!unconfirmed) cameraArbiter?.want(null)
        closing.close()
        releaseIfIdle()
        lastSavedSession = closing.dir.name
        autoEngine?.breakContinuity()
        renderLog()
        renderAuto()
        if (unconfirmed) message("Session saved and available to export. CAMERA STOP UNCONFIRMED; camera may still be recording.")
    }

    internal fun connectObd(device: BluetoothDevice) {
        if (Build.VERSION.SDK_INT >= 31 &&
            checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
            message("OBD needs Nearby devices permission.")
            return
        }
        disconnectObd()
        obdPids = emptyList()
        obdSamples.clear()
        obdUnavailable.clear()

        obdName = device.name ?: device.address
        val deviceName = obdName
        val coachingOnly = getSharedPreferences("obd", MODE_PRIVATE).getBoolean("coaching_pids", true)
        lateinit var client: Elm327Client
        client = Elm327Client(device, object : Elm327Client.Listener {
            override fun onStatus(status: String) {
                session?.event("obd", status)
                onMain { if (obdClient === client) setObdStatus("OBD-II / $status") }
            }

            override fun onConnected(info: ObdAdapterInfo) {
                session?.event("obd", "${info.adapter} | ${info.protocol} | PIDs " +
                    info.pids.joinToString(" ") { "%02X".format(it.pid) })
                onMain {
                    if (obdClient !== client) return@onMain
                    obdName = "$deviceName | ${info.adapter} | ${info.protocol}"
                    obdPids = info.pids.sortedWith(compareBy({ it.rate.ordinal }, { it.pid }))
                    changed()
                }
            }

            override fun onSample(sample: ObdSample) {
                session?.obd(sample)
                onMain {
                    if (obdClient !== client) return@onMain
                    obdSamples[sample.pid.pid] = sample
                }
            }

            override fun onPidUnavailable(pid: ObdPid, reason: String) {
                session?.event("obd", "PID %02X dropped: %s".format(pid.pid, reason))
                onMain {
                    if (obdClient !== client) return@onMain
                    obdUnavailable += pid.pid
                    changed()
                }
            }
        }, pidFilter = if (coachingOnly) { pid -> pid.pid in ObdPids.coaching } else null)
        obdClient = client
        changed()
        client.connect()
    }

    internal fun disconnectObd() {
        obdClient?.disconnect()
        obdClient = null
        obdName = ""
        setObdStatus("OBD-II / NOT CONNECTED")
    }

    private fun startGnssClockFor(log: SessionLog) {
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED) {
            attachGnssClock(log)
            return
        }
        log.event("clock", "no GNSS clock reference: location permission unavailable")
    }

    private fun attachGnssClock(log: SessionLog) {
        gnssClock?.stop()
        val ref = GnssClockReference(getSystemService(LocationManager::class.java)) { ns, utc, unc ->
            log.gnssClock(ns, utc, unc)
        }
        if (ref.start()) {
            gnssClock = ref
        } else {
            log.event("clock", "no GNSS clock reference: location provider disabled")
        }
    }

    private fun startPhoneCapture(log: SessionLog) {
        val cam = phoneCamera ?: return
        if (!phoneCamEnabled) return
        cam.start(log.videoFile)
    }

    private fun stopPhoneCapture() {
        if (phoneCamEnabled) phoneCamera?.stop()
    }

    internal fun switchCameraToWifi() {
        if (camera !== insta) {
            message(if (camera.state.wifi) "The HERO7 is already connected over Wi-Fi."
                else "The HERO7 connects over Bluetooth; Wi-Fi is only in the camera test utility after joining the camera network.")
            return
        }
        if (camera.state.recording || camera.state.captureUncertain || camera.state.busy) {
            message("Stop the camera before switching transport.")
            return
        }
        if (Build.VERSION.SDK_INT < 29) {
            message("WiFi transport needs Android 10 or newer")
            return
        }
        runCommand {
            insta.enableCameraWifi { ssid, pwd ->
                requestCameraNetwork(ssid, pwd)
            }
        }
    }

    private fun requestCameraNetwork(ssid: String, pwd: String) {
        if (Build.VERSION.SDK_INT < 29) return
        val specifier = WifiNetworkSpecifier.Builder().setSsid(ssid).apply {
            if (pwd.isNotEmpty()) setWpa2Passphrase(pwd)
        }.build()
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .setNetworkSpecifier(specifier)
            .build()
        val cm = getSystemService(ConnectivityManager::class.java)
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                onMain {
                    if (wifiCallback !== this) return@onMain
                    cm.bindProcessToNetwork(network)
                    runCommand { insta.connectOverWiFi(network.networkHandle) }
                }
            }
            override fun onUnavailable() {
                onMain { message("Could not join camera WiFi ($ssid)") }
            }
            override fun onLost(network: Network) {
                onMain {
                    if (wifiCallback === this) {
                        cm.bindProcessToNetwork(null)
                        insta.onWifiNetworkLost()
                    }
                }
            }
        }
        wifiCallback?.let { runCatching { cm.unregisterNetworkCallback(it) } }
        wifiCallback = callback
        cm.requestNetwork(request, callback)
    }

    internal fun releaseWifiJoin() {
        val cm = getSystemService(ConnectivityManager::class.java) ?: return
        runCatching { cm.bindProcessToNetwork(null) }
        wifiCallback?.let { runCatching { cm.unregisterNetworkCallback(it) } }
        wifiCallback = null
    }

    private fun selectCamera(target: RecordingCamera) {
        check(camera === target || session == null && pendingRunClose == null) { "Finish the current recording before changing cameras" }
        check(!camera.state.connected && !camera.state.busy && !camera.state.scanning && cameraArbiter?.inFlight != true) {
            "Disconnect the current camera or wait for its command to finish"
        }
        val recovery = getSharedPreferences("camera_recovery", MODE_PRIVATE)
        if (cameraStopUnconfirmed) {
            check((target === goPro) == recovery.getBoolean("gopro", false)) { "Reconnect the camera whose stop is unconfirmed" }
        }
        cameraArbiter?.want(null)
        camera = target
    }

    internal fun selectInsta(): InstaCamera {
        selectCamera(insta)
        return insta
    }

    internal fun scanGoPro(onFinished: (List<GoProDevice>) -> Unit) {
        selectCamera(goPro)
        goPro.scan({ done, failed -> goProScanner.scan(onFinished = done, onError = failed) }, onFinished)
    }

    internal fun connectGoProBle(address: String) {
        selectCamera(goPro)
        val recovery = getSharedPreferences("camera_recovery", MODE_PRIVATE)
        goPro.connect(
            if (cameraStopUnconfirmed) recovery.getString("gopro_id", null) else null,
            goProScanner.connectFactory(address)
        )
    }

    internal fun connectGoPro() {
        selectCamera(goPro)
        val recovery = getSharedPreferences("camera_recovery", MODE_PRIVATE)
        goPro.connect(if (cameraStopUnconfirmed) recovery.getString("gopro_id", null) else null)
    }

    internal fun disconnectCamera() {
        // Validate and release the SDK first. A rejected disconnect must leave
        // Android's working Wi-Fi route intact so Stop can still reach it.
        check(!cameraStopUnconfirmed) { "Camera stop is unconfirmed" }
        camera.disconnect()
        cameraArbiter?.want(null)
        releaseWifiJoin()
    }

    private fun cameraChanged(state: CameraState) {
        cameraArbiter?.onCameraState(state.busy, state.recording, state.controlAvailable)
        confirmCameraRecovery()
        (session ?: pendingRunClose)?.event("camera", "${state.name} | ${state.status}")
        maybeFinalizeRunLog()
        maybeEndCameraTest()
        if (restoreCameraOptionsAfterTest && !state.recording && !state.busy && !state.linkLost) {
            restoreCameraOptionsAfterTest = false
            insta.configureTest(null)
        }
        changed()
    }


    override fun onDestroy() {
        destroying = true
        listener = null
        handler.removeCallbacksAndMessages(null)
        // System teardown is best effort; normal Stop waits for camera settle.
        if (autoSession != null && session != null) runCatching { commitAutoRun() }
        runCatching { cameraArbiter?.want(false) }
        autoEngine = null
        autoSession = null
        gnssClock?.stop()
        gnssClock = null
        pendingRunClose?.close()
        pendingRunClose = null
        session?.close()
        session = null
        cameraTestLog?.event("test", "Service destroyed; camera state may be unconfirmed")
        cameraTestLog?.close()
        cameraTestLog = null
        goProScanner.stop()
        goPro.close()
        insta.close()
        phoneCamera?.close()
        releaseWifiJoin()
        disconnectGps()
        disconnectObd()
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }

    companion object {
        private const val CHANNEL = "recording"
        private const val NOTIFICATION_ID = 1
        private const val ACTION_STOP = "com.citius.STOP_SESSION"
    }
}
