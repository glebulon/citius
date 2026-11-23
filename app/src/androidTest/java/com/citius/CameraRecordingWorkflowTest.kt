package com.citius

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.os.SystemClock
import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Explicit opt-in hardware bench test. Requires an unlocked phone and idle Ace Pro.
 * Installs no replay hooks in the app. Fixture GPS is labeled in the saved session.
 * Run with instrumentation arguments cameraWorkflow=true and cameraAddress=<BLE MAC>.
 */
class CameraRecordingWorkflowTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private fun main(action: () -> Unit) = instrumentation.runOnMainSync(action)
    private fun await(label: String, seconds: Long = 40, condition: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + seconds * 1000
        while (SystemClock.elapsedRealtime() < deadline) {
            var ready = false
            main { ready = condition() }
            if (ready) return
            SystemClock.sleep(200)
        }
        fail("Timed out: $label")
    }

    @Test fun productionWorkflowRecordsSavesAndRecovers() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue("Explicit hardware opt-in required", args.getString("cameraWorkflow") == "true")
        val address = requireNotNull(args.getString("cameraAddress"))
        val context = instrumentation.targetContext
        context.startActivity(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        val bound = CountDownLatch(1)
        lateinit var service: SessionService
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, binder: IBinder) {
                service = (binder as SessionService.LocalBinder).service
                bound.countDown()
            }
            override fun onServiceDisconnected(name: ComponentName) = Unit
        }
        assertTrue(context.bindService(Intent(context, SessionService::class.java), connection, Context.BIND_AUTO_CREATE))
        assertTrue(bound.await(10, TimeUnit.SECONDS))
        var folder: File? = null
        var ownsSession = false
        var ownsManualLog = false
        try {
            main {
                check(!service.active) { "A user session is already active" }
                check(!service.phoneCamEnabled) { "Disable phone camera for this external-camera bench test" }
                // The dashboard can start internal GPS automatically. Never mix
                // real positions/timestamps with this labeled replay fixture.
                service.disconnectGps()
                service.lastFix = null
                service.lastFixNanos = 0
            }
            if (!service.camera.state.connected) {
                val scanned = CountDownLatch(1)
                var found = false
                main { service.selectInsta().scan { devices -> found = devices.any { it.address == address }; scanned.countDown() } }
                assertTrue(scanned.await(20, TimeUnit.SECONDS))
                assertTrue("Camera not advertised during scan; leave camera awake and idle", found)
                main { service.selectInsta().connect(address) }
            }
            await("camera connected") { service.camera.state.connected && !service.camera.state.busy }
            if (!service.camera.state.controlAvailable) {
                main { service.arbiter().onCameraState(false, service.camera.state.recording, false); service.arbiter().want(false) }
                await("camera recovery") { service.camera.state.controlAvailable && !service.camera.state.busy }
            }
            if (args.getString("cameraTransport") == "wifi") {
                main { service.switchCameraToWifi() }
                await("Android Wi-Fi approval and camera connection", 90) {
                    service.camera.state.wifi && service.camera.state.controlAvailable && !service.camera.state.busy
                }
            }
            fun verifyFailureRecovery() {
                var failedFolder: File? = null
                main {
                    service.startLog()
                    ownsManualLog = service.session != null
                    assertTrue("Failure-test production log opened", ownsManualLog)
                    failedFolder = service.session!!.dir
                }
                await("failure-test capture started") { service.camera.state.recording && !service.camera.state.busy }
                Log.i("CitiusWorkflowTest", "WAIT_POWER_OFF: turn camera off now; folder=$failedFolder")
                await("physical camera link lost", 300) { service.camera.state.linkLost }
                val stopAt = SystemClock.elapsedRealtime()
                main { service.stopLog() }
                await("telemetry released despite missing camera", 40) { !service.active }
                assertTrue(SystemClock.elapsedRealtime() - stopAt < 35_000)
                main { assertTrue(service.cameraStopUnconfirmed) }
                assertTrue(File(failedFolder, "events.log").readText().contains("CAMERA STOP UNCONFIRMED"))
                assertEquals("No extra Start may be sent on an uncertain idle report", 1,
                    File(failedFolder, "camera.csv").readLines().count { it.startsWith("startCapture,") })
                val info = SessionStore.info(failedFolder!!)
                assertTrue(info.hasData)
                assertTrue(info.shareable.isNotEmpty())
                // Exercise the actual export packager against the finalized log.
                val archive = File(context.cacheDir, "bench-camera-loss.zip")
                SessionExport.zip(info.name, info.shareable, archive)
                assertTrue(archive.length() > 0)
                Log.i("CitiusWorkflowTest", "PASS lost camera released/exported telemetry in ${SystemClock.elapsedRealtime() - stopAt}ms; WAIT_POWER_ON")
                await("camera reconnect after power on", 300) { service.camera.state.connected && !service.camera.state.linkLost && !service.camera.state.busy }
                main {
                    service.arbiter().onCameraState(false, service.camera.state.recording, service.camera.state.controlAvailable)
                    if (service.arbiter().failed) service.arbiter().retry() else service.arbiter().want(false)
                }
                await("explicit Stop clears recovery warning", 50) {
                    service.camera.state.controlAvailable && !service.camera.state.recording && !service.camera.state.busy && !service.cameraStopUnconfirmed
                }
                main { service.startLog(); assertNotNull(service.session) }
                await("new recording after recovery") { service.camera.state.recording && !service.camera.state.busy }
                SystemClock.sleep(1500)
                main { service.stopLog() }
                await("recovered recording saved", 40) { !service.active && service.camera.state.controlAvailable && !service.camera.state.recording }
                Log.i("CitiusWorkflowTest", "PASS recovery without force-close; new recording saved")
            }
            if (args.getString("cameraFailure") != "true") {
            val course = Course(
                TimingLine(GeoPoint(0.001, 0.0), 90.0),
                TimingLine(GeoPoint(0.001, 20.0 / 111320.0), 90.0),
                staging = GeoPoint(0.001, -30.0 / 111320.0), stagingRadiusMeters = 5.0)
            main {
                assertTrue(service.beginAutoSession(course, "synthetic hardware bench course", "BENCH SYNTHETIC GPS - NOT A DRIVING SESSION"))
                ownsSession = true
                folder = service.autoSession!!.dir
            }
            val feed = SessionService::class.java.getDeclaredMethod("handleAutoGpsEvent", NmeaEvent::class.java).apply { isAccessible = true }
            val utc = SimpleDateFormat("HHmmss.SSS", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }
            fun fix(x: Double, speed: Double) = main {
                val event = GpsFix(0.001, x / 111320.0, speed, utc.format(Date()), SystemClock.elapsedRealtimeNanos())
                service.lastFix = event
                service.lastFixNanos = event.receivedNanos
                feed.invoke(service, NmeaEvent.Fix(event))
                Log.i("CitiusWorkflowTest", "fix x=$x utc=${event.utc} engine=${service.autoEngine?.state} session=${service.session != null} camera=${service.camera.state}")
            }
            repeat(2) { index ->
                fix(-30.0, 0.0)
                await("run ${index + 1} capture started") {
                    service.session != null && service.camera.state.recording && !service.camera.state.busy && !service.arbiter().inFlight
                }
                main {
                    val before = service.camera.state
                    var rejected = false
                    try { service.disconnectCamera() } catch (_: IllegalStateException) { rejected = true }
                    assertTrue("Disconnect must reject active recording", rejected)
                    assertEquals(before.wifi, service.camera.state.wifi)
                    assertTrue(service.camera.state.controlAvailable)
                    assertTrue(service.camera.state.recording)
                }
                // Keep the fixture moving through both gates with realistic spacing.
                for (x in -25..35 step 5) {
                    SystemClock.sleep(500)
                    fix(x.toDouble(), 36.0)
                }
                await("run ${index + 1} finalized", 45) { service.session == null && service.pendingRunClose == null }
                main {
                    assertNotNull(service.autoEngine)
                    assertEquals(AutocrossTiming.State.ARMED, service.autoEngine!!.state)
                    assertEquals(index + 1, service.autoRunsCommitted)
                    assertFalse(service.camera.state.recording)
                    assertTrue(service.camera.state.controlAvailable)
                    assertFalse(service.cameraStopUnconfirmed)
                }
                val stem = "run-%03d".format(index + 1)
                val events = File(folder, "$stem-events.log").readText()
                val calls = File(folder, "$stem-camera.csv").readText()
                assertTrue(events.contains("capture finished"))
                assertTrue(events.contains("files=/"))
                assertTrue(calls.contains("startCapture"))
                assertTrue(calls.contains("stopCapture"))
                assertTrue(File(folder, "$stem.csv").length() > 0)
                Log.i("CitiusWorkflowTest", "RUN ${index + 1} PASS folder=$folder")
            }
            main { service.endAutocross() }
            await("session ended") { !service.active }
            Log.i("CitiusWorkflowTest", "PASS two automatic runs; session stayed armed between runs; $folder")
            var queuedFolder: File? = null
            main {
                service.startLog()
                ownsManualLog = service.session != null
                assertTrue("Manual log opened", ownsManualLog)
                queuedFolder = service.session!!.dir
                service.stopLog() // Same main-thread turn as Start; it must queue.
                assertNotNull(service.pendingRunClose)
            }
            await("queued Stop closes the manual log", 45) { !service.active && !service.camera.state.busy }
            main {
                assertFalse(service.camera.state.recording)
                assertTrue(service.camera.state.controlAvailable)
                assertFalse(service.cameraStopUnconfirmed)
            }
            val queuedCalls = File(queuedFolder, "camera.csv").readText()
            assertTrue(queuedCalls.contains("startCapture"))
            assertTrue(queuedCalls.contains("stopCapture"))
            assertTrue(File(queuedFolder, "events.log").readText().contains("capture finished"))
            Log.i("CitiusWorkflowTest", "PASS immediate queued Stop; recording saved; $queuedFolder")
            }
            if (args.getString("cameraFailure") in listOf("true", "all")) verifyFailureRecovery()
        } finally {
            main { if (ownsSession && service.autoEngine != null) service.endAutocross() }
            main { if (ownsManualLog && service.session != null) service.stopLog() }
            await("cleanup capture idle", 60) { !service.camera.state.busy && !service.camera.state.recording }
            context.unbindService(connection)
        }
    }
}
