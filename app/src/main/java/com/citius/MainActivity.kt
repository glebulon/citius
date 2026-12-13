package com.citius

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.text.SpannableString
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import android.text.style.StyleSpan
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.ConnectivityManager
import android.net.Uri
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

class MainActivity : androidx.activity.ComponentActivity() {
    private val cockpit by lazy { CockpitStyle(this) }
    private val background get() = cockpit.background
    private val panel get() = cockpit.surface
    private val cream get() = cockpit.text
    private val muted get() = cockpit.muted
    private val accent get() = cockpit.slower
    private val ACTION_BLUE get() = cockpit.primary
    private val good get() = cockpit.teal
    private val blue get() = cockpit.primary
    private val lightReady get() = cockpit.primary
    private val lightRec get() = cockpit.best
    private val lightOff get() = cockpit.muted
    private val handler = Handler(Looper.getMainLooper())
    private val oxanium by lazy { Typeface.create("sans-serif", Typeface.NORMAL) }

    private val camera get() = recorder.camera
    private val phoneCamera get() = recorder.phoneCamera
    private val phoneCamEnabled get() = recorder.phoneCamEnabled
    private val gpsClient get() = recorder.gpsClient
    private val obdClient get() = recorder.obdClient
    private val session get() = recorder.session
    private val sessionStartNanos get() = recorder.sessionStartNanos
    private val lastSavedSession get() = recorder.lastSavedSession
    private val gpsName get() = recorder.gpsName
    private val obdName get() = recorder.obdName
    private val lastFixNanos get() = recorder.lastFixNanos
    private val rejected get() = recorder.rejected
    private val lastFix get() = recorder.lastFix
    private val obdPids get() = recorder.obdPids
    private val obdSamples get() = recorder.obdSamples
    private val obdUnavailable get() = recorder.obdUnavailable
    private val autoEngine get() = recorder.autoEngine
    private val autoSession get() = recorder.autoSession
    private val autoSessionLabel get() = recorder.autoSessionLabel
    private val autoRunIndex get() = recorder.autoRunIndex
    private val autoTimingStartNanos get() = recorder.autoTimingStartNanos
    private val lastAutoResult get() = recorder.lastAutoResult
    private val autoRunsCommitted get() = recorder.autoRunsCommitted
    private val autoSummaryError get() = recorder.autoSummaryError
    private val bestLapSeconds get() = recorder.bestLapSeconds
    private val pendingRunClose get() = recorder.pendingRunClose
    private val cameraArbiter get() = recorder.cameraArbiter
    private var pendingPhoneCamPermission = false
    private var mapReady = false
    private var pendingPermissionAction: (() -> Unit)? = null

    private var mapPickTarget: Int = 0 // 0 = none, 1 = start, 2 = finish
    private val mapHiddenViews = mutableListOf<Pair<View, Int>>()
    private var startDraft = GateDraft()
    private var finishDraft = GateDraft()
    private var stagingDraft = GateDraft(width = "20")
    private var bufferDraft = "3.048"
    /** Track-day (true) vs autocross (false) for the open setup dialog. */
    private var setupLapping = false

    private class GateDraft(var point: GeoPoint? = null, var heading: String = "", var width: String = "10")

    private lateinit var mainPage: LinearLayout
    private lateinit var setupPage: LinearLayout
    private lateinit var map: WebView
    private lateinit var mapPickRow: LinearLayout
    private lateinit var mapPickLabel: TextView
    private lateinit var sessionButton: Button
    private lateinit var sessionsButton: Button
    private lateinit var stageButton: Button
    private lateinit var autoStatus: TextView
    private lateinit var autoPanel: LinearLayout
    private lateinit var autoTitle: TextView
    private lateinit var autoTimer: TextView
    private lateinit var autoDelta: TextView
    private lateinit var autoDetail: TextView
    private lateinit var logStatus: TextView
    private lateinit var gpsChip: TextView
    private lateinit var obdChip: TextView
    private lateinit var cameraLights: TextView
    private lateinit var gpsButton: Button
    private lateinit var cameraButton: Button
    private lateinit var carStatus: TextView
    private lateinit var coachStatusText: TextView
    private lateinit var coachDownloadButton: Button
    private lateinit var coachAiButton: Button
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
            if (!visible) return
            if (gpsClient != null && lastFixNanos != 0L &&
                SystemClock.elapsedRealtimeNanos() - lastFixNanos > 2_000_000_000L) {
                gpsRate.text = "GPS STALE - no valid fix for 2 seconds"
                gpsRate.setTextColor(accent)
            }
            if (obdClient != null) renderObd()
            renderLog()
            if (autoEngine != null) renderAuto()
            updateCameraDiagnostics()
            renderEquipment()
            handler.postDelayed(this, 1000)
        }
    }

    private lateinit var recorder: SessionService
    private var bound = false
    private var visible = false
    private var screenBuilt = false
    private var restoreSetup = false
    private val connection = object : android.content.ServiceConnection {
        override fun onServiceConnected(name: android.content.ComponentName, binder: android.os.IBinder) {
            recorder = (binder as SessionService.LocalBinder).service
            if (!screenBuilt) {
                buildScreen()
                screenBuilt = true
                handler.postDelayed(tick, 1000)
                if (recorder.gpsClient == null) withPermissions(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)) {
                    if (recorder.gpsClient == null) connectInternalGps()
                }
            }
            if (visible) attachRecorder()
        }

        override fun onServiceDisconnected(name: android.content.ComponentName) {
            recreate()
        }
    }

    private val recordingListener = object : SessionService.Listener {
        override fun onChanged() { renderRecordingState() }
        override fun onGps(event: NmeaEvent) { showNmea(event) }
        override fun onMessage(text: String) { message(text) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        CockpitStyle.prepare(this)
        super.onCreate(savedInstanceState)
        cockpit.applyWindow(this)
        restoreSetup = savedInstanceState?.getBoolean("setup_open") == true
        onBackPressedDispatcher.addCallback(this, object : androidx.activity.OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (screenBuilt && setupPage.visibility == View.VISIBLE) showMain()
                else { isEnabled = false; onBackPressedDispatcher.onBackPressed() }
            }
        })
        setContentView(TextView(this).apply { text = "Connecting to recorder…" })
        bound = bindService(Intent(this, SessionService::class.java), connection, BIND_AUTO_CREATE)
    }

    override fun onStart() {
        super.onStart()
        visible = true
        if (::recorder.isInitialized && screenBuilt) attachRecorder()
    }

    override fun onResume() {
        super.onResume()
        if (CockpitStyle(this).dark != cockpit.dark) recreate()
        maybeOfferModelDownload()
    }

    // ---------- AI coach: download prompt, settings, car profiles ----------

    private var downloadReceiver: android.content.BroadcastReceiver? = null
    private var downloadPromptShown = false

    /**
     * Offers the model download once per launch when the phone can run a
     * model, nothing is installed or downloading, no session is active, and
     * the user has not tapped "don't ask again".
     */
    private fun maybeOfferModelDownload() {
        if (downloadPromptShown || !screenBuilt) return
        if (recorder.active || session != null || autoEngine != null) return
        if (CoachRuntime.dontAsk(this) || !CoachRuntime.aiEnabled(this)) return
        val tier = CoachRuntime.resolveTier(this)
        if (!tier.hasModel) return
        if (CoachRuntime.modelReady(this)) return
        val root = getExternalFilesDir(null) ?: return
        if (ModelStore.downloadState(root) != null) return
        ModelStore.cleanStale(root, downloadInProgress = false)
        downloadPromptShown = true
        val sel = CoachRuntime.selection(this)
        val model = sel.model ?: return
        val sizeGb = "%.1f GB".format(model.sizeBytes / (1024.0 * 1024 * 1024))
        val freeGb = "%.1f GB".format(CoachRuntime.capability(this).freeStorageBytes / (1024.0 * 1024 * 1024))
        val mobileCheck = android.widget.CheckBox(this).apply {
            text = "Allow mobile data"
            isChecked = CoachRuntime.mobileData(this@MainActivity)
            setTextColor(cream)
        }
        val promptBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), 0, dp(20), 0)
            addView(TextView(this@MainActivity).apply {
                text = "${model.displayName}, $sizeGb, free space $freeGb. " +
                    "Downloads in the background over Wi-Fi; you can keep using the app. " +
                    "The coach analyzes your runs on the phone — nothing leaves the device. " +
                    "Rule-based tips work either way."
                setTextColor(cream)
                textSize = 13f
            })
            addView(mobileCheck)
        }
        AlertDialog.Builder(this)
            .setTitle("Download the AI coach model?")
            .setView(promptBox)
            .setPositiveButton("DOWNLOAD") { _, _ ->
                CoachRuntime.setMobileData(this, mobileCheck.isChecked)
                startModelDownload(model)
            }
            .setNegativeButton("NOT NOW", null)
            .setNeutralButton("DON'T ASK AGAIN") { _, _ -> CoachRuntime.setDontAsk(this, true) }
            .show()
    }

    private fun startModelDownload(model: ModelCatalog.Model) {
        ModelDownloader.start(this, model, CoachRuntime.mobileData(this))
        registerDownloadReceiver()
        renderCoachPanel()
        message("Download started. It continues if you close Citius; a system notification shows progress.")
    }

    private fun registerDownloadReceiver() {
        if (downloadReceiver != null) return
        val (receiver, filter) = ModelDownloader.completionReceiver { id ->
            thread(name = "model-verify") {
                val result = ModelDownloader.onCompletion(this, id)
                runOnUiThread {
                    when (result) {
                        ModelDownloader.Completion.INSTALLED ->
                            message("Model installed. The coach will use it on the analysis screen.")
                        ModelDownloader.Completion.CORRUPT ->
                            message("The model download was corrupted and has been deleted. Please retry on Wi-Fi.")
                        ModelDownloader.Completion.FAILED ->
                            message("The model download failed. You can retry from the equipment setup page.")
                        ModelDownloader.Completion.IRRELEVANT -> {}
                    }
                    renderCoachPanel()
                }
            }
        }
        downloadReceiver = receiver
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
        else @Suppress("UnspecifiedRegisterReceiverFlag") registerReceiver(receiver, filter)
    }

    private fun coachDownloadClicked() {
        val root = getExternalFilesDir(null) ?: return
        val state = ModelStore.downloadState(root)
        if (state != null) {
            AlertDialog.Builder(this)
                .setTitle("Cancel the model download?")
                .setPositiveButton("CANCEL DOWNLOAD") { _, _ -> ModelDownloader.cancel(this); renderCoachPanel() }
                .setNegativeButton("KEEP", null)
                .show()
            return
        }
        val tier = CoachRuntime.resolveTier(this)
        val model = TierSelector.modelFor(tier) ?: run {
            message("This phone runs rule-based tips; no model to download.")
            return
        }
        if (CoachRuntime.modelReady(this)) {
            AlertDialog.Builder(this)
                .setTitle("Delete the installed model?")
                .setMessage("Frees the storage; the coach falls back to rule-based tips.")
                .setPositiveButton("DELETE") { _, _ ->
                    CoachRuntime.closeModel()
                    ModelStore.deleteInstalled(root)
                    renderCoachPanel()
                }
                .setNegativeButton("KEEP", null)
                .show()
            return
        }
        startModelDownload(model)
    }

    private fun renderCoachPanel() {
        if (!screenBuilt) return
        val tier = CoachRuntime.resolveTier(this)
        coachAiButton.text = if (CoachRuntime.aiEnabled(this)) "AI ON" else "AI OFF"
        val root = getExternalFilesDir(null)
        val downloading = root?.let { ModelStore.downloadState(it) } != null
        coachStatusText.text = when {
            !CoachRuntime.aiEnabled(this) -> "AI COACH / OFF — rule-based tips still show"
            downloading -> "AI COACH / DOWNLOADING MODEL"
            CoachRuntime.modelReady(this) -> "AI COACH / ${tier.name} READY (${TierSelector.modelFor(tier)?.displayName ?: ""})"
            tier.hasModel -> "AI COACH / ${tier.name} — MODEL NOT DOWNLOADED"
            else -> "AI COACH / RULE-BASED — " + CoachRuntime.selection(this).reason.take(60)
        }
        coachDownloadButton.text = when {
            downloading -> "CANCEL"
            CoachRuntime.modelReady(this) -> "DELETE"
            tier.hasModel -> "GET MODEL"
            else -> "GET MODEL"
        }
        coachDownloadButton.isEnabled = tier.hasModel || downloading || CoachRuntime.modelReady(this)
    }

    private fun renderCarStatus() {
        if (!screenBuilt) return
        val active = getSharedPreferences("cars", MODE_PRIVATE).getString("active", null)
        carStatus.text = if (active != null) "CAR / $active" else "CAR / NONE — pick or create one"
    }

    /** Car list: choose the active car, edit, or create. */
    private fun showCarsDialog() {
        val root = getExternalFilesDir(null) ?: filesDir
        val cars = CarStore.list(root)
        val prefs = getSharedPreferences("cars", MODE_PRIVATE)
        val active = prefs.getString("active", null)
        val names = cars.map { it.name + if (it.name == active) "  (active)" else "" }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Cars")
            .setItems(names) { _, index -> showCarEditor(cars[index]) }
            .setPositiveButton("NEW CAR") { _, _ -> showCarEditor(null) }
            .setNeutralButton(if (active != null) "CLEAR ACTIVE" else "CLOSE") { _, _ ->
                if (active != null) prefs.edit().remove("active").apply()
                renderCarStatus()
            }
            .setNegativeButton("CLOSE", null)
            .show()
    }

    /**
     * Compact profile editor: name, drivetrain, transmission, tire category,
     * and one row per adjustable (enable checkbox + current value). The full
     * setup state still lives in setup.csv per session; this edits the
     * profile baseline and which parts exist on the car.
     */
    private fun showCarEditor(existing: CarStore.Car?) {
        val root = getExternalFilesDir(null) ?: filesDir
        val profile = existing?.profile ?: CarProfile(name = "")
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(4), dp(12), dp(4))
        }
        val nameEdit = android.widget.EditText(this).apply {
            setText(profile.name)
            hint = "Car name (e.g. 2001 Miata)"
        }
        box.addView(nameEdit)
        val drivetrains = Drivetrain.values()
        var drivetrain = profile.drivetrain
        val driveButton = actionButton("DRIVE: ${drivetrain.name}")
        driveButton.setOnClickListener {
            drivetrain = drivetrains[(drivetrain.ordinal + 1) % drivetrains.size]
            driveButton.text = "DRIVE: ${drivetrain.name}"
        }
        val transmissions = Transmission.values()
        var transmission = profile.transmission
        val transButton = actionButton("TRANS: ${transmission.name}")
        transButton.setOnClickListener {
            transmission = transmissions[(transmission.ordinal + 1) % transmissions.size]
            transButton.text = "TRANS: ${transmission.name}"
        }
        val tires = TireCategory.values()
        var tireCategory = profile.tireCategory
        val tireButton = actionButton("TIRES: ${tireCategory.name}")
        tireButton.setOnClickListener {
            tireCategory = tires[(tireCategory.ordinal + 1) % tires.size]
            tireButton.text = "TIRES: ${tireCategory.name}"
        }
        val toggleRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        toggleRow.addView(driveButton, LinearLayout.LayoutParams(0, -2, 1f))
        toggleRow.addView(transButton, LinearLayout.LayoutParams(0, -2, 1f))
        toggleRow.addView(tireButton, LinearLayout.LayoutParams(0, -2, 1f))
        box.addView(toggleRow)

        // Adjustable rows: checkbox + name + value field. Values edited here
        // become the profile baseline; the per-session log tracks changes.
        data class Row(val adj: Adjustable, val check: android.widget.CheckBox,
                       val value: android.widget.EditText)
        val rows = profile.adjustables.map { adj ->
            val rowBox = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val check = android.widget.CheckBox(this).apply { isChecked = adj.enabled }
            rowBox.addView(check)
            rowBox.addView(label(adj.displayName + " (${adj.unit})", 11, cream),
                LinearLayout.LayoutParams(0, -1, 1f))
            val value = android.widget.EditText(this).apply {
                setText(adj.value?.toString()?.removeSuffix(".0") ?: "")
                hint = adj.baseline?.toString()?.removeSuffix(".0") ?: "--"
                inputType = android.text.InputType.TYPE_CLASS_NUMBER or
                    android.text.InputType.TYPE_NUMBER_FLAG_DECIMAL or
                    android.text.InputType.TYPE_NUMBER_FLAG_SIGNED
            }
            rowBox.addView(value, LinearLayout.LayoutParams(dp(72), -2))
            box.addView(rowBox)
            Row(adj, check, value)
        }

        AlertDialog.Builder(this)
            .setTitle(if (existing == null) "New car" else "Edit " + existing.name)
            .setView(ScrollView(this).apply { addView(box) })
            .setPositiveButton("SAVE") { _, _ ->
                val name = nameEdit.text.toString().trim()
                if (name.isEmpty()) { message("Enter a car name."); return@setPositiveButton }
                val adjustables = rows.map { row ->
                    val parsed = row.value.text.toString().toDoubleOrNull()
                    row.adj.copy(enabled = row.check.isChecked,
                        baseline = parsed ?: row.adj.baseline,
                        current = null)
                }
                val updated = profile.copy(name = name, drivetrain = drivetrain,
                    transmission = transmission, tireCategory = tireCategory,
                    adjustables = adjustables)
                val saved = if (existing != null && existing.name == name) {
                    CarStore.update(existing, updated)
                } else {
                    existing?.let { CarStore.delete(it) }
                    CarStore.save(root, updated)
                }
                // The first saved car becomes active automatically.
                val prefs = getSharedPreferences("cars", MODE_PRIVATE)
                if (prefs.getString("active", null) == null) {
                    prefs.edit().putString("active", saved.name).apply()
                }
                renderCarStatus()
                message(saved.name + " saved." +
                    if (getSharedPreferences("cars", MODE_PRIVATE).getString("active", null) == saved.name)
                        " It is the active car." else "")
            }
            .setNegativeButton("CANCEL", null)
            .show()
    }


    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean("setup_open", ::setupPage.isInitialized && setupPage.visibility == View.VISIBLE)
    }

    private fun attachRecorder() {
        recorder.listener = recordingListener
        handler.removeCallbacks(tick)
        handler.postDelayed(tick, 1000)
        phoneCamera?.attach(phonePreview)
        @Suppress("DEPRECATION")
        phoneCamera?.rotation = {
            if (Build.VERSION.SDK_INT >= 30) display?.rotation ?: android.view.Surface.ROTATION_0
            else windowManager.defaultDisplay.rotation
        }
        if (phoneCamEnabled) {
            if (hasPhoneCamPermissions()) {
                phonePreview.visibility = View.VISIBLE
                phoneCamera?.enable()
            } else requestPhoneCamPermissions()
        }
        lastFix?.let { showNmea(NmeaEvent.Fix(it)) }
        recorder.lastQuality?.let(::showNmea)
        renderRecordingState()
    }

    override fun onStop() {
        visible = false
        if (::recorder.isInitialized) {
            if (recorder.listener === recordingListener) {
                recorder.listener = null
                phoneCamera?.detach()
            }
        }
        handler.removeCallbacks(tick)
        handler.removeCallbacks(lapTicker)
        lapTickActive = false
        super.onStop()
    }

    private fun renderRecordingState() {
        if (!screenBuilt) return
        gpsButton.text = if (gpsClient != null) "DISCONNECT GPS" else "CONNECT GPS"
        gpsStatus.text = recorder.gpsStatusText
        obdButton.text = if (obdClient != null) "DISCONNECT OBD" else "CONNECT OBD"
        obdStatus.text = recorder.obdStatusText
        sessionButton.text = if (session != null || autoEngine != null) "END SESSION" else "START SESSION"
        if (recorder.active) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        renderCamera(camera.state)
        renderPhoneCamera(phoneCamera?.state ?: PhoneCameraState())
        renderLog()
        renderAuto()
        if (autoEngine?.course !== renderedServiceCourse) updateMapCourse()
        trackRunCloseForFeedback()
    }

    // ---------- Post-run feedback ----------

    private var lastActiveSessionDir: File? = null
    private var feedbackShownFor: File? = null
    private var feedbackOpen = false

    /**
     * Watches the session lifecycle: when the active or finalizing session
     * dir disappears, that session just closed — offer the quick feedback
     * sheet once, only for autocross sessions and only when the car is
     * stopped (or the GPS says nothing).
     */
    private fun trackRunCloseForFeedback() {
        val current = session?.dir ?: pendingRunClose?.dir
        if (current != null) {
            lastActiveSessionDir = current
            return
        }
        val closed = lastActiveSessionDir ?: return
        lastActiveSessionDir = null
        if (feedbackShownFor == closed || feedbackOpen) return
        if (!SessionStore.info(closed).isAutocross) return
        val speedKmh = lastFix?.speedKmh
        if (speedKmh != null && speedKmh > 2.0) return  // still moving; never pop up while driving
        feedbackShownFor = closed
        showRunFeedback(closed)
    }

    /** Quick post-run sheet: balance per corner phase, grip trend, hot pressures, note. */
    private fun showRunFeedback(dir: File) {
        val records = AutocrossSession.load(dir).runRecords()
        val run = records.maxOfOrNull { it.index } ?: return
        feedbackOpen = true
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(4), dp(12), dp(4))
        }
        box.addView(label("Run $run — how did the car feel?", 13, cream, true), rowHeight(32))

        val phases = listOf("entry", "mid", "exit")
        val states = listOf("neutral", "understeer", "oversteer")
        val phaseButtons = phases.map { phase ->
            var stateIndex = -1  // unset
            val button = actionButton("${phase.uppercase()}: —")
            button.setOnClickListener {
                stateIndex = (stateIndex + 1) % states.size
                button.text = "${phase.uppercase()}: ${states[stateIndex].uppercase()}"
            }
            box.addView(button, rowHeight(44))
            phase to { if (stateIndex >= 0) states[stateIndex] else null }
        }
        val gripStates = listOf("ok", "falling", "better")
        var gripIndex = -1
        val gripButton = actionButton("GRIP: —")
        gripButton.setOnClickListener {
            gripIndex = (gripIndex + 1) % gripStates.size
            gripButton.text = "GRIP: ${gripStates[gripIndex].uppercase()}"
        }
        box.addView(gripButton, rowHeight(44))

        box.addView(label("Hot pressures after the run (psi, optional)", 11, muted), rowHeight(24))
        val pressureRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val pressureFields = listOf("LF", "RF", "LR", "RR").map { corner ->
            android.widget.EditText(this).apply {
                hint = corner
                inputType = android.text.InputType.TYPE_CLASS_NUMBER or
                    android.text.InputType.TYPE_NUMBER_FLAG_DECIMAL
            }.also { pressureRow.addView(it, LinearLayout.LayoutParams(0, -2, 1f)) }
        }
        box.addView(pressureRow)
        val note = android.widget.EditText(this).apply { hint = "Note (cones, spin, traffic…)" }
        box.addView(note)

        AlertDialog.Builder(this)
            .setTitle("Run feedback")
            .setView(ScrollView(this).apply { addView(box) })
            .setPositiveButton("SAVE") { _, _ ->
                val entries = mutableListOf<SetupLog.Entry>()
                phases.forEachIndexed { i, phase ->
                    phaseButtons[i].second()?.let { value ->
                        entries += SetupLog.Entry(run, SetupLog.Kind.FEEDBACK, "balance_$phase", value)
                    }
                }
                if (gripIndex >= 0) entries += SetupLog.Entry(run, SetupLog.Kind.FEEDBACK,
                    "grip", gripStates[gripIndex])
                val corners = listOf("lf", "rf", "lr", "rr")
                pressureFields.forEachIndexed { i, field ->
                    field.text.toString().toDoubleOrNull()?.let { psi ->
                        entries += SetupLog.Entry(run, SetupLog.Kind.HOT_PRESSURE, "hot_pressure_${corners[i]}",
                            psi.toString(), "psi")
                    }
                }
                val noteText = note.text.toString().trim()
                if (noteText.isNotEmpty()) entries += SetupLog.Entry(run, SetupLog.Kind.ANNOTATION,
                    "note", noteText)
                if (entries.isNotEmpty()) {
                    SetupLog.append(SetupLog.file(dir), entries)
                    message("Feedback for run $run saved; the coach uses it in the analysis.")
                }
            }
            .setNegativeButton("SKIP", null)
            .setOnDismissListener { feedbackOpen = false }
            .show()
    }

    private fun withRecordingPermissions(action: () -> Unit) {
        withPermissions(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)) {
            if (Build.VERSION.SDK_INT >= 33 &&
                checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                pendingNotificationAction = action
                requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), NOTIFICATION_REQUEST)
            } else action()
        }
    }

    private var pendingNotificationAction: (() -> Unit)? = null

    private fun buildScreen() {
        val root = android.widget.FrameLayout(this).apply {
            setBackgroundColor(this@MainActivity.background)
            setPadding(dp(16), dp(10), dp(16), dp(12))
            fitsSystemWindows = true
        }
        androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val bars=insets.getInsets(androidx.core.view.WindowInsetsCompat.Type.systemBars())
            view.setPadding(dp(16)+bars.left,dp(8)+bars.top,dp(16)+bars.right,dp(10)+bars.bottom)
            insets
        }
        setContentView(root)
        mainPage = buildMainPage()
        root.addView(mainPage)
        setupPage = buildSetupPage()
        setupPage.visibility = View.GONE
        root.addView(setupPage)
        if (restoreSetup) showSetup()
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
        val page=LinearLayout(this).apply { orientation=LinearLayout.VERTICAL }
        // Existing renderer fields remain the bridge to service-owned recording state.
        sessionButton=actionButton("START SESSION")
        sessionsButton=actionButton("SESSIONS")
        stageButton=actionButton("STAGE NOW").apply { visibility=View.GONE }
        autoStatus=label("",11,muted)
        autoPanel=panelLayout()
        autoTitle=label("",12,cream)
        autoTimer=label("READY",34,cream)
        autoDelta=label("",20,blue)
        autoDetail=label("Choose a track to start a session.",11,muted)
        logStatus=label("",11,muted)
        gpsChip=label("",11,muted)
        obdChip=label("",11,muted)
        cameraLights=label("",11,muted)
        page.addView(androidx.compose.ui.platform.ComposeView(this).apply {
            setContent {
                com.citius.telemetry.RecorderDashboard(
                    dark=cockpit.dark,
                    read={
                        if (!screenBuilt) com.citius.telemetry.RecorderReadout()
                        else com.citius.telemetry.RecorderReadout(
                            title=if(autoEngine!=null)autoTitle.text.toString() else if(session!=null)"RECORDING ELAPSED" else "READY TO RECORD",
                            clock=if(autoEngine!=null)autoTimer.text.toString() else if(session!=null)
                                formatLapTime(SystemClock.elapsedRealtimeNanos()-sessionStartNanos) else "READY",
                            delta=autoDelta.text.toString(),
                            detail=if(autoEngine!=null)autoDetail.text.toString() else autoStatus.text.toString(),
                            log=logStatus.text.toString(),
                            speed=lastFix?.takeIf { SystemClock.elapsedRealtimeNanos()-lastFixNanos<2_000_000_000L }
                                ?.speedKmh?.let { String.format(Locale.US,"%.1f",it/1.609344) } ?: "—",
                            gpsRate=recorder.lastRate?.timestampHz?.let { String.format(Locale.US,"%.1f",it) } ?: "—",
                            satellites=recorder.lastQuality?.satellites?.toString() ?: "—",
                            best=bestLapSeconds?.let { String.format(Locale.US,"%d:%06.3f",it.toInt()/60,it%60) } ?: "—",
                            gps=if(gpsClient!=null)"GPS · CONNECTED" else "GPS · OFF",
                            obd=if(obdClient!=null)"OBD · CONNECTED" else "OBD · OFF",
                            camera="EXT CAM · ${if(recorder.cameraStopUnconfirmed)"STOP UNCONFIRMED" else if(camera.state.linkLost)"LINK LOST" else if(camera.state.captureUncertain)"STATE UNKNOWN" else if(camera.state.recording)"RECORDING" else if(camera.state.connected)"READY" else "OFF"}  /  PHONE · ${if(phoneCamera?.state?.recording==true)"RECORDING" else if(phoneCamEnabled)"READY" else "OFF"}",
                            active=recorder.active,
                            stage=if(stageButton.visibility==View.VISIBLE)stageButton.text.toString() else null,
                            canStage=stageButton.isEnabled,sessions=sessionsButton.text.toString())
                    },
                    onTheme={ CockpitStyle.toggle(this@MainActivity) },
                    onSession={ sessionButtonClicked() },onTracks={ tracksClicked() },
                    onSessions={ sessionsClicked() },
                    onAnalyze={ startActivity(SectorAnalysisActivity.intent(this@MainActivity)) },
                    onSetup={ showSetup() },onStage={ stageNow() },
                    onResults={ autoSession?.let { showRunResults(it.dir) } ?: sessionsClicked() })
            }
        },LinearLayout.LayoutParams(-1,0,1.35f))
        mapPickRow=LinearLayout(this).apply {
            orientation=LinearLayout.HORIZONTAL;gravity=Gravity.CENTER_VERTICAL
            background=rounded(panel);visibility=View.GONE
        }
        page.addView(mapPickRow,LinearLayout.LayoutParams(-1,dp(48)))
        mapPickLabel=label("",11,cream)
        mapPickRow.addView(mapPickLabel,LinearLayout.LayoutParams(0,-1,1f))
        mapPickRow.addView(actionButton("SAVE").apply { setOnClickListener { useMapCenter() } },LinearLayout.LayoutParams(dp(65),dp(42)))
        mapPickRow.addView(actionButton("CANCEL").apply { setOnClickListener { cancelMapPick() } },LinearLayout.LayoutParams(dp(76),dp(42)))
        page.addView(label("GPS TRACK · LIVE POSITION",11,muted,true),rowHeight(30))
        map=WebView(this).apply {
            settings.javaScriptEnabled=true
            settings.domStorageEnabled=false
            settings.userAgentString="${settings.userAgentString} Citius/0.1"
            background=rounded(panel);clipToOutline=true
            webViewClient=object : WebViewClient() {
                override fun onPageFinished(view:WebView?,url:String?) {
                    mapReady=true
                    map.evaluateJavascript("setCockpitTheme(${cockpit.dark})",null)
                    lastFix?.let(::showOnMap)
                    if(mapPickTarget!=0)configureMapPick()
                    if(autoEngine!=null)updateMapCourse() else previewDraftCourse()
                }
            }
            loadUrl("file:///android_asset/map.html")
        }
        page.addView(map,LinearLayout.LayoutParams(-1,0,1f))
        return page
    }

    /** Equipment connections: GPS source, external camera, phone camera, OBD adapter. */
    private fun buildSetupPage(): LinearLayout {
        val page = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        page.addView(header, rowHeight(50))
        header.addView(label("Equipment setup", 22, cream, true), LinearLayout.LayoutParams(0, -1, 1f))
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

        // External camera
        val cameraPanel = panelLayout()
        content.addView(cameraPanel, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) })
        cameraStatus = label("", 12, muted)
        cameraStatus.setOnClickListener { showCameraDiagnostics() }
        val cameraRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        cameraPanel.addView(cameraStatus, rowHeight(28))
        cameraButton = actionButton("CONNECT CAMERA")
        cameraButton.setOnClickListener { cameraClicked() }
        cameraRow.addView(cameraButton, LinearLayout.LayoutParams(0, dp(42), 1f).apply {
            rightMargin = dp(6)
        })
        cameraRow.addView(actionButton("DIAG").apply { setOnClickListener { showCameraDiagnostics() } },
            LinearLayout.LayoutParams(dp(64), dp(42)))
        cameraPanel.addView(cameraRow, rowHeight(48))

        // Phone's built-in camera — records directly into DCIM/Citius.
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
        val coachingToggle = android.widget.CheckBox(this).apply {
            text = "Coaching PID set (faster RPM/throttle for the coach)"
            isChecked = getSharedPreferences("obd", MODE_PRIVATE).getBoolean("coaching_pids", true)
            setTextColor(muted)
            textSize = 11f
            setOnCheckedChangeListener { _, checked ->
                getSharedPreferences("obd", MODE_PRIVATE).edit().putBoolean("coaching_pids", checked).apply()
            }
        }
        obdPanel.addView(coachingToggle, rowHeight(30))

        // Cars: the active car's setup state and adjustables feed the coach.
        val carsPanel = panelLayout()
        content.addView(carsPanel, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) })
        val carRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        carStatus = label("CAR / NONE", 12, muted)
        carRow.addView(carStatus, LinearLayout.LayoutParams(0, -1, 1f))
        carRow.addView(actionButton("MANAGE").apply { setOnClickListener { showCarsDialog() } },
            LinearLayout.LayoutParams(dp(96), dp(32)))
        carsPanel.addView(carRow, rowHeight(40))
        carsPanel.addView(label("The active car's adjustable parts feed setup advice into session analysis.",
            11, muted), rowHeight(22))

        // AI coach: tier, model download state, and the AI on/off switch.
        val coachPanel = panelLayout()
        content.addView(coachPanel, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) })
        val coachRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        coachStatusText = label("AI COACH", 12, muted)
        coachStatusText.setOnClickListener {
            val order = listOf(null, Tier.C, Tier.D)
            val current = CoachRuntime.tierOverride(this)
            val next = order[(order.indexOf(current) + 1) % order.size]
            CoachRuntime.setTierOverride(this, next)
            CoachRuntime.closeModel()
            renderCoachPanel()
            message(when (next) {
                Tier.C -> "Coach tier override: smaller model (Qwen3 1.7B)."
                Tier.D -> "Coach tier override: rule-based tips only."
                else -> "Coach tier override cleared; the phone's tier is used."
            })
        }
        coachRow.addView(coachStatusText, LinearLayout.LayoutParams(0, -1, 1f))
        coachAiButton = actionButton("AI ON")
        coachAiButton.setOnClickListener {
            CoachRuntime.setAiEnabled(this, !CoachRuntime.aiEnabled(this))
            renderCoachPanel()
        }
        coachRow.addView(coachAiButton, LinearLayout.LayoutParams(dp(80), dp(32)))
        coachDownloadButton = actionButton("GET MODEL")
        coachDownloadButton.setOnClickListener { coachDownloadClicked() }
        coachRow.addView(coachDownloadButton, LinearLayout.LayoutParams(dp(110), dp(32)).apply {
            leftMargin = dp(6)
        })
        coachPanel.addView(coachRow, rowHeight(40))
        coachPanel.addView(label("On-device analysis of your runs; downloads once over Wi-Fi. Rule-based tips work without it.",
            11, muted), rowHeight(22))
        renderCarStatus()
        renderCoachPanel()
        return page
    }

    private fun requestPhoneCamPermissions() {
        val needed = buildList {
            add(Manifest.permission.CAMERA)
            add(Manifest.permission.RECORD_AUDIO)
            if (Build.VERSION.SDK_INT <= 28) add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        }.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (needed.isEmpty()) {
            enablePhoneCam()
        } else {
            pendingPhoneCamPermission = true
            requestPermissions(needed.toTypedArray(), PERMISSION_REQUEST)
        }
    }

    private fun hasPhoneCamPermissions(): Boolean =
        checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED &&
            (Build.VERSION.SDK_INT >= 29 ||
                checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED)

    private fun enablePhoneCam() {
        recorder.phoneCamEnabled = true
        getSharedPreferences("phonecam", MODE_PRIVATE).edit().putBoolean("enabled", true).apply()
        phonePreview.visibility = View.VISIBLE
        phoneCamera?.enable()
    }

    private fun disablePhoneCam() {
        recorder.phoneCamEnabled = false
        getSharedPreferences("phonecam", MODE_PRIVATE).edit().putBoolean("enabled", false).apply()
        phoneCamera?.disable()
        phonePreview.visibility = View.GONE
        renderPhoneCamera(phoneCamera?.state ?: PhoneCameraState())
    }

    private fun renderPhoneCamera(state: PhoneCameraState) {
        if (!::phoneStatus.isInitialized) return
        phoneStatus.text = "PHONE CAM / ${state.status}"
        phoneStatus.setTextColor(if (state.recording) accent else muted)
        phoneButton.text = if (state.enabled) "DISABLE" else "ENABLE"
        renderEquipment()
    }

    /** The main page's status row; details live on the setup page. */
    private fun renderEquipment() {
        if (!::gpsChip.isInitialized) return
        gpsChip.text = statusText("GPS", "" to if (gpsClient != null) lightReady else lightOff)
        obdChip.text = statusText("OBD", "" to if (obdClient != null) lightReady else lightOff)
        val ext = camera.state
        val extColor = when { ext.recording -> lightRec; ext.connected -> lightReady; else -> lightOff }
        val intRecording = phoneCamera?.state?.recording == true
        val intColor = when { intRecording -> lightRec; phoneCamEnabled -> lightReady; else -> lightOff }
        cameraLights.text = statusText("CAM", "EXT" to extColor, "INT" to intColor)
    }

    /** A title followed by one colored dot per named light. */
    private fun statusText(title: String, vararg lights: Pair<String, Int>) =
        SpannableStringBuilder("$title   ").apply {
            lights.forEach { (name, color) ->
                val start = length
                append("● ")
                setSpan(ForegroundColorSpan(color), start, start + 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                append(if (name.isEmpty()) "  " else "$name   ")
            }
        }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (screenBuilt && setupPage.visibility == View.VISIBLE) showMain() else super.onBackPressed()
    }

    // Logging session

    private fun startLog() = withRecordingPermissions { recorder.startLog() }

    private fun stopLog() = recorder.stopLog()

    private fun renderLog() {
        val saved = LogFileProvider.sessionsRoot(this).listFiles { it.isDirectory }?.size ?: 0
        sessionsButton.text = "SESSIONS ($saved)"
        val log = session
        if (log != null) {
            val seconds = (SystemClock.elapsedRealtimeNanos() - sessionStartNanos) / 1_000_000_000L
            logStatus.text = String.format(Locale.US, "LOGGING %d:%02d:%02d  |  %s (.csv)%s",
                seconds / 3600, seconds / 60 % 60, seconds % 60, log.dir.name,
                log.error?.let { "  |  $it" } ?: "")
            logStatus.setTextColor(accent)
        } else {
            logStatus.text = lastSavedSession?.let {
                "Saved $it (.csv) — open SESSIONS to export"
            } ?: "Not logging. START SESSION records unified .csv with camera/clock references."
            logStatus.setTextColor(muted)
        }
        if (recorder.cameraStopUnconfirmed) {
            logStatus.append("  |  CAMERA STOP UNCONFIRMED — logs saved; reconnect or stop the camera physically")
            logStatus.setTextColor(accent)
        }
    }

    private fun sessionsClicked() {
        // An armed session can expose its closed runs between recordings.
        val active = session?.dir ?: pendingRunClose?.dir
        val sessions = SessionStore.list(LogFileProvider.sessionsRoot(this))
            .filter { it.dir != active }
        if (sessions.isEmpty()) {
            message(
                if (session != null) "Only the active session exists; stop logging to manage it."
                else "No stored sessions yet. Start a session to record one."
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
                (if (it.videoCount == 0) "" else
                    "  + phone video ${SessionStore.formatSize(it.videoBytes)} (shared separately)") +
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
        if (dirs.any { it == session?.dir || it == autoSession?.dir || it == pendingRunClose?.dir }) {
            message("End the session before deleting it.")
            return
        }
        val names = dirs.take(10).joinToString("\n") { it.name } +
            if (dirs.size > 10) "\n…and ${dirs.size - 10} more" else ""
        AlertDialog.Builder(this)
            .setTitle("Delete ${dirs.size} session${if (dirs.size == 1) "" else "s"}?")
            .setMessage("This permanently removes:\n$names" +
                if (dirs.any { SessionStore.info(it).galleryVideos.isNotEmpty() })
                    "\n\nVideos in DCIM/Citius stay in your gallery." else "")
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
        if (dirs.any { it.name == lastSavedSession }) recorder.lastSavedSession = null
        renderLog()
        if (failed > 0) message("Could not delete $failed session${if (failed == 1) "" else "s"}.")
    }

    private fun showExportOptions(dir: File, allSessions: List<File>) {
        if (dir == session?.dir || dir == pendingRunClose?.dir) {
            message("Wait for the current run to finish saving before exporting it.")
            return
        }
        val csv = File(dir, "${dir.name}.csv")
        val actions = mutableListOf<Pair<String, () -> Unit>>()
        val info = SessionStore.info(dir)
        if (info.isAutocross) {
            val setupLog = SetupLog.file(dir).takeIf { it.isFile }
            val runCsvs = info.shareable.filter { it.name.endsWith(".csv") } + listOfNotNull(setupLog)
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
            val files = listOfNotNull(csv, File(dir, "clock.csv").takeIf { it.isFile },
                SetupLog.file(dir).takeIf { it.isFile })
            actions += "Share session CSV + clock (.ZIP)" to {
                shareSessionZip(dir, files, suffix = "csv", emailOnly = false, title = info.title)
            }
        }
        if (info.videoCount > 0) {
            actions += "Share phone video (${info.videoCount} .MP4)" to {
                shareSessionVideos(dir, info)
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
                setTextColor(cream); setBackgroundColor(panel); setPadding(24, 12, 24, 12)
            }
            AlertDialog.Builder(this)
                .setTitle("Rename ${dir.name}")
                .setView(input)
                .setPositiveButton("SAVE") { _, _ ->
                    if (dir == autoSession?.dir) { message("End the session before renaming it."); return@setPositiveButton }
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
    private fun shareSessionVideos(dir: File, info: SessionStore.Info) {
        val names = info.videos.filter { it.isFile }.map { it.name } + info.galleryVideos.map { it.name }
        sendShare(
            names.map { name ->
                ShareItem(
                    LogFileProvider.uriForFile(this, dir.name, name, "${dir.name}-$name"),
                    "${dir.name}-$name"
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

    private fun connectGps(device: BluetoothDevice) = recorder.connectGps(device)

    private fun connectInternalGps() = recorder.connectInternalGps()

    private fun showNmea(event: NmeaEvent) {
        when (event) {
            is NmeaEvent.Fix -> {
                val fix = event.value
                coordinates.text = String.format(Locale.US, "%.6f, %.6f", fix.latitude, fix.longitude)
                val rate = recorder.lastRate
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
                gpsStatus.text = "GPS / ${event.reason}"
            }
        }
    }

    private fun showOnMap(fix: GpsFix) {
        if (mapReady) map.evaluateJavascript("addGpsFix(${fix.latitude},${fix.longitude})", null)
    }

    private fun disconnectGps() = recorder.disconnectGps()

    // Autocross

    private fun sessionButtonClicked() {
        when {
            autoEngine != null -> confirmEndAutocross()
            session != null -> stopLog()
            else -> startSessionClicked()
        }
    }

    /** START SESSION: continue a stored session, or start a new one on a track or without one. */
    private fun startSessionClicked() {
        if (pendingRunClose != null) {
            message("A previous log is still finalizing; wait for the camera to settle.")
            return
        }
        if (camera.state.connected && (camera.state.recording || camera.state.busy)) {
            message("The camera is already recording or busy; a session cannot take control of it.")
            return
        }
        withRecordingPermissions {
            AlertDialog.Builder(this)
                .setTitle("Start session")
                .setItems(arrayOf("Continue existing session...", "New session...")) { _, which ->
                    if (which == 0) showResumePicker() else showTrackPicker()
                }
                .setNegativeButton("Cancel", null)
                .show()
        }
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
        // Tracks are bold white names; actions are accent-colored with a "+" so the two never read alike.
        val trackItems = tracks.map { t ->
            val label = SpannableStringBuilder(t.name)
            label.setSpan(StyleSpan(Typeface.BOLD), 0, label.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            label.setSpan(ForegroundColorSpan(cream), 0, label.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            label.setSpan(RelativeSizeSpan(1.1f), 0, label.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            fix?.let {
                val from = label.length
                label.append(String.format(Locale.US, "\n%.1f km to start",
                    SectorAnalysis.meters(GeoPoint(it.latitude, it.longitude),
                        t.course.start.center) / 1000))
                label.setSpan(ForegroundColorSpan(muted), from, label.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                label.setSpan(RelativeSizeSpan(0.8f), from, label.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            label as CharSequence
        }
        val actionItems = listOf("No track — log only", "New track day...", "New autocross course...").map {
            SpannableString("+  $it").apply {
                setSpan(ForegroundColorSpan(ACTION_BLUE), 0, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                setSpan(RelativeSizeSpan(0.9f), 0, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            } as CharSequence
        }
        val items = (trackItems + actionItems).toTypedArray()
        AlertDialog.Builder(this)
            .setTitle(if (tracks.isEmpty()) "No saved tracks — create one" else "Select track")
            .setItems(items) { _, index ->
                when {
                    index == tracks.size -> startLog()
                    index == tracks.size + 1 || index == tracks.size + 2 -> {
                        loadCourseDrafts()
                        showAutoSetup(lapping = index == tracks.size + 1, saveOnly = false)
                    }
                    else -> armFromTrack(tracks[index])
                }
            }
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
            .setTitle("Continue which session?")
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
    private fun resumeAutocross(info: SessionStore.Info) = recorder.resumeAutocross(info)

    /** Track management without a session: create, rename or delete a saved track. */
    private fun tracksClicked() {
        val tracks = TrackStore.list(filesDir)
        AlertDialog.Builder(this)
            .setTitle(if (tracks.isEmpty()) "No saved tracks" else "Tracks")
            .setItems((tracks.map { it.name } + "+  Create track...").toTypedArray()) { _, index ->
                if (index == tracks.size) chooseNewTrackType() else showTrackActions(tracks[index])
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun chooseNewTrackType() {
        AlertDialog.Builder(this)
            .setTitle("New track type")
            .setItems(arrayOf(
                "Track day — hot laps at Start/Finish",
                "Autocross — staging, start and finish gates")) { _, which ->
                loadCourseDrafts()
                showAutoSetup(lapping = which == 0, saveOnly = true)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showTrackActions(track: TrackStore.Track) {
        AlertDialog.Builder(this)
            .setTitle(track.name)
            .setItems(arrayOf("Rename", "Delete")) { _, which ->
                if (which == 0) renameTrack(track) else confirmDeleteTrack(track)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun renameTrack(track: TrackStore.Track) {
        val input = EditText(this).apply {
            hint = "Track name"
            setSingleLine(true)
            setText(track.name)
            selectAll()
            setTextColor(cream)
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle("Rename track")
            .setView(input)
            .setPositiveButton("SAVE", null)
            .setNegativeButton("Cancel", null)
            .show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            if (input.text.isNullOrBlank()) {
                input.error = "Enter a track name."
                return@setOnClickListener
            }
            runCatching { TrackStore.rename(track, input.text.toString()) }
                .onSuccess {
                    dialog.dismiss()
                    message("Track renamed to '${it.name}'.")
                    tracksClicked()
                }
                .onFailure { input.error = "Could not rename track: ${it.message}" }
        }
    }

    private fun confirmDeleteTrack(track: TrackStore.Track) {
        AlertDialog.Builder(this)
            .setMessage("Delete saved track '${track.name}'? Recorded sessions keep their own course copy.")
            .setPositiveButton("DELETE") { _, _ -> TrackStore.delete(track) }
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
        trackNameDraft = ""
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
        stagingDraft = GateDraft(width = p.getString("staging_width", "20")!!)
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

    private fun freshFix(): GpsFix? = recorder.freshFix()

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
        box.addView(label("At the physical gate, use GPS POSITION. If the GPS trail is offset from the map, place the gate across the trail and check its width.",
            11, muted))
        val useGps = actionButton("USE GPS POSITION")
        useGps.setOnClickListener {
            val fix = freshFix()
            if (fix == null) message("No GPS fix newer than 2 seconds; connect GPS or use the map.")
            else {
                draft.point = GeoPoint(fix.latitude, fix.longitude)
                captureDraftsFrom()
                showAutoSetup(setupLapping, setupSaveOnly)
            }
        }
        val useMap = actionButton("SET ON MAP")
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
    private var trackNameDraft = ""
    private var trackNameEdit: EditText? = null

    /** Reads the open setup dialog's text fields back into the drafts. */
    private fun captureDraftsFrom() {
        trackNameEdit?.text?.toString()?.trim()?.let { trackNameDraft = it }
        setupEdits["heading1"]?.text?.toString()?.trim()?.let { startDraft.heading = it }
        setupEdits["width1"]?.text?.toString()?.trim()?.let { startDraft.width = it }
        setupEdits["heading2"]?.text?.toString()?.trim()?.let { finishDraft.heading = it }
        setupEdits["width2"]?.text?.toString()?.trim()?.let { finishDraft.width = it }
        bufferEdit?.text?.toString()?.trim()?.let { bufferDraft = it }
    }

    private var setupSaveOnly = false

    /** [saveOnly] opens the gate editor just to store a track; no session is started. */
    private fun showAutoSetup(lapping: Boolean = false, saveOnly: Boolean = false) {
        setupLapping = lapping
        setupSaveOnly = saveOnly
        setupDialog?.dismiss()
        setupEdits.clear()
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(6), dp(12), dp(6))
        }
        content.addView(label("Track name", 12, cream, true))
        trackNameEdit = EditText(this).apply {
            hint = "e.g. Devens Lot"
            setSingleLine(true)
            setText(trackNameDraft)
            setTextColor(cream)
        }
        content.addView(trackNameEdit, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })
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
        val builder = AlertDialog.Builder(this)
            .setTitle(if (lapping) "New track day course" else "New autocross course")
            .setView(ScrollView(this).apply { addView(content) })
            .setPositiveButton(if (saveOnly) "SAVE TRACK" else "START SESSION", null)
            .setNegativeButton("Cancel", null)
        if (!saveOnly) builder.setNeutralButton("SAVE TRACK", null)
        setupDialog = builder.show()
        // Kept open on invalid input so the user can fix entries.
        setupDialog?.getButton(AlertDialog.BUTTON_POSITIVE)
            ?.setOnClickListener { if (saveOnly) saveTrackFromDrafts() else armFromDrafts() }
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
        val stagingRadius = stagingDraft.width.toDoubleOrNull()?.takeIf { it in 1.0..100.0 } ?: 20.0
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
        val track = saveDraftTrack(course) ?: return
        beginAutoSession(course, "track '${track.name}'", track.name)
    }

    /** SAVE TRACK in the setup dialog: name the course without starting a session. */
    private fun saveTrackFromDrafts() {
        val course = courseFromDrafts() ?: return
        val track = saveDraftTrack(course) ?: return
        setupDialog?.dismiss()
        saveCourseDrafts()
        message("Track saved as '${track.name}'. Pick it on the next START SESSION.")
    }

    private fun saveDraftTrack(course: Course): TrackStore.Track? {
        if (trackNameDraft.isBlank()) {
            trackNameEdit?.error = "Enter a track name."
            trackNameEdit?.requestFocus()
            return null
        }
        return runCatching { TrackStore.save(filesDir, trackNameDraft, course) }
            .onFailure { message("Could not save track: ${it.message}") }
            .getOrNull()
    }

    /** Creates the autocross session folder and arms the timing engine. */
    private fun beginAutoSession(course: Course, description: String, trackName: String?): Boolean {
        val started = recorder.beginAutoSession(course, description, trackName)
        if (started) {
            setupDialog?.dismiss()
            saveCourseDrafts()
        }
        return started
    }

    private fun confirmEndAutocross() {
        AlertDialog.Builder(this)
            .setTitle("End session?")
            .setMessage("The current run or lap (if any) is saved with its data so far and the session stops arming.")
            .setPositiveButton("END SESSION") { _, _ -> endAutocross() }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun endAutocross() = recorder.endAutocross()

    private fun arbiter(): CameraReconciler = recorder.arbiter()

    private fun stageNow() = recorder.stageNow()

    private var renderedServiceCourse: Course? = null

    private fun updateMapCourse() {
        renderedServiceCourse = autoEngine?.course
        showCourseOnMap(renderedServiceCourse)
    }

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
            "${draft.heading.toDoubleOrNull() ?: 0.0},${draft.width.toDoubleOrNull() ?: 10.0},false,$mapPickTarget," +
            (if (mapPickTarget == 1 && !setupLapping)
                "${stagingDraft.width.toDoubleOrNull() ?: 20.0},${bufferDraft.toDoubleOrNull() ?: 3.048}"
            else "null,3.048") + ")", null)
    }

    private fun cancelMapPick() {
        mapPickTarget = 0
        mapPickRow.visibility = View.GONE
        mapHiddenViews.forEach { (view, visibility) -> view.visibility = visibility }
        mapHiddenViews.clear()
        if (mapReady) map.evaluateJavascript("setPlacement(false)", null)
        showAutoSetup(setupLapping, setupSaveOnly)
    }

    private fun useMapCenter() {
        val target = mapPickTarget
        if (target == 0) return
        map.evaluateJavascript("gateSelection()") { value ->
            val parts = value?.removeSurrounding("\"")?.split(",")
            val selection = runCatching {
                require(parts?.size == 4 || parts?.size == 5)
                val draft = if (target == 1) startDraft else finishDraft
                draft.point = GeoPoint(parts!![0].toDouble(), parts[1].toDouble())
                draft.heading = parts[2]
                draft.width = parts[3]
                if (parts.size == 5 && target == 1) stagingDraft.width = parts[4]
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
        stageButton.isEnabled = engine?.state == AutocrossTiming.State.ARMED && pendingRunClose == null &&
            !recorder.cameraStopUnconfirmed && !camera.state.captureUncertain && !camera.state.linkLost
        autoPanel.visibility = if (engine != null) View.VISIBLE else View.GONE
        if (engine == null) {
            autoStatus.text = lastAutoResult ?: "No session — START SESSION to pick a track"
            autoStatus.setTextColor(muted)
            return
        }
        val lapping = engine.course.lapping
        stageButton.text = if (lapping) "START STINT" else "STAGE NOW"
        autoTitle.text = "● SESSION ACTIVE — ${autoSessionLabel ?: autoSession?.dir?.name ?: ""}"
        autoStatus.text = "${autoRunsCommitted} " +
            (if (lapping) "lap" else "run") + (if (autoRunsCommitted == 1) "" else "s") +
            " recorded — tap for results"
        autoStatus.setTextColor(muted)
        val state = engine.state
        val phase = when {
            recorder.cameraStopUnconfirmed -> "Session armed — next run waits for camera recovery; saved runs can be exported"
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
            else if (camera.state.linkLost) add("CAMERA LINK LOST")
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
        diagnosticCheckButton = action("CHECK CLOCK NOW") { recorder.camera.checkClock() }
        diagnosticSetButton = action("SET CAMERA TO PHONE TIME") { recorder.camera.synchronizeClock() }
        diagnosticWifiButton = action("USE WIFI TRANSPORT") { switchCameraToWifi() }
        action("RECORDING TEST UTILITY") { startActivity(Intent(this, CameraTestActivity::class.java)) }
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
            runCommand { recorder.camera.checkClock() }
        }
    }

    private fun updateCameraDiagnostics() {
        val target = cameraDiagnosticsText ?: return
        val state = camera.state
        val insta = recorder.activeInsta
        if (insta == null) {
            diagnosticCheckButton?.isEnabled = state.connected && !state.busy
            diagnosticSetButton?.isEnabled = state.connected && !state.busy && !state.recording && session == null && pendingRunClose == null
            diagnosticWifiButton?.isEnabled = false
            val transport = if (state.wifi) "Wi-Fi" else "Bluetooth"
            target.text = "GoPro HERO7 Black ($transport)\nStatus: ${state.status}\nSync: ${state.clockStatus}\n\nPhone local time is sent on connect and before recording (1 s API, logged to camera.csv). Outdoors, Citius Align uses embedded GoPro GPMF GPS UTC and 200 Hz gyroscope motion matching."
            return
        }
        diagnosticCheckButton?.isEnabled = state.connected && !state.busy
        diagnosticSetButton?.isEnabled = state.connected && !state.busy && !state.recording && session == null && pendingRunClose == null
        diagnosticWifiButton?.isEnabled = state.connected && !state.busy && !state.wifi && !state.recording && !state.captureUncertain
        val value = insta.diagnostic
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
            val checks = insta.diagnostics.size
            if (checks > 0) {
                append("Checks: $checks probes · ${insta.diagnostics.count { it.status == "measured" }} measured\n")
            }
            if (insta.optionReads.isNotEmpty()) {
                append("Clock options: ${insta.optionReads.size} reads\n")
            }
            append("\nEvery probe and option read is written to the session's event/clock logs; share them via EXPORT → diagnostic logs. Setting time is available only while idle.")
        }
    }

    /**
     * BLE bootstrap → camera AP credentials → join the AP (system shows the
     * one-time approval sheet) → bind our process to that network → SDK WiFi
     * device takes over the command channel.
     */
    private fun switchCameraToWifi() = recorder.switchCameraToWifi()

    private fun releaseWifiJoin() = recorder.releaseWifiJoin()

    private fun cameraClicked() {
        val state = camera.state
        when {
            state.connected -> {
                runCommand { recorder.disconnectCamera() }
            }
            state.scanning || state.busy -> Unit
            else -> AlertDialog.Builder(this)
                .setTitle("Connect external camera")
                .setItems(arrayOf(
                    "Insta360",
                    "GoPro HERO7 Black"
                )) { _, index ->
                    withPermissions(scanPermissions()) {
                        if (bluetoothAdapter() != null) runCommand {
                            if (index == 0) recorder.selectInsta().scan(::chooseCamera)
                            else recorder.scanGoPro(::chooseGoPro)
                        }
                    }
                }
                .setNegativeButton("Cancel", null).show()
        }
    }

    private fun chooseGoPro(devices: List<GoProDevice>) {
        if (devices.isEmpty()) {
            message("No GoPro camera found. Turn the HERO7 on with Wireless Connections enabled " +
                "(for first-time pairing, open Preferences → Connections → Connect Device → GoPro App)" +
                if (Build.VERSION.SDK_INT < 31) "; Android 9-11 also needs Location turned on." else ".")
            return
        }
        val names = devices.map {
            val paired = if (it.bonded) " (paired)" else ""
            "${it.name ?: "GoPro camera"}$paired\n${it.address}"
        }.toTypedArray()
        AlertDialog.Builder(this).setTitle("Select GoPro HERO7 Black")
            .setItems(names) { _, index -> runCommand { recorder.connectGoProBle(devices[index].address) } }
            .setNegativeButton("Cancel", null).show()
    }

    private fun chooseCamera(devices: List<BleDeviceCore>) {
        if (devices.isEmpty()) {
            message("No Insta360 camera found. Turn the camera on and keep it nearby" +
                if (Build.VERSION.SDK_INT < 31) "; Android 9-11 also needs Location turned on." else ".")
            return
        }
        val names = devices.map { "${it.name ?: "Unknown camera"}\n${it.address}" }.toTypedArray()
        AlertDialog.Builder(this).setTitle("Select Insta360 camera")
            .setItems(names) { _, index -> runCommand { recorder.selectInsta().connect(devices[index].address) } }
            .setNegativeButton("Cancel", null).show()
    }

    private fun renderCamera(state: CameraState) {
        cameraButton.text = when {
            state.connected -> "DISCONNECT CAMERA"
            state.scanning -> "SCANNING..."
            state.busy -> "CONNECTING..."
            else -> "CONNECT CAMERA"
        }
        val mode = if (state.linkLost) "LINK LOST" else if (state.recording) "REC" else "IDLE"
        val prefix = if (state.connected) "${state.name} | $mode | " else ""
        cameraStatus.text = "CAMERA / $prefix${state.status}" +
            if (state.connected) " | ${state.clockStatus}" else ""
        cameraStatus.setTextColor(if (state.recording || state.linkLost) accent else muted)
        updateCameraDiagnostics()
        renderEquipment()
    }

    // OBD

    private fun connectObd(device: BluetoothDevice) = recorder.connectObd(device)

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

    private fun disconnectObd() = recorder.disconnectObd()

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

    private fun connectPermissions(): Array<String> =
        if (Build.VERSION.SDK_INT >= 31) arrayOf(Manifest.permission.BLUETOOTH_CONNECT) else emptyArray()

    private fun scanPermissions(): Array<String> =
        if (Build.VERSION.SDK_INT >= 31) {
            arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        } else arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)

    private fun withPermissions(permissions: Array<String>, action: () -> Unit) {
        // Android 12+ requires requesting coarse and fine together for the precise-location dialog.
        val requested = if (Manifest.permission.ACCESS_FINE_LOCATION in permissions)
            (permissions.toList() + Manifest.permission.ACCESS_COARSE_LOCATION).distinct() else permissions.toList()
        val missing = requested.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isEmpty()) return action()
        pendingPermissionAction = action
        val prompt = if (Manifest.permission.ACCESS_FINE_LOCATION in missing) requested else missing
        requestPermissions(prompt.toTypedArray(), PERMISSION_REQUEST)
    }

    override fun onRequestPermissionsResult(code: Int, permissions: Array<String>, results: IntArray) {
        super.onRequestPermissionsResult(code, permissions, results)
        if (code == NOTIFICATION_REQUEST) {
            val action = pendingNotificationAction
            pendingNotificationAction = null
            action?.invoke() // Android permits an FGS even when notifications are denied.
            return
        }
        if (code != PERMISSION_REQUEST) return
        if (pendingPhoneCamPermission) {
            // Camera is required; the microphone is optional (video-only fallback).
            pendingPhoneCamPermission = false
            if (hasPhoneCamPermissions()) enablePhoneCam()
            else {
                disablePhoneCam()
                message(if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED)
                    "Phone camera recording needs the Camera permission."
                else "Saving phone videos to DCIM needs the Storage permission on Android 9.")
            }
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
            CockpitStyle.typography(this, heading, text.any { it.isDigit() })
        }

    private fun actionButton(text: String) = PressFeedbackButton(this).apply {
        this.text = text
        textSize = 11f
        setTextColor(cream)
        CockpitStyle.typography(this, true)
        isAllCaps = false
        setPadding(dp(4), 0, dp(4), 0)
    }

    private fun rounded(color: Int) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(14).toFloat()
        setStroke(dp(1), cockpit.outline)
    }

    private fun rowHeight(height: Int) = LinearLayout.LayoutParams(-1, dp(height))
    private fun dp(value: Int) = (value * resources.displayMetrics.density + 0.5f).toInt()

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        if (::recorder.isInitialized && recorder.listener === recordingListener) recorder.listener = null
        if (bound) unbindService(connection)
        if (screenBuilt) map.destroy()
        super.onDestroy()
    }

    companion object {
        private const val PERMISSION_REQUEST = 10
        private const val NOTIFICATION_REQUEST = 11
        /** Staged export zips older than this are pruned before each new export. */
        private const val ZIP_STALE_MS = 3_600_000L
    }
}
