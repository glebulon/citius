package com.citius

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.ClipData
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.location.LocationManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.Uri
import android.net.wifi.WifiNetworkSpecifier
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.view.Gravity
import android.view.TextureView
import android.view.View
import android.view.WindowManager
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.arashivision.inskmp.insble.data.BleDeviceCore
import java.io.File
import java.util.Locale
import kotlin.concurrent.thread

class MainActivity : Activity() {
    private val background = Color.rgb(17, 37, 35)
    private val panel = Color.rgb(28, 57, 53)
    private val cream = Color.rgb(247, 243, 227)
    private val muted = Color.rgb(168, 195, 184)
    private val accent = Color.rgb(232, 112, 69)
    private val good = Color.rgb(183, 232, 169)
    // Protanopia-safe state color: blue reads clearly where a red/green pair would not.
    private val blue = Color.rgb(96, 165, 250)
    private val handler = Handler(Looper.getMainLooper())
    private val oxanium by lazy { resources.getFont(R.font.oxanium) }

    private lateinit var camera: InstaCamera
    private var phoneCamera: PhoneCamera? = null
    private var phoneCamEnabled = false
    private var pendingPhoneCamPermission = false
    private var gpsClient: GpsClient? = null
    private var obdClient: Elm327Client? = null
    @Volatile private var session: SessionLog? = null
    private var gnssClock: GnssClockReference? = null
    private var sessionStartNanos = 0L
    private var lastSavedSession: String? = null
    private var gpsName = ""
    private var obdName = ""

    private var rateMeter = GpsRateMeter()
    private var lastFixNanos = 0L
    private var rejected = 0
    private var lastFix: GpsFix? = null
    private var mapReady = false
    private var obdPids: List<ObdPid> = emptyList()
    private val obdSamples = HashMap<Int, ObdSample>()
    private val obdUnavailable = HashSet<Int>()
    private var obdRenderPending = false
    private var pendingPermissionAction: (() -> Unit)? = null

    // Autocross
    private var autoEngine: AutocrossTiming? = null
    private var autoSession: AutocrossSession? = null
    private var autoSessionLabel: String? = null
    private var autoRunIndex = 0
    private var autoRunStem: String? = null
    private var autoRecordingStartNanos = 0L
    private var autoTimingStartUtc: Double? = null
    private var autoTimingStartNanos = 0L
    private var autoTimingFinishUtc: Double? = null
    private var lastAutoResult: String? = null
    private var autoRunsCommitted = 0
    private var autoSummaryError = false
    /** Fastest completed lap/run in the active session; drives the live delta. */
    private var bestLapSeconds: Double? = null
    private var pendingRunClose: SessionLog? = null
    private var runTimingSink: InstaCamera.TimingSink? = null
    private var cameraArbiter: CameraReconciler? = null
    private var mapPickTarget: Int = 0 // 0 = none, 1 = start, 2 = finish
    private val mapHiddenViews = mutableListOf<Pair<View, Int>>()
    private var startDraft = GateDraft()
    private var finishDraft = GateDraft()
    private var stagingDraft = GateDraft(width = "10")
    private var bufferDraft = "3.048"
    /** Track-day (true) vs autocross (false) for the open setup dialog. */
    private var setupLapping = false

    private class GateDraft(var point: GeoPoint? = null, var heading: String = "", var width: String = "10")

    private lateinit var mainPage: LinearLayout
    private lateinit var setupPage: LinearLayout
    private lateinit var map: WebView
    private lateinit var mapPickRow: LinearLayout
    private lateinit var mapPickLabel: TextView
    private lateinit var logButton: Button
    private lateinit var exportButton: Button
    private lateinit var sessionsButton: Button
    private lateinit var autocrossButton: Button
    private lateinit var stageButton: Button
    private lateinit var autoStatus: TextView
    private lateinit var autoPanel: LinearLayout
    private lateinit var autoTitle: TextView
    private lateinit var autoTimer: TextView
    private lateinit var autoDelta: TextView
    private lateinit var autoDetail: TextView
    private lateinit var logStatus: TextView
    private lateinit var equipStatus: TextView
    private lateinit var gpsButton: Button
    private lateinit var cameraButton: Button
    private lateinit var obdButton: Button
    private lateinit var phoneButton: Button
    private lateinit var gpsStatus: TextView
    private lateinit var coordinates: TextView
    private lateinit var gpsRate: TextView
    private lateinit var gpsQuality: TextView
    private lateinit var cameraStatus: TextView
    private lateinit var phoneStatus: TextView
    private lateinit var phonePreview: TextureView
    private lateinit var obdStatus: TextView
    private lateinit var obdValues: TextView

    private var lapTickActive = false
    /** Fast (20 Hz) updater for the live run clock while the engine is TIMING. */
    private val lapTicker = object : Runnable {
        override fun run() {
            val engine = autoEngine
            if (engine == null || engine.state != AutocrossTiming.State.TIMING ||
                autoTimingStartNanos == 0L) {
                lapTickActive = false
                return
            }
            val elapsedNs = SystemClock.elapsedRealtimeNanos() - autoTimingStartNanos
            autoTimer.text = formatLapTime(elapsedNs)
            val best = bestLapSeconds
            if (best == null) {
                autoDelta.text = ""
            } else {
                val delta = elapsedNs / 1e9 - best
                autoDelta.text = String.format(Locale.US, "%+.2f", delta)
                autoDelta.setTextColor(if (delta < 0.0) blue else accent)
            }
            handler.postDelayed(this, 50)
        }
    }

    private fun startLapTicker() {
        if (lapTickActive) return
        lapTickActive = true
        handler.post(lapTicker)
    }

    private fun formatLapTime(nanos: Long): String {
        val tenths = nanos / 100_000_000L
        return String.format(Locale.US, "%d:%02d.%d",
            tenths / 600, tenths / 10 % 60, tenths % 10)
    }

    private val tick = object : Runnable {
        override fun run() {
            if (gpsClient != null && lastFixNanos != 0L &&
                SystemClock.elapsedRealtimeNanos() - lastFixNanos > 2_000_000_000L) {
                gpsRate.text = "GPS STALE - no valid fix for 2 seconds"
                gpsRate.setTextColor(accent)
            }
            if (obdClient != null) renderObd()
            renderLog()
            if (autoEngine != null) renderAuto()
            if (::camera.isInitialized) updateCameraDiagnostics()
            renderEquipment()
            handler.postDelayed(this, 1000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        buildScreen()
        camera = InstaCamera(application, ::renderCamera)
        camera.diagnosticSink = { value, phase ->
            (session ?: pendingRunClose)?.cameraDiagnostic(value, phase)
        }
        camera.events = { line -> (session ?: pendingRunClose)?.event("camera", line) }
        camera.gpsProvider = {
            lastFix?.let { fix ->
                com.arashivision.sdk.camera.api.param.gps.GpsInfo(
                    fix.latitude, fix.longitude, fix.altitudeMeters ?: 0.0,
                    System.currentTimeMillis()
                )
            }
        }
        val phoneCam = PhoneCamera(application, ::renderPhoneCamera)
        phoneCam.timing = InstaCamera.TimingSink { action, before, after, failure, detail ->
            (session ?: pendingRunClose)?.camera(action, before, after, failure, detail)
        }
        phoneCam.events = { line -> (session ?: pendingRunClose)?.event("phonecam", line) }
        @Suppress("DEPRECATION")
        phoneCam.rotation = {
            if (Build.VERSION.SDK_INT >= 30) display?.rotation ?: android.view.Surface.ROTATION_0
            else windowManager.defaultDisplay.rotation
        }
        phoneCam.attach(phonePreview)
        phoneCamera = phoneCam
        if (getSharedPreferences("phonecam", MODE_PRIVATE).getBoolean("enabled", false) &&
            checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            enablePhoneCam()
        }
        renderCamera(camera.state)
        renderPhoneCamera(phoneCam.state)
        renderLog()
        renderAuto()
        handler.postDelayed(tick, 1000)
    }

    private fun buildScreen() {
        val root = android.widget.FrameLayout(this).apply {
            setBackgroundColor(this@MainActivity.background)
            setPadding(dp(16), dp(10), dp(16), dp(12))
            fitsSystemWindows = true
        }
        setContentView(root)
        mainPage = buildMainPage()
        root.addView(mainPage)
        setupPage = buildSetupPage()
        setupPage.visibility = View.GONE
        root.addView(setupPage)
    }

    private fun showSetup() {
        mainPage.visibility = View.GONE
        setupPage.visibility = View.VISIBLE
    }

    private fun showMain() {
        setupPage.visibility = View.GONE
        mainPage.visibility = View.VISIBLE
    }

    /** Sessions, tracks and race controls — the page seen while driving. */
    private fun buildMainPage(): LinearLayout {
        val page = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        // Top 2/3: controls in a scroller. Bottom 1/3: the map. Gate picking
        // hides the scroller so the map still gets the whole page then.
        val content = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        page.addView(ScrollView(this).apply { addView(content) },
            LinearLayout.LayoutParams(-1, 0, 2f))
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        content.addView(header, rowHeight(50))
        header.addView(label("Citius", 28, cream, true), LinearLayout.LayoutParams(0, -1, 1f))
        header.addView(actionButton("SETUP").apply {
            background = rounded(panel)
            setOnClickListener { showSetup() }
        }, LinearLayout.LayoutParams(dp(78), dp(42)).apply { rightMargin = dp(6) })
        exportButton = actionButton("EXPORT / EMAIL").apply {
            background = rounded(panel)
            setOnClickListener { exportClicked() }
        }
        header.addView(exportButton, LinearLayout.LayoutParams(dp(118), dp(42)).apply {
            rightMargin = dp(6)
        })
        logButton = actionButton("START LOG")
        logButton.setOnClickListener { if (session != null) stopLog() else startLog() }
        header.addView(logButton, LinearLayout.LayoutParams(dp(114), dp(42)))
        val statusRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        content.addView(statusRow, rowHeight(36))
        logStatus = label("", 11, muted)
        statusRow.addView(logStatus, LinearLayout.LayoutParams(0, -1, 1f))
        sessionsButton = actionButton("SESSIONS").apply {
            background = rounded(panel)
            setOnClickListener { sessionsClicked() }
        }
        statusRow.addView(sessionsButton, LinearLayout.LayoutParams(dp(108), dp(30)))
        val analyzeButton = actionButton("ANALYZE").apply {
            background = rounded(panel)
            setOnClickListener {
                startActivity(SectorAnalysisActivity.intent(this@MainActivity))
            }
        }
        statusRow.addView(analyzeButton, LinearLayout.LayoutParams(dp(84), dp(30)).apply {
            leftMargin = dp(6)
        })

        val autoRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        content.addView(autoRow, rowHeight(36))
        autoStatus = label("No session — tap START SESSION to pick a track", 11, muted)
        autoStatus.setOnClickListener {
            autoSession?.let { showRunResults(it.dir) }
        }
        autoRow.addView(autoStatus, LinearLayout.LayoutParams(0, -1, 1f))
        autocrossButton = actionButton("AUTOCROSS").apply {
            background = rounded(panel)
            setOnClickListener { if (autoEngine != null) confirmEndAutocross() else autocrossClicked() }
        }
        autoRow.addView(autocrossButton, LinearLayout.LayoutParams(dp(108), dp(30)))
        stageButton = actionButton("STAGE NOW").apply {
            visibility = View.GONE
            setOnClickListener { stageNow() }
        }
        autoRow.addView(stageButton, LinearLayout.LayoutParams(dp(100), dp(30)))

        // Session status window: session identity, the big READY/STAGED/run
        // clock, and a guidance/warning line. Visible only while armed.
        autoPanel = panelLayout()
        autoPanel.visibility = View.GONE
        content.addView(autoPanel, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
        autoTitle = label("", 12, accent, true)
        autoTimer = label("READY", 34, blue, true)
        autoDelta = label("", 20, muted, true)
        autoDetail = label("", 11, muted)
        autoPanel.addView(autoTitle, rowHeight(24))
        autoPanel.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.BOTTOM
            addView(autoTimer, LinearLayout.LayoutParams(0, -2, 1f))
            addView(autoDelta, LinearLayout.LayoutParams(-2, -2).apply { bottomMargin = dp(4) })
        }, LinearLayout.LayoutParams(-1, dp(56)))
        autoPanel.addView(autoDetail, rowHeight(22))

        // One-line equipment summary; tap opens the setup page for details.
        equipStatus = label("", 11, muted)
        equipStatus.setOnClickListener { showSetup() }
        content.addView(equipStatus, LinearLayout.LayoutParams(-1, dp(30)))

        // Direct child of the page (not the scroller) so it stays visible when
        // gate picking collapses the scroller and the map takes over.
        mapPickRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = rounded(panel)
            visibility = View.GONE
        }
        page.addView(mapPickRow, LinearLayout.LayoutParams(-1, dp(40)).apply { topMargin = dp(4) })
        mapPickLabel = label("", 12, cream)
        mapPickRow.addView(mapPickLabel, LinearLayout.LayoutParams(0, -1, 1f).apply { leftMargin = dp(10) })
        val useCenter = actionButton("SAVE")
        useCenter.setOnClickListener { useMapCenter() }
        mapPickRow.addView(useCenter, LinearLayout.LayoutParams(dp(100), dp(30)).apply { rightMargin = dp(6) })
        val cancelPick = actionButton("CANCEL").apply { background = rounded(panel) }
        cancelPick.setOnClickListener { cancelMapPick() }
        mapPickRow.addView(cancelPick, LinearLayout.LayoutParams(dp(76), dp(30)).apply { rightMargin = dp(8) })

        map = WebView(this).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = false
            settings.userAgentString = "${settings.userAgentString} Citius/0.1"
            webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView?, url: String?) {
                    mapReady = true
                    lastFix?.let(::showOnMap)
                    if (mapPickTarget != 0) configureMapPick()
                    if (autoEngine != null) updateMapCourse() else previewDraftCourse()
                }
            }
            loadUrl("file:///android_asset/map.html")
        }
        page.addView(map, LinearLayout.LayoutParams(-1, 0, 1f).apply { topMargin = dp(8) })
        return page
    }

    /** Equipment connections: GPS source, Insta360, phone camera, OBD adapter. */
    private fun buildSetupPage(): LinearLayout {
        val page = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        page.addView(header, rowHeight(50))
        header.addView(label("Setup", 24, cream, true), LinearLayout.LayoutParams(0, -1, 1f))
        header.addView(actionButton("DONE").apply { setOnClickListener { showMain() } },
            LinearLayout.LayoutParams(dp(90), dp(42)))

        val content = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        page.addView(ScrollView(this).apply { addView(content) },
            LinearLayout.LayoutParams(-1, 0, 1f))

        // GPS
        val gpsPanel = panelLayout()
        content.addView(gpsPanel, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(4) })
        val gpsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        gpsStatus = label("GPS / NOT CONNECTED", 12, muted)
        gpsRow.addView(gpsStatus, LinearLayout.LayoutParams(0, -1, 1f))
        gpsButton = actionButton("CONNECT GPS")
        gpsButton.setOnClickListener {
            if (gpsClient != null) disconnectGps()
            else withPermissions(connectPermissions()) { selectPairedDevice(true) }
        }
        gpsRow.addView(gpsButton, LinearLayout.LayoutParams(dp(128), dp(32)))
        coordinates = label(" --.------, --.------", 20, cream, true)
        gpsRate = label("Waiting for valid fixes and GPS timestamps", 12, muted)
        gpsQuality = label("FIX --  |  SAT --  |  HDOP --  |  REJECTED 0", 11, muted)
        gpsPanel.addView(gpsRow, rowHeight(40))
        gpsPanel.addView(coordinates, rowHeight(32))
        gpsPanel.addView(gpsRate, rowHeight(23))
        gpsPanel.addView(gpsQuality, rowHeight(22))

        // Insta360 camera
        val cameraPanel = panelLayout()
        content.addView(cameraPanel, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) })
        cameraStatus = label("", 12, muted)
        cameraStatus.setOnClickListener { showCameraDiagnostics() }
        val cameraRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        cameraRow.addView(cameraStatus, LinearLayout.LayoutParams(0, -1, 1f))
        cameraButton = actionButton("CONNECT CAMERA")
        cameraButton.setOnClickListener { cameraClicked() }
        cameraRow.addView(cameraButton, LinearLayout.LayoutParams(dp(150), dp(32)).apply {
            rightMargin = dp(6)
        })
        cameraRow.addView(actionButton("DIAG").apply { setOnClickListener { showCameraDiagnostics() } },
            LinearLayout.LayoutParams(dp(64), dp(32)))
        cameraPanel.addView(cameraRow, rowHeight(40))

        // Phone's built-in camera — records <stem>.mp4 next to each log
        val phonePanel = panelLayout()
        content.addView(phonePanel, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) })
        val phoneRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        phoneStatus = label("PHONE CAM / OFF", 12, muted)
        phoneRow.addView(phoneStatus, LinearLayout.LayoutParams(0, -1, 1f))
        phoneButton = actionButton("ENABLE")
        phoneButton.setOnClickListener {
            if (phoneCamEnabled) disablePhoneCam() else requestPhoneCamPermissions()
        }
        phoneRow.addView(phoneButton, LinearLayout.LayoutParams(dp(96), dp(32)))
        phonePanel.addView(phoneRow, rowHeight(40))
        phonePreview = TextureView(this)
        phonePreview.visibility = View.GONE
        phonePanel.addView(phonePreview, LinearLayout.LayoutParams(-1, dp(170)).apply {
            topMargin = dp(6)
        })

        // OBD-II
        val obdPanel = panelLayout()
        content.addView(obdPanel, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) })
        val obdRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        obdStatus = label("OBD-II / NOT CONNECTED", 11, muted)
        obdRow.addView(obdStatus, LinearLayout.LayoutParams(0, -1, 1f))
        obdButton = actionButton("CONNECT OBD")
        obdButton.setOnClickListener {
            if (obdClient != null) disconnectObd()
            else withPermissions(connectPermissions()) { selectPairedDevice(false) }
        }
        obdRow.addView(obdButton, LinearLayout.LayoutParams(dp(128), dp(32)))
        obdValues = label("No OBD data", 11, cream).apply {
            gravity = Gravity.TOP
        }
        obdPanel.addView(obdRow, rowHeight(40))
        obdPanel.addView(obdValues, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(4) })
        return page
    }

    private fun requestPhoneCamPermissions() {
        val needed = listOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)
            .filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (needed.isEmpty()) {
            enablePhoneCam()
        } else {
            pendingPhoneCamPermission = true
            requestPermissions(needed.toTypedArray(), PERMISSION_REQUEST)
        }
    }

    private fun enablePhoneCam() {
        phoneCamEnabled = true
        getSharedPreferences("phonecam", MODE_PRIVATE).edit().putBoolean("enabled", true).apply()
        phonePreview.visibility = View.VISIBLE
        phoneCamera?.enable()
    }

    private fun disablePhoneCam() {
        phoneCamEnabled = false
        getSharedPreferences("phonecam", MODE_PRIVATE).edit().putBoolean("enabled", false).apply()
        phoneCamera?.disable()
        phonePreview.visibility = View.GONE
        renderPhoneCamera(phoneCamera?.state ?: PhoneCameraState())
    }

    /** Starts phone video into this log's `<stem>.mp4`, if the phone cam is enabled. */
    private fun startPhoneCapture(log: SessionLog) {
        val cam = phoneCamera ?: return
        if (!phoneCamEnabled) return
        cam.start(log.videoFile)
    }

    private fun stopPhoneCapture() {
        if (phoneCamEnabled) phoneCamera?.stop()
    }

    private fun renderPhoneCamera(state: PhoneCameraState) {
        if (!::phoneStatus.isInitialized) return
        phoneStatus.text = "PHONE CAM / ${state.status}"
        phoneStatus.setTextColor(if (state.recording) accent else muted)
        phoneButton.text = if (state.enabled) "DISABLE" else "ENABLE"
        renderEquipment()
        maybeFinalizeRunLog()
    }

    /** The main page's one-line equipment summary; details live on the setup page. */
    private fun renderEquipment() {
        if (!::equipStatus.isInitialized || !::camera.isInitialized) return
        val gps = if (gpsClient != null) gpsName.ifEmpty { "GPS" } else "no GPS"
        val cam = when {
            camera.state.recording -> "${camera.state.name} REC"
            camera.state.connected -> camera.state.name
            else -> "no camera"
        }
        val phone = when {
            phoneCamera?.state?.recording == true -> "phone REC"
            phoneCamEnabled -> "phone cam ready"
            else -> null
        }
        val obd = if (obdClient != null) "OBD" else "no OBD"
        equipStatus.text = (listOf(gps, cam, obd) + listOfNotNull(phone)).joinToString("  |  ")
        equipStatus.setTextColor(
            if (camera.state.recording || phoneCamera?.state?.recording == true) accent else muted)
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (setupPage.visibility == View.VISIBLE) showMain() else super.onBackPressed()
    }

    // Logging session

    private fun startLog() {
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
        val opened = openSessionLog() ?: return
        camera.timing = InstaCamera.TimingSink(opened::camera)
        camera.clock = { before, after, mediaTime, phase -> opened.cameraClock(before, after, mediaTime, phase) }
        startGnssClockFor(opened)
        startPhoneCapture(opened)
        if (camera.state.connected && !camera.state.recording) {
            arbiter().onCameraState(camera.state.busy, camera.state.recording)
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
        camera.diagnostic?.let { log.cameraDiagnostic(it, "session_start", SystemClock.elapsedRealtimeNanos()) }
        sessionStartNanos = SystemClock.elapsedRealtimeNanos()
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        logButton.text = "STOP LOG"
        renderLog()
        return log
    }

    private fun stopLog() {
        if (autoEngine != null) {
            message("Autocross controls this run. Tap END SESSION to finish the session.")
            return
        }
        val log = session ?: return
        session = null
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        logButton.text = "START LOG"
        pendingRunClose = log
        if (camera.state.connected && (camera.state.recording || camera.state.busy)) {
            arbiter().want(false) // queued behind any in-flight command
        }
        stopPhoneCapture()
        maybeFinalizeRunLog()
        renderLog()
    }

    private fun sessionMetadata(): Map<String, String> = mapOf(
        "app" to "Citius ${packageManager.getPackageInfo(packageName, 0).versionName}",
        "phone" to "${Build.MANUFACTURER} ${Build.MODEL}",
        "android" to Build.VERSION.RELEASE,
        "gps" to gpsName.ifEmpty { "not connected" },
        "obd" to obdName.ifEmpty { "not connected" },
        "camera" to camera.state.name.ifEmpty { "not connected" },
        "phone_camera" to if (phoneCamEnabled) "phone built-in camera" else "not used"
    )

    private fun renderLog() {
        val saved = LogFileProvider.sessionsRoot(this).listFiles { it.isDirectory }?.size ?: 0
        sessionsButton.text = "SESSIONS ($saved)"
        val log = session
        if (log != null) {
            val seconds = (SystemClock.elapsedRealtimeNanos() - sessionStartNanos) / 1_000_000_000L
            logStatus.text = String.format(Locale.US, "LOGGING %d:%02d:%02d  |  %s (.fit + .csv)%s",
                seconds / 3600, seconds / 60 % 60, seconds % 60, log.dir.name,
                log.error?.let { "  |  $it" } ?: "")
            logStatus.setTextColor(accent)
        } else {
            logStatus.text = lastSavedSession?.let {
                "Saved $it (.fit + .csv) — tap EXPORT / EMAIL to share"
            } ?: "Not logging. START LOG records VIRB .fit + .csv with camera start/stop."
            logStatus.setTextColor(muted)
        }
    }

    private fun exportClicked() {
        if (autoEngine != null) {
            message("End the session before exporting it.")
            return
        }
        if (pendingRunClose != null) {
            message("A previous log is still finalizing; wait for the camera to settle.")
            return
        }
        if (session != null) {
            message("Stop the current log first so the .fit and .csv files are finalized.")
            return
        }
        val sessions = SessionStore.list(LogFileProvider.sessionsRoot(this))
            .filter { it.hasData }
            .map { it.dir }
        if (sessions.isEmpty()) {
            message("No recorded sessions yet. Tap START LOG and STOP LOG to record a session first.")
            return
        }
        val preferred = lastSavedSession?.let { name -> sessions.firstOrNull { it.name == name } } ?: sessions.first()
        showExportOptions(preferred, sessions)
    }

    private fun sessionsClicked() {
        val active = session?.dir ?: autoSession?.dir ?: pendingRunClose?.dir
        val sessions = SessionStore.list(LogFileProvider.sessionsRoot(this))
            .filter { it.dir != active }
        if (sessions.isEmpty()) {
            message(
                if (session != null) "Only the active session exists; stop logging to manage it."
                else "No stored sessions yet. Tap START LOG and STOP LOG to record one."
            )
            return
        }
        val checked = BooleanArray(sessions.size)
        sessions.indexOfFirst { it.name == lastSavedSession }
            .takeIf { it >= 0 }
            ?.let { checked[it] = true }
        showSessionManager(sessions, checked)
    }

    private fun showSessionManager(sessions: List<SessionStore.Info>, checked: BooleanArray) {
        val items = sessions.map {
            "${it.name}   ${SessionStore.formatSize(it.sizeBytes)}" +
                if (it.hasData) "" else "  (incomplete)"
        }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Stored sessions (${sessions.size})")
            .setMultiChoiceItems(items, checked) { _, which, isChecked -> checked[which] = isChecked }
            .setPositiveButton("EXPORT") { _, _ -> exportSelected(sessions, checked) }
            .setNeutralButton("DELETE") { _, _ -> deleteSelected(sessions, checked) }
            .setNegativeButton("CLOSE", null)
            .show()
    }

    private fun exportSelected(sessions: List<SessionStore.Info>, checked: BooleanArray) {
        val chosen = sessions.filterIndexed { i, s -> checked[i] && s.hasData }
        when {
            chosen.size == 1 -> showExportOptions(chosen[0].dir, sessions.map { it.dir })
            chosen.size > 1 -> shareSessionsZipped(chosen)
            checked.any() -> message("Selected sessions have no .fit or .csv files yet.")
            else -> {
                val all = sessions.filter { it.hasData }
                if (all.isEmpty()) {
                    message("No completed sessions to export.")
                } else {
                    AlertDialog.Builder(this)
                        .setMessage("Export all ${all.size} stored sessions as one .zip per session?")
                        .setPositiveButton("EXPORT ALL") { _, _ ->
                            shareSessionsZipped(all)
                        }
                        .setNegativeButton("Cancel") { _, _ -> showSessionManager(sessions, checked) }
                        .show()
                }
            }
        }
    }

    private fun deleteSelected(sessions: List<SessionStore.Info>, checked: BooleanArray) {
        val chosen = sessions.filterIndexed { i, _ -> checked[i] }
        if (chosen.isEmpty()) {
            message("Check the sessions to delete first.")
            showSessionManager(sessions, checked)
            return
        }
        confirmDelete(
            chosen.map { it.dir },
            onCancel = { showSessionManager(sessions, checked) },
            onDeleted = {
                val remaining = SessionStore.list(LogFileProvider.sessionsRoot(this))
                    .filter { it.dir != session?.dir }
                if (remaining.isEmpty()) message("All sessions deleted.")
                else showSessionManager(remaining, BooleanArray(remaining.size))
            }
        )
    }

    private fun confirmDelete(dirs: List<File>, onCancel: () -> Unit = {}, onDeleted: () -> Unit = {}) {
        val names = dirs.take(10).joinToString("\n") { it.name } +
            if (dirs.size > 10) "\n…and ${dirs.size - 10} more" else ""
        AlertDialog.Builder(this)
            .setTitle("Delete ${dirs.size} session${if (dirs.size == 1) "" else "s"}?")
            .setMessage("This permanently removes:\n$names")
            .setPositiveButton("DELETE") { _, _ ->
                deleteSessions(dirs)
                onDeleted()
            }
            .setNegativeButton("Cancel") { _, _ -> onCancel() }
            .show()
    }

    private fun deleteSessions(dirs: List<File>) {
        val root = LogFileProvider.sessionsRoot(this)
        val failed = dirs.count { !SessionStore.delete(root, it) }
        if (dirs.any { it.name == lastSavedSession }) lastSavedSession = null
        renderLog()
        if (failed > 0) message("Could not delete $failed session${if (failed == 1) "" else "s"}.")
    }

    private fun showExportOptions(dir: File, allSessions: List<File>) {
        val csv = File(dir, "${dir.name}.csv")
        val actions = mutableListOf<Pair<String, () -> Unit>>()
        val info = SessionStore.info(dir)
        if (info.isAutocross) {
            val runCsvs = info.shareable.filter { it.name.endsWith(".csv") }
            if (runCsvs.isNotEmpty()) {
                actions += "Share session CSVs (.ZIP, ${runCsvs.size} files)" to {
                    shareSessionZip(dir, runCsvs, suffix = "csv", emailOnly = false, title = info.title)
                }
            }
            if (info.runs != null) {
                actions += "View run results" to { showRunResults(dir) }
            }
            info.runFiles.filter { it.name.endsWith(".csv") }.forEach { runCsv ->
                val stem = runCsv.name.removeSuffix(".csv")
                val clock = info.clockFiles.firstOrNull { it.name == "$stem-clock.csv" }
                actions += "Share $stem (.ZIP)" to {
                    shareSessionZip(dir, listOfNotNull(runCsv, clock), suffix = stem, emailOnly = false, title = info.title)
                }
            }
        }
        if (csv.isFile) {
            // The unified CSV carries every channel plus the clock references
            // the PC overlay needs to sync video; clock.csv rides along as the
            // human-readable copy of those probe rows.
            val files = listOfNotNull(csv, File(dir, "clock.csv").takeIf { it.isFile })
            actions += "Share session CSV + clock (.ZIP)" to {
                shareSessionZip(dir, files, suffix = "csv", emailOnly = false, title = info.title)
            }
        }
        if (info.videos.isNotEmpty()) {
            actions += "Share phone video (${info.videos.size} .MP4)" to {
                shareSessionVideos(dir, info.videos)
            }
        }
        if (info.auxFiles.isNotEmpty()) {
            actions += "Share diagnostic logs (.ZIP, ${info.auxFiles.size} files)" to {
                shareSessionZip(dir, info.auxFiles, suffix = "diagnostics", emailOnly = false, title = info.title)
            }
        }
        val everything = sessionZipFiles(dir)
        if (everything.isNotEmpty()) {
            actions += "Email session + debug logs (.ZIP, ${everything.size} files)" to {
                shareSessionZip(dir, everything, suffix = null, emailOnly = true, title = info.title)
            }
        }
        if (info.isAutocross || csv.isFile) {
            actions += "Analyze sectors" to {
                startActivity(SectorAnalysisActivity.intent(this, dir.name))
            }
        }
        actions += "Rename session..." to {
            val input = EditText(this).apply {
                hint = "Session name"
                setText(info.title ?: "")
                setTextColor(Color.BLACK); setBackgroundColor(Color.WHITE); setPadding(24, 12, 24, 12)
            }
            AlertDialog.Builder(this)
                .setTitle("Rename ${dir.name}")
                .setView(input)
                .setPositiveButton("SAVE") { _, _ ->
                    val file = if (info.isAutocross) File(dir, AutocrossSession.COURSE_FILE)
                        else info.csv?.let { File(dir, it.nameWithoutExtension + ".txt") }
                    if (file == null) { message("No metadata file to name."); return@setPositiveButton }
                    val kept = if (file.isFile) file.readLines()
                        .filter { !it.startsWith("name=") } else emptyList()
                    file.writeText((listOf("name=" + input.text.toString().trim().replace('\n', ' ')) +
                        kept).joinToString("\n") + "\n")
                    showExportOptions(dir, allSessions)
                }
                .setNegativeButton("Cancel", null)
                .show()
        }
        actions += "Delete this session" to {
            confirmDelete(listOf(dir), onCancel = { showExportOptions(dir, allSessions) })
        }
        if (allSessions.size > 1) {
            actions += "Choose another session (${allSessions.size} available)..." to {
                val names = allSessions.map { SessionStore.info(it).displayName }.toTypedArray()
                AlertDialog.Builder(this)
                    .setTitle("Select session to export")
                    .setItems(names) { _, idx -> showExportOptions(allSessions[idx], allSessions) }
                    .setNegativeButton("Cancel", null)
                    .show()
            }
        }
        AlertDialog.Builder(this)
            .setTitle("Export session ${info.displayName}")
            .setItems(actions.map { it.first }.toTypedArray()) { _, idx -> actions[idx].second() }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showRunResults(dir: File) {
        val records = AutocrossSession.load(dir).runRecords()
        val lapping = AutocrossSession.loadCourse(dir)?.lapping == true
        val noun = if (lapping) "Lap" else "Run"
        if (records.isEmpty()) {
            AlertDialog.Builder(this).setTitle("${noun}s in ${dir.name}")
                .setMessage("No ${noun.lowercase()}s recorded.").setPositiveButton("OK", null).show()
            return
        }
        fun invalidSet() = File(dir, "invalid.txt").takeIf { it.isFile }
            ?.readLines()?.map { it.trim() }?.filter { it.isNotEmpty() }?.toMutableSet()
            ?: mutableSetOf()
        fun show() {
            val invalid = invalidSet()
            AlertDialog.Builder(this)
                .setTitle("${noun}s in ${dir.name} — tap to mark invalid/valid")
                .setItems(records.map { r ->
                    "$noun ${r.index}: " +
                        (r.durationSeconds?.let { String.format(Locale.US, "%.3f s", it) } ?: "--") +
                        "  ${r.status}" + (if ((if (lapping) r.index.toString() else r.stem) in invalid)
                            "  (invalid)" else "")
                }.toTypedArray()) { _, i ->
                    val set = invalidSet()
                    val key = if (lapping) records[i].index.toString() else records[i].stem
                    if (!set.remove(key)) set += key
                    File(dir, "invalid.txt").writeText(set.sorted().joinToString("\n") + "\n")
                    show()
                }
                .setPositiveButton("OK", null)
                .setNeutralButton("SECTORS") { _, _ ->
                    startActivity(SectorAnalysisActivity.intent(this, dir.name))
                }
                .show()
        }
        show()
    }

    private data class ShareItem(val uri: Uri, val display: String)

    private class ZipSpec(val dirName: String, val display: String, val files: List<File>)

    /**
     * A session folder's packable files: everything except videos (too large to
     * duplicate into a staged zip) and previously staged archives.
     */
    private fun sessionZipFiles(dir: File): List<File> =
        (dir.listFiles { f -> f.isFile && !SessionExport.excludedFromZip(f.name) }
            ?: emptyArray()).sortedBy { it.name }

    /** Zips [files] from session [dir] and shares the archive as `<label>[-suffix].zip`. */
    private fun shareSessionZip(
        dir: File,
        files: List<File>,
        suffix: String?,
        emailOnly: Boolean,
        title: String? = null
    ) {
        val label = SessionExport.sessionLabel(dir.name, title)
        zipAndShare(
            listOf(ZipSpec(dir.name, SessionExport.zipName(label, suffix), files)),
            emailOnly
        )
    }

    /** One `<session>.zip` per session — the only multi-session export, so shared names never collide. */
    private fun shareSessionsZipped(sessions: List<SessionStore.Info>) {
        zipAndShare(
            sessions.map {
                ZipSpec(it.dir.name,
                    SessionExport.zipName(SessionExport.sessionLabel(it.dir.name, it.title)),
                    sessionZipFiles(it.dir))
            },
            emailOnly = false
        )
    }

    /**
     * Phone-camera videos export directly (no zip copy) but carry the session
     * name in their display name so `run-001.mp4` from two sessions stays distinct.
     */
    private fun shareSessionVideos(dir: File, videos: List<File>) {
        sendShare(
            videos.filter { it.isFile }.map {
                ShareItem(
                    LogFileProvider.uriForFile(this, dir.name, it.name, "${dir.name}-${it.name}"),
                    "${dir.name}-${it.name}"
                )
            },
            emailOnly = false
        )
    }

    /** Builds each [ZipSpec]'s archive on a worker thread, then opens the share sheet. */
    private fun zipAndShare(specs: List<ZipSpec>, emailOnly: Boolean) {
        val valid = specs.map { spec ->
            ZipSpec(spec.dirName, spec.display,
                spec.files.filter { it.isFile && !SessionExport.excludedFromZip(it.name) })
        }.filter { it.files.isNotEmpty() }
        if (valid.isEmpty()) {
            message("Nothing to export.")
            return
        }
        val staging = LogFileProvider.exportStagingDir(this).apply { mkdirs() }
        val cutoff = System.currentTimeMillis() - ZIP_STALE_MS
        staging.listFiles { f ->
            f.isFile && f.name.endsWith(".zip") && f.lastModified() < cutoff
        }?.forEach { it.delete() }
        val fileCount = valid.sumOf { it.files.size }
        message("Packing $fileCount files into ${valid.size} .zip${if (valid.size == 1) "" else "s"}…")
        Thread {
            val items = try {
                valid.map { spec ->
                    val out = File(staging, "${System.currentTimeMillis()}-${spec.display}")
                    SessionExport.zip(spec.dirName, spec.files, out)
                    ShareItem(LogFileProvider.uriForZip(this, out.name, spec.display), spec.display)
                }
            } catch (error: Exception) {
                runOnUiThread {
                    if (!isFinishing) message("Could not build the zip: ${error.message}")
                }
                return@Thread
            }
            runOnUiThread { if (!isFinishing) sendShare(items, emailOnly) }
        }.start()
    }

    private fun sendShare(items: List<ShareItem>, emailOnly: Boolean) {
        if (items.isEmpty()) return
        val uris = ArrayList(items.map { it.uri })
        val subject = if (items.size == 1) {
            "Citius telemetry log ${items[0].display.removeSuffix(".zip")}"
        } else {
            "Citius telemetry logs (${items.size} files)"
        }
        val intent = if (uris.size == 1) {
            Intent(Intent.ACTION_SEND).apply {
                type = exportMime(items[0].display)
                putExtra(Intent.EXTRA_STREAM, uris[0])
            }
        } else {
            Intent(Intent.ACTION_SEND_MULTIPLE).apply {
                type = if (items.all { it.display.endsWith(".zip") }) "application/zip" else "*/*"
                putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
            }
        }
        intent.putExtra(Intent.EXTRA_SUBJECT, subject)
        intent.putExtra(
            Intent.EXTRA_TEXT,
            "Attached Citius telemetry files: ${items.joinToString(", ") { it.display }}."
        )
        if (emailOnly) {
            intent.putExtra(Intent.EXTRA_EMAIL, emptyArray<String>())
        }
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        val clip = ClipData.newRawUri(items[0].display, uris[0])
        for (i in 1 until uris.size) clip.addItem(ClipData.Item(uris[i]))
        intent.clipData = clip
        try {
            startActivity(Intent.createChooser(intent, if (emailOnly) "Email logs" else "Export logs"))
        } catch (error: Exception) {
            message("Could not open share sheet: ${error.message}")
        }
    }

    private fun exportMime(display: String) = when {
        display.endsWith(".zip") -> "application/zip"
        display.endsWith(".mp4") -> "video/mp4"
        display.endsWith(".csv") -> "text/csv"
        else -> "application/octet-stream"
    }

    // GPS

    private fun connectGps(device: BluetoothDevice) {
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
                runOnUiThread { if (gpsClient === client) gpsStatus.text = "GPS / $status" }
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
        gpsButton.text = "DISCONNECT GPS"
        client.connect()
    }

    private fun connectInternalGps() {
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
                runOnUiThread { if (gpsClient === client) gpsStatus.text = "GPS / $status" }
            },
            { event -> handleGpsEvent(client, event) })
        gpsClient = client
        gpsButton.text = "DISCONNECT GPS"
        client.connect()
    }

    private fun handleGpsEvent(client: GpsClient, event: NmeaEvent) {
        // Always serialized on the main thread: engine decisions and run-log
        // writes happen here so the fix that opens a run is logged after the
        // run log exists, and the fix that stops it lands before close. The
        // autoEngine check belongs here too so arm/end races cannot drop a
        // fix or write into the wrong log.
        runOnUiThread {
            if (gpsClient !== client) return@runOnUiThread
            if (autoEngine != null) {
                handleAutoGpsEvent(event)
            } else {
                val log = session
                if (event is NmeaEvent.Fix) log?.fix(event.value)
                if (event is NmeaEvent.Quality) log?.quality(event)
            }
            showNmea(event)
        }
    }

    private fun handleAutoGpsEvent(event: NmeaEvent) {
        val engine = autoEngine ?: return
        if (event is NmeaEvent.Fix) {
            if (pendingRunClose != null) return // wait for camera finalization before the next run
            val deferred = ArrayList<AutoEvent>()
            for (e in engine.feed(event.value)) {
                if (e is AutoEvent.RecordingStarted) openAutoRun(e) else deferred += e
            }
            session?.fix(event.value)
            deferred.forEach(::onAutoEvent)
        }
        if (event is NmeaEvent.Quality) session?.quality(event)
    }

    private fun showNmea(event: NmeaEvent) {
        when (event) {
            is NmeaEvent.Fix -> {
                val fix = event.value
                lastFix = fix
                lastFixNanos = fix.receivedNanos
                coordinates.text = String.format(Locale.US, "%.6f, %.6f", fix.latitude, fix.longitude)
                val rate = rateMeter.add(fix)
                gpsRate.text = when {
                    rate == null -> "Measuring GPS sample rate..."
                    rate.timestampHz == null -> String.format(Locale.US,
                        "RMC %.1f Hz | GPS time lacks sub-second precision", rate.messagesHz)
                    else -> String.format(Locale.US, "RMC %.1f Hz | unique GPS time %.1f Hz%s",
                        rate.messagesHz, rate.timestampHz, if (rate.verified10Hz) " | 10 Hz VERIFIED" else "")
                }
                gpsRate.setTextColor(if (rate?.verified10Hz == true) good else muted)
                showOnMap(fix)
            }
            is NmeaEvent.Quality -> gpsQuality.text = "FIX ${event.fixType}  |  SAT ${event.satellites ?: "--"}" +
                "  |  HDOP ${event.hdop ?: "--"}  |  REJECTED $rejected"
            is NmeaEvent.Invalid -> {
                rejected++
                session?.event("gps",
                    "nmea rejected: ${event.reason}" + (event.raw?.let { " | $it" } ?: ""))
                gpsStatus.text = "GPS / ${event.reason}"
            }
        }
    }

    private fun showOnMap(fix: GpsFix) {
        if (mapReady) map.evaluateJavascript("addGpsFix(${fix.latitude},${fix.longitude})", null)
    }

    private fun disconnectGps() {
        gpsClient?.disconnect()
        gpsClient = null
        gpsName = ""
        if (::gpsButton.isInitialized) {
            gpsButton.text = "CONNECT GPS"
            gpsStatus.text = "GPS / NOT CONNECTED"
        }
    }

    // Autocross

    private fun autocrossClicked() {
        if (session != null || pendingRunClose != null) {
            message("Stop the current manual log before starting a session.")
            return
        }
        if (camera.state.connected && (camera.state.recording || camera.state.busy)) {
            message("The camera is already recording or busy; a session cannot take control of it.")
            return
        }
        showTrackPicker()
    }

    /** Session start = pick a named track or create a new one (RaceChrono flow). */
    private fun showTrackPicker() {
        val all = TrackStore.list(filesDir)
        val fix = lastFix
        // RaceChrono-style suggestion: nearest track first, with distance.
        val tracks = fix?.let {
            all.sortedBy { t ->
                SectorAnalysis.meters(GeoPoint(it.latitude, it.longitude), t.course.start.center)
            }
        } ?: all
        val items = tracks.map { t ->
            fix?.let {
                String.format(Locale.US, "%s  (%.1f km to start)", t.name,
                    SectorAnalysis.meters(GeoPoint(it.latitude, it.longitude),
                        t.course.start.center) / 1000)
            } ?: t.name
        }.toTypedArray() + "Resume session..." + "New track day..." + "New autocross course..."
        AlertDialog.Builder(this)
            .setTitle(if (tracks.isEmpty()) "No saved tracks — create one" else "Select track")
            .setItems(items) { _, index ->
                when {
                    index == tracks.size -> showResumePicker()
                    index == tracks.size + 1 || index == tracks.size + 2 -> {
                        loadCourseDrafts()
                        showAutoSetup(lapping = index == tracks.size + 1)
                    }
                    else -> armFromTrack(tracks[index])
                }
            }
            .setNeutralButton("DELETE TRACK...") { _, _ -> showDeleteTrack(tracks) }
            .setNegativeButton("Cancel", null)
            .show()
    }

    /** Stored autocross sessions the driver can reopen to add more runs. */
    private fun showResumePicker() {
        val autos = SessionStore.list(LogFileProvider.sessionsRoot(this)).filter { it.isAutocross }
        if (autos.isEmpty()) {
            message("No stored sessions to resume.")
            return
        }
        val items = autos.map { info ->
            val runs = runCatching { AutocrossSession.load(info.dir).runRecords().size }
                .getOrDefault(0)
            "${info.displayName} — $runs run${if (runs == 1) "" else "s"}"
        }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Resume which session?")
            .setItems(items) { _, index -> resumeAutocross(autos[index]) }
            .setNegativeButton("Cancel", null)
            .show()
    }

    /**
     * Reopens a stored autocross session so its next runs land in the same
     * folder. The course comes from the session's own course.txt — no track
     * selection needed — and run numbering continues after the highest stem
     * already on disk.
     */
    private fun resumeAutocross(info: SessionStore.Info) {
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
        val auto = AutocrossSession.load(info.dir)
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
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        updateMapCourse()
        renderAuto()
        freshFix()?.let { handleAutoGpsEvent(NmeaEvent.Fix(it)) }
        message("Resumed ${info.displayName} — ${autoRunsCommitted} " +
            "${if (course.lapping) "lap" else "run"}${if (autoRunsCommitted == 1) "" else "s"} on " +
            "file, course loaded from the session. " +
            if (course.lapping) "Cross Start/Finish to continue lapping, or tap START STINT to " +
                "open a new stint." else "Enter staging or tap STAGE NOW to start the next run.")
    }

    private fun showDeleteTrack(tracks: List<TrackStore.Track>) {
        if (tracks.isEmpty()) { message("No saved tracks to delete."); return }
        AlertDialog.Builder(this)
            .setTitle("Delete which track?")
            .setItems(tracks.map { it.name }.toTypedArray()) { _, index ->
                val track = tracks[index]
                AlertDialog.Builder(this)
                    .setMessage("Delete saved track '${track.name}'? Recorded sessions keep their own course copy.")
                    .setPositiveButton("DELETE") { _, _ -> TrackStore.delete(track) }
                    .setNegativeButton("Cancel", null)
                    .show()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun armFromTrack(track: TrackStore.Track) {
        // A lapping course has only the Start/Finish gate, so the staged
        // autocross flow cannot work on it — only real start+finish tracks get
        // the session-type choice.
        if (track.course.lapping) {
            armTrack(track, track.course)
            return
        }
        AlertDialog.Builder(this)
            .setTitle("'${track.name}' — session type")
            .setItems(arrayOf(
                "Track day — hot laps at Start/Finish",
                "Autocross — staging, start and finish gates")) { _, which ->
                armTrack(track, track.course.copy(
                    lapping = which == 0,
                    staging = if (which == 0) null else track.course.staging))
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun armTrack(track: TrackStore.Track, course: Course) {
        if (!beginAutoSession(course, "track '${track.name}'", track.name)) return
        lastFix?.let { fix ->
            val d = SectorAnalysis.meters(
                GeoPoint(fix.latitude, fix.longitude), track.course.start.center)
            if (d > 500) message(String.format(Locale.US,
                "Note: '%s' start is %.1f km away — is this the right track?", track.name, d / 1000))
        }
    }

    private fun loadCourseDrafts() {
        val p = getSharedPreferences("autocross", MODE_PRIVATE)
        fun coord(key: String): Double? =
            runCatching { p.getString(key, null)?.toDoubleOrNull() }.getOrNull()
                ?: runCatching { if (p.contains(key)) p.getFloat(key, 0f).toDouble() else null }.getOrNull()

        fun point(latKey: String, lonKey: String): GeoPoint? {
            val lat = coord(latKey) ?: return null
            val lon = coord(lonKey) ?: return null
            return runCatching { GeoPoint(lat, lon) }.getOrNull()
        }
        startDraft = GateDraft(point("start_lat", "start_lon"),
            p.getString("start_heading", "")!!, p.getString("start_width", "10")!!)
        finishDraft = GateDraft(point("finish_lat", "finish_lon"),
            p.getString("finish_heading", "")!!, p.getString("finish_width", "10")!!)
        stagingDraft = GateDraft(width = p.getString("staging_width", "10")!!)
        bufferDraft = p.getString("buffer", "3.048")!!
    }

    private fun saveCourseDrafts() {
        getSharedPreferences("autocross", MODE_PRIVATE).edit().apply {
            fun put(draft: GateDraft, prefix: String) {
                draft.point?.let {
                    putString("${prefix}_lat", it.latitude.toString())
                    putString("${prefix}_lon", it.longitude.toString())
                }
                putString("${prefix}_heading", draft.heading)
                putString("${prefix}_width", draft.width)
            }
            put(startDraft, "start")
            put(finishDraft, "finish")
            put(stagingDraft, "staging")
            putString("buffer", bufferDraft)
            apply()
        }
    }

    private fun freshFix(): GpsFix? {
        val fix = lastFix
        if (fix == null || SystemClock.elapsedRealtimeNanos() - lastFixNanos > 2_000_000_000L) return null
        return fix
    }

    private val setupEdits = HashMap<String, EditText>()

    private fun gateEditor(title: String, draft: GateDraft, target: Int): LinearLayout {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(panel)
            setPadding(dp(10), dp(6), dp(10), dp(8))
        }
        box.addView(label("$title — point: " + (draft.point?.let {
            String.format(Locale.US, "%.6f, %.6f", it.latitude, it.longitude)
        } ?: "not set"), 12, cream, true), rowHeight(26))
        val posRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        box.addView(posRow, rowHeight(36))
        val useGps = actionButton("USE GPS POSITION")
        useGps.setOnClickListener {
            val fix = freshFix()
            if (fix == null) message("No GPS fix newer than 2 seconds; connect GPS or use the map.")
            else {
                draft.point = GeoPoint(fix.latitude, fix.longitude)
                captureDraftsFrom()
                showAutoSetup(setupLapping)
            }
        }
        val useMap = actionButton("SET ON MAP").apply { background = rounded(panel) }
        useMap.setOnClickListener {
            captureDraftsFrom()
            startMapPick(target)
        }
        posRow.addView(useGps, LinearLayout.LayoutParams(0, dp(30), 1f).apply { rightMargin = dp(6) })
        posRow.addView(useMap, LinearLayout.LayoutParams(0, dp(30), 1f))
        val fieldRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        box.addView(fieldRow, rowHeight(40))
        val direction = actionButton(if (draft.heading.isBlank()) "SET TRAVEL DIRECTION ON MAP" else "EDIT DIRECTION / WIDTH ON MAP")
        direction.setOnClickListener { captureDraftsFrom(); startMapPick(target) }
        if (target != 3) fieldRow.addView(direction, LinearLayout.LayoutParams(-1, dp(34)))
        val widthRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        box.addView(widthRow, rowHeight(40))
        widthRow.addView(label("Gate width (m)", 11, muted), LinearLayout.LayoutParams(0, -1, 1.4f))
        val widthEdit = EditText(this).apply {
            setText(draft.width)
            setupEdits["width$target"] = this
            setTextColor(cream); textSize = 12f
        }
        widthRow.addView(widthEdit, LinearLayout.LayoutParams(0, -1, 1f))
        return box
    }

    private var setupDialog: AlertDialog? = null
    private var bufferEdit: EditText? = null

    /** Reads the open setup dialog's text fields back into the drafts. */
    private fun captureDraftsFrom() {
        setupEdits["heading1"]?.text?.toString()?.trim()?.let { startDraft.heading = it }
        setupEdits["width1"]?.text?.toString()?.trim()?.let { startDraft.width = it }
        setupEdits["heading2"]?.text?.toString()?.trim()?.let { finishDraft.heading = it }
        setupEdits["width2"]?.text?.toString()?.trim()?.let { finishDraft.width = it }
        bufferEdit?.text?.toString()?.trim()?.let { bufferDraft = it }
    }

    private fun showAutoSetup(lapping: Boolean = false) {
        setupLapping = lapping
        setupDialog?.dismiss()
        setupEdits.clear()
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(6), dp(12), dp(6))
        }
        content.addView(label(
            if (lapping)
                "Set the Start/Finish gate on the map. Rotate the map so you drive toward the " +
                    "arrow, then adjust the line width. Each crossing ends the current lap and " +
                    "starts the next; recording runs until END SESSION."
            else
                "Set each gate on the map. Rotate the map so you drive toward the arrow, then " +
                    "adjust the line width. Entering staging starts telemetry and camera recording; " +
                    "only crossing START begins the timer. Recording stops after the finish buffer.",
            11, muted), LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })
        content.addView(gateEditor(if (lapping) "START/FINISH GATE" else "START GATE",
            startDraft, 1),
            LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })
        if (!lapping) {
            content.addView(gateEditor("FINISH GATE", finishDraft, 2),
                LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })
            val bufferRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            content.addView(bufferRow, rowHeight(40))
            bufferRow.addView(label("After finish (m)", 11, muted), LinearLayout.LayoutParams(0, -1, 1.4f))
            bufferEdit = EditText(this).apply {
                setText(bufferDraft)
                setTextColor(cream); textSize = 12f
            }
            bufferRow.addView(bufferEdit, LinearLayout.LayoutParams(0, -1, 1f))
        }
        setupDialog = AlertDialog.Builder(this)
            .setTitle(if (lapping) "New track day course" else "New autocross course")
            .setView(ScrollView(this).apply { addView(content) })
            .setPositiveButton("START SESSION", null)
            .setNeutralButton("SAVE TRACK", null)
            .setNegativeButton("Cancel", null)
            .show()
        // Kept open on invalid input so the user can fix entries.
        setupDialog?.getButton(AlertDialog.BUTTON_POSITIVE)
            ?.setOnClickListener { armFromDrafts() }
        setupDialog?.getButton(AlertDialog.BUTTON_NEUTRAL)
            ?.setOnClickListener { saveTrackFromDrafts() }
        previewDraftCourse()
    }

    /** The course the setup drafts currently describe, or null while incomplete/invalid. */
    private fun draftCourse(): Course? {
        fun heading(text: String) = text.toDoubleOrNull()?.let { ((it % 360.0) + 360.0) % 360.0 }
        return try {
            val start = TimingLine(startDraft.point ?: return null, heading(startDraft.heading) ?: return null,
                startDraft.width.toDoubleOrNull() ?: return null)
            if (setupLapping) {
                return Course(start, start, 3.048, lapping = true)
            }
            val finish = TimingLine(finishDraft.point ?: return null, heading(finishDraft.heading) ?: return null,
                finishDraft.width.toDoubleOrNull() ?: return null)
            Course(start, finish, bufferDraft.toDoubleOrNull() ?: return null,
                null, stagingDraft.width.toDoubleOrNull() ?: return null)
        } catch (e: IllegalArgumentException) {
            null
        }
    }

    /** Draws the draft gates on the map as soon as they are complete enough to review. */
    private fun previewDraftCourse() {
        if (autoEngine == null) showCourseOnMap(draftCourse())
    }

    /** Validates the setup drafts and builds a [Course], or null after showing the error. */
    private fun courseFromDrafts(): Course? {
        captureDraftsFrom()
        fun parseHeading(text: String) = text.toDoubleOrNull()?.let { ((it % 360.0) + 360.0) % 360.0 }
        val start = startDraft
        val finish = finishDraft
        val startHeading = parseHeading(start.heading)
        val finishHeading = parseHeading(finish.heading)
        val startWidth = start.width.toDoubleOrNull()
        val finishWidth = finish.width.toDoubleOrNull()
        val buffer = bufferDraft.toDoubleOrNull()
        when {
            start.point == null -> {
                message(if (setupLapping) "Set the Start/Finish gate position first."
                    else "Set both the start and finish gate positions first.")
                return null
            }
            !setupLapping && finish.point == null -> {
                message("Set both the start and finish gate positions first.")
                return null
            }
            startHeading == null || (!setupLapping && finishHeading == null) -> {
                message(if (setupLapping) "Set the Start/Finish travel direction on the map."
                    else "Set the travel direction for both gates on the map.")
                return null
            }
            startWidth == null || startWidth !in 0.1..1000.0 ||
                (!setupLapping && (finishWidth == null || finishWidth !in 0.1..1000.0)) -> {
                message("Gate width must be between 0.1 and 1000 meters.")
                return null
            }
            !setupLapping && (buffer == null || buffer <= 0.0 || buffer > 100.0) -> {
                message("Record buffer must be between 0 and 100 meters (10 ft = 3.048).")
                return null
            }
        }
        if (setupLapping) {
            val line = TimingLine(start.point!!, startHeading!!, startWidth!!)
            return try {
                Course(line, line, 3.048, lapping = true)
            } catch (error: IllegalArgumentException) {
                message(error.message ?: "Invalid course")
                null
            }
        }
        val stagingRadius = stagingDraft.width.toDoubleOrNull()?.takeIf { it in 1.0..100.0 } ?: 10.0
        // Staging is always derived: the whole circle sits behind the pre-start
        // buffer gate, so a staged car must cross START forward before FINISH.
        val staging = run {
            val rad = Math.toRadians(startHeading!!)
            val back = buffer!! + stagingRadius + 2.0
            GeoPoint(
                start.point!!.latitude - Math.cos(rad) * back / 111320.0,
                start.point!!.longitude - Math.sin(rad) * back /
                    (111320.0 * Math.cos(Math.toRadians(start.point!!.latitude)))
            )
        }
        return try {
            Course(
                TimingLine(start.point!!, startHeading!!, startWidth!!),
                TimingLine(finish.point!!, finishHeading!!, finishWidth!!),
                buffer!!, staging, stagingRadius
            )
        } catch (error: IllegalArgumentException) {
            message(error.message ?: "Invalid course")
            null
        }
    }

    private fun armFromDrafts() {
        // Re-check exclusivity: state may have changed while the dialog was open.
        if (autoEngine != null || session != null || pendingRunClose != null) {
            message("A log or session is already active.")
            setupDialog?.dismiss()
            return
        }
        if (camera.state.connected && (camera.state.recording || camera.state.busy)) {
            message("The camera is already recording or busy; a session cannot take control of it.")
            return
        }
        val course = courseFromDrafts() ?: return
        if (beginAutoSession(course, "a custom course", null)) promptSaveTrack(course)
    }

    /** SAVE TRACK in the setup dialog: name the course without starting a session. */
    private fun saveTrackFromDrafts() {
        val course = courseFromDrafts() ?: return
        setupDialog?.dismiss()
        promptSaveTrack(course)
    }

    /** Creates the autocross session folder and arms the timing engine. */
    private fun beginAutoSession(course: Course, description: String, trackName: String?): Boolean {
        val root = LogFileProvider.sessionsRoot(this)
        val metadata = if (trackName == null) sessionMetadata()
            else sessionMetadata() + ("track" to trackName)
        val auto = try {
            AutocrossSession.create(root, metadata, course)
        } catch (error: Exception) {
            message("Cannot create the session: ${error.message}")
            return false
        }
        setupDialog?.dismiss()
        saveCourseDrafts()
        autoSession = auto
        autoSessionLabel = auto.dir.name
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
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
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

    /** Offer to store a freshly-created course as a reusable named track. */
    private fun promptSaveTrack(course: Course) {
        val input = EditText(this).apply {
            hint = "Track name (e.g. Devens Lot)"
            setTextColor(Color.BLACK)
            setBackgroundColor(Color.WHITE)
            setPadding(24, 12, 24, 12)
        }
        AlertDialog.Builder(this)
            .setTitle("Save this track?")
            .setMessage("Name it once and reuse it for future sessions without re-placing gates.")
            .setView(input)
            .setPositiveButton("SAVE") { _, _ ->
                val saved = TrackStore.save(filesDir, input.text.toString(), course)
                message("Track saved as '${saved.name}'. Pick it on the next START SESSION.")
            }
            .setNegativeButton("Skip", null)
            .show()
    }

    private fun confirmEndAutocross() {
        AlertDialog.Builder(this)
            .setTitle("End session?")
            .setMessage("The current run or lap (if any) is saved with its data so far and the session stops arming.")
            .setPositiveButton("END SESSION") { _, _ -> endAutocross() }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun endAutocross() {
        val runLog = session
        if (runLog != null && autoSession != null) commitAutoRun()
        if (runLog != null) scheduleLogClose(runLog)
        autoEngine = null
        lastSavedSession = autoSession?.dir?.name
        autoSession = null
        autoSessionLabel = null
        autoRunStem = null
        bestLapSeconds = null
        if (session == null) window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        updateMapCourse()
        renderLog()
        renderAuto()
    }

    private fun arbiter(): CameraReconciler = cameraArbiter ?: CameraReconciler(
        issueStart = { settled ->
            (session ?: pendingRunClose)?.event("camera", "reconciler: start requested")
            try {
                camera.startRecording(afterAttempt = {
                    settled()
                    maybeFinalizeRunLog()
                })
            } catch (error: IllegalStateException) {
                settled()
            }
        },
        issueStop = { settled ->
            (session ?: pendingRunClose)?.event("camera", "reconciler: stop requested")
            try {
                camera.stopRecording {
                    settled()
                    maybeFinalizeRunLog()
                }
            } catch (error: IllegalStateException) {
                settled()
            }
        }
    ).also { cameraArbiter = it }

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
        camera.diagnostic?.let { log.cameraDiagnostic(it, "session_start", SystemClock.elapsedRealtimeNanos()) }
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
            val sink = InstaCamera.TimingSink { action, before, after, failure, detail ->
                log.camera(action, before, after, failure, detail)
            }
            runTimingSink = sink
            camera.timing = sink
            camera.clock = { before, after, mediaTime, phase -> log.cameraClock(before, after, mediaTime, phase) }
            arbiter().onCameraState(camera.state.busy, camera.state.recording)
            arbiter().want(true)
        }
        startGnssClockFor(log)
        renderAuto()
    }

    private fun stageNow() {
        val engine = autoEngine ?: return
        if (pendingRunClose != null || session != null) return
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

    /** Moves [log] to pending-close and stops the camera; closes once fully settled. */
    private fun scheduleLogClose(log: SessionLog) {
        pendingRunClose = log
        if (session === log) session = null
        if (camera.state.connected && (camera.state.recording || camera.state.busy)) {
            arbiter().want(false)
        }
        stopPhoneCapture()
        maybeFinalizeRunLog()
    }

    /**
     * Closes the pending log once the camera has fully settled — no in-flight
     * command, not recording, not busy — then releases camera control and
     * rearms the engine. A failed stop leaves [pendingRunClose] in place so
     * the next run cannot arm on a still-recording camera.
     */
    private fun maybeFinalizeRunLog() {
        val closing = pendingRunClose ?: return
        if (cameraArbiter?.inFlight == true) return
        if (camera.state.connected && (camera.state.recording || camera.state.busy)) return
        if (phoneCamera?.state?.let { it.recording || it.busy } == true) return
        pendingRunClose = null
        val sink = runTimingSink
        runTimingSink = null
        if (camera.timing === sink) {
            camera.timing = null
            camera.clock = null
        }
        gnssClock?.stop()
        gnssClock = null
        cameraArbiter?.want(null) // release control; must not stop a future manual recording
        closing.close()
        lastSavedSession = closing.dir.name
        autoEngine?.breakContinuity()
        renderLog()
        renderAuto()
    }

    private fun updateMapCourse() = showCourseOnMap(autoEngine?.course)

    private fun showCourseOnMap(course: Course?) {
        if (!mapReady) return
        if (course == null) {
            map.evaluateJavascript("clearCourse()", null)
            return
        }
        map.evaluateJavascript(
            "setCourse(${course.start.center.latitude},${course.start.center.longitude}," +
                "${course.start.headingDeg},${course.start.widthMeters}," +
                "${course.finish.center.latitude},${course.finish.center.longitude}," +
                "${course.finish.headingDeg},${course.finish.widthMeters},${course.bufferMeters});" +
                (course.staging?.let {
                    "setStaging(${it.latitude},${it.longitude},${course.stagingRadiusMeters})"
                } ?: "setStaging(null,null,0)"),
            null)
    }

    private fun startMapPick(target: Int) {
        mapPickTarget = target
        mapPickLabel.text = if (target == 3) "Place staging before START" else
            "${if (target == 1) "START" else "FINISH"}: rotate map to drive UP"
        mapPickRow.visibility = View.VISIBLE
        setupDialog?.dismiss()
        val root = map.parent as LinearLayout
        if (mapHiddenViews.isEmpty()) for (index in 0 until root.childCount) {
            val child = root.getChildAt(index)
            if (child !== map && child !== mapPickRow) {
                mapHiddenViews += child to child.visibility
                child.visibility = View.GONE
            }
        }
        if (mapReady) configureMapPick()
    }

    private fun configureMapPick() {
        val draft = if (mapPickTarget == 1) startDraft else finishDraft
        val point = draft.point
        map.evaluateJavascript("editGate(${point?.latitude ?: "null"},${point?.longitude ?: "null"}," +
            "${draft.heading.toDoubleOrNull() ?: 0.0},${draft.width.toDoubleOrNull() ?: 10.0},false,$mapPickTarget)", null)
    }

    private fun cancelMapPick() {
        mapPickTarget = 0
        mapPickRow.visibility = View.GONE
        mapHiddenViews.forEach { (view, visibility) -> view.visibility = visibility }
        mapHiddenViews.clear()
        if (mapReady) map.evaluateJavascript("setPlacement(false)", null)
        showAutoSetup(setupLapping)
    }

    private fun useMapCenter() {
        val target = mapPickTarget
        if (target == 0) return
        map.evaluateJavascript("gateSelection()") { value ->
            val parts = value?.removeSurrounding("\"")?.split(",")
            val selection = runCatching {
                require(parts?.size == 4)
                val draft = if (target == 1) startDraft else finishDraft
                draft.point = GeoPoint(parts!![0].toDouble(), parts[1].toDouble())
                draft.heading = parts[2]
                draft.width = parts[3]
            }
            if (selection.isFailure) { message("Could not read the map selection."); return@evaluateJavascript }
            // The map owns these values now; discard the dismissed dialog's stale fields.
            setupEdits.clear()
            bufferEdit = null
            cancelMapPick()
        }
    }

    private fun renderAuto() {
        val engine = autoEngine
        stageButton.visibility = if (engine != null) View.VISIBLE else View.GONE
        stageButton.isEnabled = engine?.state == AutocrossTiming.State.ARMED && pendingRunClose == null
        autoPanel.visibility = if (engine != null) View.VISIBLE else View.GONE
        if (engine == null) {
            autocrossButton.text = "START SESSION"
            autoStatus.text = lastAutoResult ?: "No session — START SESSION to pick a track"
            autoStatus.setTextColor(muted)
            return
        }
        autocrossButton.text = "END SESSION"
        val lapping = engine.course.lapping
        stageButton.text = if (lapping) "START STINT" else "STAGE NOW"
        autoTitle.text = "● SESSION ACTIVE — ${autoSessionLabel ?: autoSession?.dir?.name ?: ""}"
        autoStatus.text = "${autoRunsCommitted} " +
            (if (lapping) "lap" else "run") + (if (autoRunsCommitted == 1) "" else "s") +
            " recorded — tap for results"
        autoStatus.setTextColor(muted)
        val state = engine.state
        val phase = when {
            pendingRunClose != null -> "Finalizing — the next run arms when the camera settles"
            state == AutocrossTiming.State.ARMED ->
                if (lapping) "Cross Start/Finish to start lap 1 — or tap START STINT to open recording"
                else "Enter staging or tap STAGE NOW to start recording"
            state == AutocrossTiming.State.RECORDING_PRE_START ->
                if (lapping) "Recording — lap 1 starts at Start/Finish"
                else "Recording — the timer starts when you cross START"
            state == AutocrossTiming.State.TIMING ->
                if (lapping) "Lap $autoRunIndex in progress — cross Start/Finish to complete it"
                else "Run $autoRunIndex in progress — cross FINISH to stop the clock"
            else -> "Recording stops after the finish buffer"
        }
        val warnings = buildList {
            if (!camera.state.connected) add("no camera")
            if ((state == AutocrossTiming.State.RECORDING_PRE_START ||
                 (lapping && state == AutocrossTiming.State.TIMING)) && camera.state.connected) {
                add(if (camera.state.recording) "CAMERA RECORDING" else "CAMERA STARTING")
            }
            if (cameraArbiter?.failed == true) add("CAMERA FAILED - tap camera status to retry")
            if (autoSummaryError) add("runs.csv write failed")
        }
        autoDetail.text = phase +
            (warnings.takeIf { it.isNotEmpty() }?.joinToString("") { "  |  $it" } ?: "") +
            (lastAutoResult?.let { "  |  $it" } ?: "")
        autoDetail.setTextColor(if (warnings.isEmpty()) muted else accent)
        when {
            pendingRunClose != null -> {
                autoTimer.text = "FINALIZING…"
                autoTimer.setTextColor(cream)
            }
            state == AutocrossTiming.State.ARMED -> {
                autoTimer.text = "READY"
                autoTimer.setTextColor(blue)
            }
            state == AutocrossTiming.State.RECORDING_PRE_START -> {
                autoTimer.text = if (lapping) "RECORDING" else "STAGED"
                autoTimer.setTextColor(accent)
            }
            state == AutocrossTiming.State.TIMING -> {
                autoTimer.text = formatLapTime(
                    SystemClock.elapsedRealtimeNanos() - autoTimingStartNanos)
                autoTimer.setTextColor(cream)
                startLapTicker()
            }
            else -> {
                autoTimer.text = (if (lapping) "LAP " else "RUN ") + autoRunIndex + " DONE"
                autoTimer.setTextColor(blue)
            }
        }
        if (state != AutocrossTiming.State.TIMING) autoDelta.text = ""
    }

    // Camera

    private var cameraDiagnosticsDialog: AlertDialog? = null
    private var cameraDiagnosticsText: TextView? = null
    private var diagnosticCheckButton: Button? = null
    private var diagnosticSetButton: Button? = null
    private var diagnosticWifiButton: Button? = null
    private var wifiCallback: ConnectivityManager.NetworkCallback? = null
    private var wifiAutoRequested = false

    private fun showCameraDiagnostics() {
        cameraDiagnosticsDialog?.dismiss()
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(10), dp(16), dp(10))
        }
        cameraDiagnosticsText = TextView(this).apply { textSize = 13f }
        box.addView(cameraDiagnosticsText, LinearLayout.LayoutParams(-1, -2))
        fun action(title: String, block: () -> Unit): Button {
            val button = actionButton(title).apply { setOnClickListener { runCommand(block); updateCameraDiagnostics() } }
            box.addView(button,
                LinearLayout.LayoutParams(-1, dp(44)).apply { topMargin = dp(8) })
            return button
        }
        diagnosticCheckButton = action("CHECK CLOCK NOW") { camera.checkClock() }
        diagnosticSetButton = action("SET CAMERA TO PHONE TIME") { camera.synchronizeClock() }
        diagnosticWifiButton = action("USE WIFI TRANSPORT") { switchCameraToWifi() }
        if (cameraArbiter?.failed == true) action("RETRY CAMERA COMMAND") { cameraArbiter?.retry() }
        cameraDiagnosticsDialog = AlertDialog.Builder(this)
            .setTitle("Camera time diagnostics")
            .setView(ScrollView(this).apply { addView(box) })
            .setPositiveButton("CLOSE", null).show()
        cameraDiagnosticsDialog?.setOnDismissListener { cameraDiagnosticsText = null }
        val ticker = object : Runnable {
            override fun run() {
                if (cameraDiagnosticsText == null) return
                updateCameraDiagnostics()
                box.postDelayed(this, 1000)
            }
        }
        box.postDelayed(ticker, 1000)
        updateCameraDiagnostics()
        // Read-only clock probes are safe mid-capture; the auto-check stays
        // off while recording so opening this dialog never disturbs a run.
        if (camera.state.connected && !camera.state.busy && !camera.state.recording) {
            runCommand { camera.checkClock() }
        }
    }

    private fun updateCameraDiagnostics() {
        val target = cameraDiagnosticsText ?: return
        val state = camera.state
        diagnosticCheckButton?.isEnabled = state.connected && !state.busy
        diagnosticSetButton?.isEnabled = state.connected && !state.busy && !state.recording && session == null && pendingRunClose == null
        diagnosticWifiButton?.isEnabled = state.connected && !state.busy && !state.wifi
        val value = camera.diagnostic
        target.text = buildString {
            append("Camera: ${if (state.connected) "${state.name} (${if (state.wifi) "WiFi" else "BLE"})" else "not connected"}")
            if (state.recording) append("  REC")
            if (state.busy) append("  ·  ${state.status}…")
            append("\nSync: ${state.clockStatus}\n")
            if (value != null) {
                val age = (SystemClock.elapsedRealtimeNanos() - value.midpointNs) / 1e9
                append(String.format(Locale.US, "Last check: %.0f s ago — %s, rtt %.0f ms",
                    age, value.status, value.rttMs))
                value.ratePpm?.let { append(String.format(Locale.US, ", %+.0f ppm", it)) }
                value.uncertaintyMs?.let { append(String.format(Locale.US, ", ±%.1f ms", it)) }
                append("\n")
            }
            val checks = camera.diagnostics.size
            if (checks > 0) {
                append("Checks: $checks probes · ${camera.diagnostics.count { it.status == "measured" }} measured\n")
            }
            if (camera.optionReads.isNotEmpty()) {
                append("Clock options: ${camera.optionReads.size} reads\n")
            }
            append("\nEvery probe and option read is written to the session's event/clock logs; share them via EXPORT → diagnostic logs. Setting time is available only while idle.")
        }
    }

    /**
     * BLE bootstrap → camera AP credentials → join the AP (system shows the
     * one-time approval sheet) → bind our process to that network → SDK WiFi
     * device takes over the command channel.
     */
    private fun switchCameraToWifi() {
        if (Build.VERSION.SDK_INT < 29) {
            message("WiFi transport needs Android 10 or newer")
            return
        }
        runCommand {
            camera.enableCameraWifi { ssid, pwd ->
                requestCameraNetwork(ssid, pwd)
            }
        }
    }

    private fun requestCameraNetwork(ssid: String, pwd: String) {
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
                cm.bindProcessToNetwork(network)
                runCommand { camera.connectOverWiFi(network.networkHandle) }
            }
            override fun onUnavailable() {
                runOnUiThread { message("Could not join camera WiFi ($ssid)") }
            }
            override fun onLost(network: Network) {
                cm.bindProcessToNetwork(null)
            }
        }
        wifiCallback?.let { runCatching { cm.unregisterNetworkCallback(it) } }
        wifiCallback = callback
        cm.requestNetwork(request, callback)
    }

    private fun releaseWifiJoin() {
        val cm = getSystemService(ConnectivityManager::class.java) ?: return
        runCatching { cm.bindProcessToNetwork(null) }
        wifiCallback?.let { runCatching { cm.unregisterNetworkCallback(it) } }
        wifiCallback = null
    }

    private fun cameraClicked() {
        val state = camera.state
        when {
            state.connected -> {
                releaseWifiJoin()
                runCommand { camera.disconnect() }
            }
            state.scanning || state.busy -> Unit
            else -> withPermissions(scanPermissions()) {
                if (bluetoothAdapter() != null) runCommand { camera.scan(::chooseCamera) }
            }
        }
    }

    private fun chooseCamera(devices: List<BleDeviceCore>) {
        if (devices.isEmpty()) {
            message("No Insta360 camera found. Turn the camera on and keep it nearby" +
                if (Build.VERSION.SDK_INT < 31) "; Android 9-11 also needs Location turned on." else ".")
            return
        }
        val names = devices.map { "${it.name ?: "Unknown camera"}\n${it.address}" }.toTypedArray()
        AlertDialog.Builder(this).setTitle("Select Insta360 camera")
            .setItems(names) { _, index -> runCommand { camera.connect(devices[index].address) } }
            .setNegativeButton("Cancel", null).show()
    }

    private fun renderCamera(state: CameraState) {
        cameraButton.text = when {
            state.connected -> "DISCONNECT CAMERA"
            state.scanning -> "SCANNING..."
            else -> "CONNECT CAMERA"
        }
        val prefix = if (state.connected) "${state.name} | ${if (state.recording) "REC" else "IDLE"} | " else ""
        cameraStatus.text = "CAMERA / $prefix${state.status}" +
            if (state.connected) " | ${state.clockStatus}" else ""
        cameraStatus.setTextColor(if (state.recording) accent else muted)
        session?.event("camera", cameraStatus.text.toString())
        updateCameraDiagnostics()
        cameraArbiter?.onCameraState(state.busy, state.recording)
        // Auto-upgrade BLE to WiFi: the preview-stream clock feed and fast
        // commands both need WiFi, and the manual transport button only did
        // this step anyway.
        if (!state.connected) wifiAutoRequested = false
        else if (!state.wifi && !state.busy && !wifiAutoRequested &&
            Build.VERSION.SDK_INT >= 29) {
            wifiAutoRequested = true
            switchCameraToWifi()
        }
        renderEquipment()
        maybeFinalizeRunLog()
    }

    // OBD

    private fun connectObd(device: BluetoothDevice) {
        disconnectObd()
        obdPids = emptyList()
        obdSamples.clear()
        obdUnavailable.clear()
        obdValues.text = "Waiting for supported PIDs..."
        obdName = device.name ?: device.address
        lateinit var client: Elm327Client
        client = Elm327Client(device, object : Elm327Client.Listener {
            override fun onStatus(status: String) {
                session?.event("obd", status)
                runOnUiThread { if (obdClient === client) obdStatus.text = "OBD-II / $status" }
            }

            override fun onConnected(info: ObdAdapterInfo) {
                session?.event("obd", "${info.adapter} | ${info.protocol} | PIDs " +
                    info.pids.joinToString(" ") { "%02X".format(it.pid) })
                runOnUiThread {
                    if (obdClient !== client) return@runOnUiThread
                    obdName = "${device.name ?: device.address} | ${info.adapter} | ${info.protocol}"
                    obdPids = info.pids.sortedWith(compareBy({ it.rate.ordinal }, { it.pid }))
                    renderObd()
                }
            }

            override fun onSample(sample: ObdSample) {
                session?.obd(sample)
                runOnUiThread {
                    if (obdClient !== client) return@runOnUiThread
                    obdSamples[sample.pid.pid] = sample
                    scheduleObdRender()
                }
            }

            override fun onPidUnavailable(pid: ObdPid, reason: String) {
                session?.event("obd", "PID %02X dropped: %s".format(pid.pid, reason))
                runOnUiThread {
                    if (obdClient !== client) return@runOnUiThread
                    obdUnavailable += pid.pid
                    renderObd()
                }
            }
        })
        obdClient = client
        obdButton.text = "DISCONNECT OBD"
        client.connect()
    }

    private fun scheduleObdRender() {
        if (obdRenderPending) return
        obdRenderPending = true
        handler.postDelayed({
            obdRenderPending = false
            renderObd()
        }, 200)
    }

    private fun renderObd() {
        if (obdPids.isEmpty()) return
        val now = SystemClock.elapsedRealtimeNanos()
        obdValues.text = buildString {
            for (pid in obdPids) {
                val sample = obdSamples[pid.pid]
                val stale = sample != null && pid.rate == PollRate.FAST &&
                    now - sample.receivedNanos > 2_000_000_000L
                pid.fields.forEachIndexed { index, field ->
                    val value = sample?.values?.firstOrNull { it.field === field }
                    val shown = when {
                        pid.pid in obdUnavailable -> "n/a"
                        value == null -> "--"
                        else -> String.format(Locale.US, "%.${field.decimals}f %s", value.value, field.unit).trim()
                    }
                    val rate = when {
                        index > 0 || sample == null -> ""
                        stale -> "STALE"
                        sample.hz != null -> String.format(Locale.US, "%.1fHz", sample.hz)
                        else -> ""
                    }
                    appendLine("${field.label}: $shown" + if (rate.isEmpty()) "" else "  |  $rate")
                }
            }
        }.trimEnd()
    }

    private fun disconnectObd() {
        obdClient?.disconnect()
        obdClient = null
        obdName = ""
        if (::obdButton.isInitialized) {
            obdButton.text = "CONNECT OBD"
            obdStatus.text = "OBD-II / NOT CONNECTED"
        }
    }

    // Bluetooth devices and permissions

    private fun bluetoothAdapter(): BluetoothAdapter? {
        val adapter = getSystemService(BluetoothManager::class.java)?.adapter
        if (adapter == null) {
            message("This phone does not have Bluetooth.")
            return null
        }
        if (!adapter.isEnabled) {
            AlertDialog.Builder(this).setMessage("Turn on Bluetooth first.")
                .setPositiveButton("Settings") { _, _ -> startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS)) }
                .setNegativeButton("Cancel", null).show()
            return null
        }
        return adapter
    }

    private fun selectPairedDevice(forGps: Boolean) {
        try {
            val adapter = bluetoothAdapter() ?: return
            val devices = adapter.bondedDevices.sortedBy { it.name ?: it.address }
            if (devices.isEmpty() && !forGps) {
                message("No paired devices. Pair your ELM327 adapter in Android Bluetooth settings first.")
                return
            }
            val names = buildList {
                if (forGps) add("Phone GPS (internal)")
                devices.mapTo(this) { "${it.name ?: "Unknown device"}\n${it.address}" }
            }.toTypedArray()
            AlertDialog.Builder(this)
                .setTitle(if (forGps) "Select GPS source" else "Select ELM327 adapter")
                .setItems(names) { _, index ->
                    if (forGps && index == 0) {
                        withPermissions(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)) {
                            connectInternalGps()
                        }
                    } else {
                        val device = devices[if (forGps) index - 1 else index]
                        if (forGps) connectGps(device) else connectObd(device)
                    }
                }.setNegativeButton("Cancel", null).show()
        } catch (error: SecurityException) {
            message("Bluetooth permission is missing: ${error.message}")
        }
    }

    /**
     * Starts the GNSS clock reference for [log], asking for the location
     * permission first if needed. Denial or a disabled provider is logged and
     * the session continues without the reference.
     */
    private fun startGnssClockFor(log: SessionLog) {
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED) {
            attachGnssClock(log)
            return
        }
        log.event("clock", "no GNSS clock reference yet: requesting location permission")
        withPermissions(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)) {
            session?.let(::attachGnssClock)
        }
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

    private fun connectPermissions(): Array<String> =
        if (Build.VERSION.SDK_INT >= 31) arrayOf(Manifest.permission.BLUETOOTH_CONNECT) else emptyArray()

    private fun scanPermissions(): Array<String> =
        if (Build.VERSION.SDK_INT >= 31) {
            arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        } else arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)

    private fun withPermissions(permissions: Array<String>, action: () -> Unit) {
        val missing = permissions.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isEmpty()) return action()
        pendingPermissionAction = action
        requestPermissions(missing.toTypedArray(), PERMISSION_REQUEST)
    }

    override fun onRequestPermissionsResult(code: Int, permissions: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(code, permissions, results)
        if (code != PERMISSION_REQUEST) return
        if (pendingPhoneCamPermission) {
            // Camera is required; the microphone is optional (video-only fallback).
            pendingPhoneCamPermission = false
            val cameraGranted = permissions.indexOf(Manifest.permission.CAMERA)
                .takeIf { it >= 0 }?.let { results[it] == PackageManager.PERMISSION_GRANTED } ?: true
            if (cameraGranted) enablePhoneCam()
            else message("Phone camera recording needs the Camera permission.")
            return
        }
        val action = pendingPermissionAction
        pendingPermissionAction = null
        if (results.isNotEmpty() && results.all { it == PackageManager.PERMISSION_GRANTED }) action?.invoke()
        else message("GPS, OBD, and camera need Nearby devices (Bluetooth) and Location permissions.")
    }

    // Helpers

    private fun runCommand(command: () -> Unit) {
        try {
            command()
        } catch (error: IllegalStateException) {
            message(error.message ?: "Command failed")
        }
    }

    private fun message(text: String) =
        AlertDialog.Builder(this).setMessage(text).setPositiveButton("OK", null).show()

    private fun panelLayout() = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = rounded(panel)
        setPadding(dp(12), dp(6), dp(12), dp(6))
    }

    private fun label(text: String, sp: Int, color: Int, heading: Boolean = false) =
        TextView(this).apply {
            this.text = text
            textSize = sp.toFloat()
            setTextColor(color)
            gravity = Gravity.CENTER_VERTICAL
            typeface = Typeface.create(oxanium,
                if (heading) Typeface.BOLD else Typeface.NORMAL)
        }

    private fun actionButton(text: String) = Button(this).apply {
        this.text = text
        textSize = 11f
        setTextColor(cream)
        background = rounded(accent)
        isAllCaps = false
        setPadding(dp(4), 0, dp(4), 0)
    }

    private fun rounded(color: Int) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(8).toFloat()
    }

    private fun rowHeight(height: Int) = LinearLayout.LayoutParams(-1, dp(height))
    private fun dp(value: Int) = (value * resources.displayMetrics.density + 0.5f).toInt()

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        // Best effort: keep the partial run honest in runs.csv; the run log is
        // closed below. Foreground-only limitation: nothing continues in the
        // background after the activity is destroyed.
        if (autoSession != null && session != null) runCatching { commitAutoRun() }
        runCatching { cameraArbiter?.want(false) }
        autoEngine = null
        autoSession = null
        runTimingSink = null
        cameraArbiter = null
        pendingRunClose?.let {
            pendingRunClose = null
            it.close()
        }
        session?.let {
            session = null
            it.close()
        }
        // Best effort only: close() cancels the camera coroutine scope, so a
        // camera that was recording may keep recording.
        camera.close()
        phoneCamera?.close()
        disconnectGps()
        disconnectObd()
        map.destroy()
        super.onDestroy()
    }

    companion object {
        private const val PERMISSION_REQUEST = 10
        /** Staged export zips older than this are pruned before each new export. */
        private const val ZIP_STALE_MS = 3_600_000L
    }
}
