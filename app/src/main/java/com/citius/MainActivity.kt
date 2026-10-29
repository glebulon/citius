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
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.view.Gravity
import android.view.WindowManager
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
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
    private val handler = Handler(Looper.getMainLooper())
    private val oxanium by lazy { resources.getFont(R.font.oxanium) }

    private lateinit var camera: InstaCamera
    private var gpsClient: GpsClient? = null
    private var obdClient: Elm327Client? = null
    @Volatile private var session: SessionLog? = null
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

    private lateinit var map: WebView
    private lateinit var logButton: Button
    private lateinit var exportButton: Button
    private lateinit var sessionsButton: Button
    private lateinit var logStatus: TextView
    private lateinit var gpsButton: Button
    private lateinit var cameraButton: Button
    private lateinit var obdButton: Button
    private lateinit var gpsStatus: TextView
    private lateinit var coordinates: TextView
    private lateinit var gpsRate: TextView
    private lateinit var gpsQuality: TextView
    private lateinit var cameraStatus: TextView
    private lateinit var obdStatus: TextView
    private lateinit var obdValues: TextView

    private val tick = object : Runnable {
        override fun run() {
            if (gpsClient != null && lastFixNanos != 0L &&
                SystemClock.elapsedRealtimeNanos() - lastFixNanos > 2_000_000_000L) {
                gpsRate.text = "GPS STALE - no valid fix for 2 seconds"
                gpsRate.setTextColor(accent)
            }
            if (obdClient != null) renderObd()
            renderLog()
            handler.postDelayed(this, 1000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        buildScreen()
        camera = InstaCamera(application, ::renderCamera)
        renderCamera(camera.state)
        renderLog()
        handler.postDelayed(tick, 1000)
    }

    private fun buildScreen() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(this@MainActivity.background)
            setPadding(dp(16), dp(10), dp(16), dp(12))
            fitsSystemWindows = true
        }
        setContentView(root)

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        root.addView(header, rowHeight(50))
        header.addView(label("Citius", 28, cream, true), LinearLayout.LayoutParams(0, -1, 1f))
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
        root.addView(statusRow, rowHeight(36))
        logStatus = label("", 11, muted)
        statusRow.addView(logStatus, LinearLayout.LayoutParams(0, -1, 1f))
        sessionsButton = actionButton("SESSIONS").apply {
            background = rounded(panel)
            setOnClickListener { sessionsClicked() }
        }
        statusRow.addView(sessionsButton, LinearLayout.LayoutParams(dp(108), dp(30)))

        val controls = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        root.addView(controls, rowHeight(50))
        gpsButton = actionButton("CONNECT GPS")
        cameraButton = actionButton("CONNECT CAMERA")
        obdButton = actionButton("CONNECT OBD")
        listOf(gpsButton, cameraButton, obdButton).forEachIndexed { index, button ->
            controls.addView(button, LinearLayout.LayoutParams(0, dp(44), 1f).apply {
                if (index > 0) leftMargin = dp(6)
            })
        }
        gpsButton.setOnClickListener {
            if (gpsClient != null) disconnectGps()
            else withPermissions(connectPermissions()) { selectPairedDevice(true) }
        }
        cameraButton.setOnClickListener { cameraClicked() }
        obdButton.setOnClickListener {
            if (obdClient != null) disconnectObd()
            else withPermissions(connectPermissions()) { selectPairedDevice(false) }
        }

        val gpsPanel = panelLayout()
        root.addView(gpsPanel, LinearLayout.LayoutParams(-1, dp(118)).apply { topMargin = dp(4) })
        gpsStatus = label("GPS / NOT CONNECTED", 12, muted)
        coordinates = label(" --.------, --.------", 20, cream, true)
        gpsRate = label("Waiting for valid fixes and GPS timestamps", 12, muted)
        gpsQuality = label("FIX --  |  SAT --  |  HDOP --  |  REJECTED 0", 11, muted)
        gpsPanel.addView(gpsStatus, rowHeight(23))
        gpsPanel.addView(coordinates, rowHeight(32))
        gpsPanel.addView(gpsRate, rowHeight(23))
        gpsPanel.addView(gpsQuality, rowHeight(22))

        val cameraPanel = panelLayout()
        root.addView(cameraPanel, LinearLayout.LayoutParams(-1, dp(40)).apply { topMargin = dp(8) })
        cameraStatus = label("", 12, muted)
        cameraPanel.addView(cameraStatus, LinearLayout.LayoutParams(-1, -1))

        map = WebView(this).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = false
            settings.userAgentString = "${settings.userAgentString} Citius/0.1"
            webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView?, url: String?) {
                    mapReady = true
                    lastFix?.let(::showOnMap)
                }
            }
            loadUrl("file:///android_asset/map.html")
        }
        root.addView(map, LinearLayout.LayoutParams(-1, 0, 1f).apply { topMargin = dp(8) })

        val obdPanel = panelLayout()
        root.addView(obdPanel, LinearLayout.LayoutParams(-1, dp(180)).apply { topMargin = dp(8) })
        obdStatus = label("OBD-II / NOT CONNECTED", 11, muted)
        obdValues = label("No OBD data", 11, cream).apply {
            gravity = Gravity.TOP
        }
        obdPanel.addView(obdStatus, rowHeight(24))
        obdPanel.addView(ScrollView(this).apply { addView(obdValues) }, LinearLayout.LayoutParams(-1, 0, 1f))
    }

    // Logging session

    private fun startLog() {
        if (camera.state.connected && !camera.state.recording) {
            val buffered = mutableListOf< () -> Unit >()
            var activeLog: SessionLog? = null
            camera.timing = InstaCamera.TimingSink { action, before, after, failure ->
                val current = activeLog
                if (current != null) current.camera(action, before, after, failure)
                else buffered += { activeLog?.camera(action, before, after, failure) }
            }
            logStatus.text = "Starting camera recording..."
            logStatus.setTextColor(accent)
            try {
                camera.startRecording {
                    val opened = openSessionLog()
                    if (opened != null) {
                        activeLog = opened
                        buffered.forEach { it() }
                        buffered.clear()
                    } else {
                        camera.timing = null
                    }
                }
            } catch (error: IllegalStateException) {
                camera.timing = null
                message(error.message ?: "Command failed")
                renderLog()
            }
            return
        }
        val opened = openSessionLog() ?: return
        camera.timing = InstaCamera.TimingSink(opened::camera)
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
        sessionStartNanos = SystemClock.elapsedRealtimeNanos()
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        logButton.text = "STOP LOG"
        renderLog()
        return log
    }

    private fun stopLog() {
        val log = session ?: return
        session = null
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        logButton.text = "START LOG"
        val sink = camera.timing
        val finish = {
            if (camera.timing === sink) camera.timing = null
            log.close()
            lastSavedSession = log.dir.name
            renderLog()
        }
        if (camera.state.recording) {
            try {
                camera.stopRecording(finish)
            } catch (error: IllegalStateException) {
                finish()
                message(error.message ?: "Camera is busy; stop recording on the camera")
            }
        } else finish()
        renderLog()
    }

    private fun sessionMetadata(): Map<String, String> = mapOf(
        "app" to "Citius ${packageManager.getPackageInfo(packageName, 0).versionName}",
        "phone" to "${Build.MANUFACTURER} ${Build.MODEL}",
        "android" to Build.VERSION.RELEASE,
        "gps" to gpsName.ifEmpty { "not connected" },
        "obd" to obdName.ifEmpty { "not connected" },
        "camera" to camera.state.name.ifEmpty { "not connected" }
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
        val active = session?.dir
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
            chosen.size > 1 -> shareFiles(chosen.flatMap { it.shareable }, emailOnly = false)
            checked.any() -> message("Selected sessions have no .fit or .csv files yet.")
            else -> {
                val all = sessions.filter { it.hasData }
                if (all.isEmpty()) {
                    message("No completed sessions to export.")
                } else {
                    AlertDialog.Builder(this)
                        .setMessage("Export all ${all.size} stored sessions?")
                        .setPositiveButton("EXPORT ALL") { _, _ ->
                            shareFiles(all.flatMap { it.shareable }, emailOnly = false)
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
        val fit = File(dir, "${dir.name}.fit")
        val csv = File(dir, "${dir.name}.csv")
        val actions = mutableListOf<Pair<String, () -> Unit>>()
        if (fit.isFile && csv.isFile) {
            actions += "Share / Export Both (.FIT + .CSV)" to {
                shareFiles(listOf(fit, csv), emailOnly = false)
            }
            actions += "Email Both (.FIT + .CSV)" to {
                shareFiles(listOf(fit, csv), emailOnly = true)
            }
        }
        if (fit.isFile) {
            actions += "Export Garmin VIRB .FIT (${fit.length() / 1024} KB)" to {
                shareFiles(listOf(fit), emailOnly = false)
            }
        }
        if (csv.isFile) {
            actions += "Export .CSV (${csv.length() / 1024} KB)" to {
                shareFiles(listOf(csv), emailOnly = false)
            }
            actions += "Export RaceRender .CSV" to { exportRaceRender(dir) }
        }
        actions += "Delete this session" to {
            confirmDelete(listOf(dir), onCancel = { showExportOptions(dir, allSessions) })
        }
        if (allSessions.size > 1) {
            actions += "Choose another session (${allSessions.size} available)..." to {
                val names = allSessions.map { it.name }.toTypedArray()
                AlertDialog.Builder(this)
                    .setTitle("Select session to export")
                    .setItems(names) { _, idx -> showExportOptions(allSessions[idx], allSessions) }
                    .setNegativeButton("Cancel", null)
                    .show()
            }
        }
        AlertDialog.Builder(this)
            .setTitle("Export session ${dir.name}")
            .setItems(actions.map { it.first }.toTypedArray()) { _, idx -> actions[idx].second() }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun exportRaceRender(dir: File) {
        thread(name = "racerender-export") {
            val result = runCatching { RaceRenderCsv.export(dir) }
            runOnUiThread {
                result.fold(
                    { shareFiles(listOf(it), emailOnly = false) },
                    { message("RaceRender export failed: ${it.message ?: it.javaClass.simpleName}") }
                )
            }
        }
    }

    private fun shareFiles(files: List<File>, emailOnly: Boolean) {
        if (files.isEmpty()) return
        val uris = ArrayList<Uri>(files.map {
            LogFileProvider.uriForFile(this, it.parentFile!!.name, it.name)
        })
        val sessionNames = files.mapTo(LinkedHashSet()) { it.parentFile!!.name }
        val subject = if (sessionNames.size == 1) "Citius telemetry log ${sessionNames.first()}"
            else "Citius telemetry logs (${sessionNames.size} sessions)"
        val intent = if (uris.size == 1) {
            Intent(Intent.ACTION_SEND).apply {
                type = if (files[0].name.endsWith(".csv")) "text/csv" else "application/octet-stream"
                putExtra(Intent.EXTRA_STREAM, uris[0])
            }
        } else {
            Intent(Intent.ACTION_SEND_MULTIPLE).apply {
                type = "*/*"
                putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
            }
        }
        intent.putExtra(Intent.EXTRA_SUBJECT, subject)
        intent.putExtra(
            Intent.EXTRA_TEXT,
            "Attached Citius telemetry files: ${files.joinToString(", ") { it.name }}."
        )
        if (emailOnly) {
            intent.putExtra(Intent.EXTRA_EMAIL, emptyArray<String>())
        }
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        val clip = ClipData.newRawUri(files[0].name, uris[0])
        for (i in 1 until uris.size) clip.addItem(ClipData.Item(uris[i]))
        intent.clipData = clip
        try {
            startActivity(Intent.createChooser(intent, if (emailOnly) "Email logs" else "Export logs"))
        } catch (error: Exception) {
            message("Could not open share sheet: ${error.message}")
        }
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
            }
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
        val log = session
        if (event is NmeaEvent.Fix) log?.fix(event.value)
        if (event is NmeaEvent.Quality) log?.quality(event)
        runOnUiThread { if (gpsClient === client) showNmea(event) }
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

    // Camera

    private fun cameraClicked() {
        val state = camera.state
        when {
            state.connected -> runCommand { camera.disconnect() }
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
        cameraStatus.text = "CAMERA / $prefix${state.status}"
        cameraStatus.setTextColor(if (state.recording) accent else muted)
        session?.event("camera", cameraStatus.text.toString())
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
        session?.let {
            session = null
            it.close()
        }
        camera.close()
        disconnectGps()
        disconnectObd()
        map.destroy()
        super.onDestroy()
    }

    companion object {
        private const val PERMISSION_REQUEST = 10
    }
}
