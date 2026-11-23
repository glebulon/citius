package com.citius

import android.Manifest
import android.app.Activity
import android.content.ComponentName
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.io.File

/** Visible bench controls; ADB entry is exported only by the debug manifest. */
class CameraTestActivity : Activity() {
    private var recorder: SessionService? = null
    private var bound = false
    private val handler = Handler(Looper.getMainLooper())
    private lateinit var status: TextView
    private lateinit var trace: TextView
    private lateinit var argument: EditText
    private var pendingCommand: Intent? = null
    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            recorder = (binder as SessionService.LocalBinder).service
            consumeCommand()
            render()
        }
        override fun onServiceDisconnected(name: ComponentName) { recorder = null; render() }
    }
    private val tick = object : Runnable {
        override fun run() { render(); handler.postDelayed(this, 500) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        CockpitStyle.prepare(this)
        super.onCreate(savedInstanceState)
        val style = CockpitStyle(this)
        style.applyWindow(this)
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val pad = (16 * resources.displayMetrics.density).toInt()
            setPadding(pad, pad, pad, pad)
            setBackgroundColor(style.background)
        }
        fun label(text: String) = TextView(this).apply {
            this.text = text; setTextColor(style.text); textSize = 14f
            box.addView(this)
        }
        label("EXTERNAL CAMERA RECORDING TEST").textSize = 22f
        label("Compare reported recording state with the camera screen. Insta360 minimal mode disables GPS injection, preview and clock traffic. Stop can queue behind Start. END TEST saves logs after stop, with a 30-second limit.")
        status = label("Connecting to recorder…")
        fun button(title: String, action: () -> Unit) {
            box.addView(PressFeedbackButton(this).apply { text = title; setOnClickListener { action() } })
        }
        fun command(title: String, name: String) = button(title) { send(name) }
        command("OPEN TEST LOG", "open")
        command("SCAN INSTA360 CAMERAS", "scan")
        command("SCAN GOPRO CAMERAS (BLE)", "gopro-scan")
        argument = EditText(this).apply {
            hint = "Camera address, observation, or off for an option"
            setTextColor(style.text); setHintTextColor(style.muted)
            box.addView(this)
        }
        command("CONNECT INSTA360 ADDRESS (BLE)", "connect")
        command("CONNECT HERO7 (BLE)", "gopro-ble")
        command("CONNECT HERO7 (JOIN CAMERA WI-FI FIRST)", "gopro")
        command("START RECORDING", "start")
        command("STOP RECORDING", "stop")
        command("RETRY FAILED COMMAND", "retry")
        command("STATUS", "status")
        command("MINIMAL PROFILE", "minimal")
        command("PRODUCTION PROFILE", "production")
        command("GPS INJECTION ON / off", "gps")
        command("PREVIEW ON / off (WiFi)", "preview")
        command("CLOCK TRAFFIC ON / off", "clocks")
        command("PERIODIC POLLING OFF", "no-poll")
        command("PERIODIC POLLING ON", "poll")
        command("USE WIFI TRANSPORT", "wifi")
        command("DISCONNECT FOR BLE RECONNECT", "ble")
        command("LOG CAMERA OBSERVATION", "note")
        command("END TEST AND SAVE", "end")
        command("SAVE NOW (CAMERA STOP MAY BE UNCONFIRMED)", "save")
        button("SHARE SAVED TEST LOGS") { shareLogs() }
        trace = label("")
        trace.setTextIsSelectable(true)
        setContentView(ScrollView(this).apply { addView(box) })
        // Restoring an activity must not replay a shutter command.
        if (savedInstanceState == null) pendingCommand = intent
        bound = bindService(Intent(this, SessionService::class.java), connection, BIND_AUTO_CREATE)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        pendingCommand = intent
        consumeCommand()
    }

    private fun consumeCommand() {
        val service = recorder ?: return
        val value = pendingCommand ?: return
        pendingCommand = null
        if (applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE == 0) return
        val command = value.getStringExtra("command") ?: return
        val argument = value.getStringExtra("argument_b64")?.let {
            runCatching { String(android.util.Base64.decode(it, android.util.Base64.DEFAULT), Charsets.UTF_8) }.getOrDefault("")
        } ?: value.getStringExtra("argument").orEmpty()
        service.cameraTestCommand(command, argument,
            value.getStringExtra("request_id").orEmpty())
    }

    private fun send(command: String) {
        val permissions = mutableListOf(Manifest.permission.ACCESS_FINE_LOCATION)
        if (Build.VERSION.SDK_INT >= 31) permissions += listOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        if (Build.VERSION.SDK_INT >= 33) permissions += Manifest.permission.POST_NOTIFICATIONS
        val missing = permissions.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isNotEmpty()) {
            requestPermissions(missing.toTypedArray(), 1)
            status.text = "Grant permissions, then tap the command again."
            return
        }
        recorder?.cameraTestCommand(command, argument.text.toString().trim())
        render()
    }

    private fun render() {
        status.text = recorder?.cameraTestStatus() ?: "Recorder unavailable"
        trace.text = recorder?.cameraTestLines?.joinToString("\n").orEmpty()
    }

    private fun shareLogs() {
        val service = recorder ?: return
        if (service.cameraTestLog != null) { status.text = "End or save the test before sharing."; return }
        val dir = service.lastCameraTestPath?.let(::File) ?: run { status.text = "No saved test yet"; return }
        status.text = "Preparing test archive…"
        Thread {
            val result = runCatching {
                val zip = File(LogFileProvider.exportStagingDir(this), "${dir.name}.zip")
                SessionExport.zip(dir.name, dir.listFiles()?.toList().orEmpty(), zip)
                LogFileProvider.uriForZip(this, zip.name, zip.name)
            }
            runOnUiThread {
                result.onSuccess { uri ->
                    startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply {
                        type = "application/zip"
                        putExtra(Intent.EXTRA_STREAM, uri)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }, "Share camera test logs"))
                }.onFailure { status.text = "Export failed: ${it.message}" }
            }
        }.start()
    }

    override fun onStart() { super.onStart(); handler.post(tick) }
    override fun onStop() { handler.removeCallbacks(tick); super.onStop() }
    override fun onDestroy() { if (bound) unbindService(connection); super.onDestroy() }
}
