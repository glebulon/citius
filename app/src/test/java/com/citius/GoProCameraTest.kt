package com.citius

import android.os.Looper
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
class GoProCameraTest {
    private var model = "HERO7 Black"
    private var serial = "test-camera"
    private var mode = 1
    private var subMode = 0
    private var encoding = 0
    private var busy = 0
    private var online = true
    private var loseStartReply = false
    private var dateTimeHex = "%1a%0b%17%11%13%3a"
    private val commands = mutableListOf<String>()
    private val timings = mutableListOf<Pair<String, Boolean>>()
    private val client = Hero7Protocol { path ->
        check(online) { "Wi-Fi unavailable" }
        when {
            path == "" -> """{"info":{"model_name":"$model","serial_number":"$serial"}}"""
            path == "/status" -> """{"status":{"8":$busy,"10":$encoding,"40":"$dateTimeHex","43":$mode,"44":$subMode}}"""
            path.startsWith("/command/setup/date_time?p=") -> {
                dateTimeHex = path.substringAfter("?p=")
                "{}"
            }
            else -> {
                commands += path
                when (path) {
                    "/command/sub_mode?mode=0&sub_mode=0" -> { mode = 0; subMode = 0 }
                    "/command/shutter?p=1" -> {
                        check(!loseStartReply) { "Lost shutter reply" }
                        encoding = 1
                    }
                    "/command/shutter?p=0" -> encoding = 0
                    else -> error("Unexpected request $path")
                }
                "{}"
            }
        }
    }
    private lateinit var camera: GoProCamera
    private lateinit var queue: CameraReconciler

    private fun connect(expected: String? = null) {
        camera = GoProCamera({ client }) { queue.onCameraState(it.busy, it.recording, it.controlAvailable) }
        camera.timing = CameraTimingSink { action, _, _, failure, _ -> timings += action to (failure == null) }
        queue = CameraReconciler({ camera.startRecording(afterAttempt = it) }, { camera.stopRecording(it) })
        camera.connect(expected)
        tick(1)
    }

    private fun tick(ms: Long) = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))

    @After fun close() { camera.close() }

    @Test fun stopQueuedDuringVideoModeSwitchWaitsForStartAndFinalization() {
        connect()
        assertTrue(camera.state.connected)
        queue.want(true)
        queue.want(false)
        tick(650)
        // The camera can still be flushing video after encoding ends.
        busy = 1
        tick(500)
        assertFalse(queue.satisfied)
        busy = 0
        tick(500)
        assertTrue(queue.satisfied)
        assertFalse(camera.state.recording)
        assertEquals(listOf("/command/sub_mode?mode=0&sub_mode=0", "/command/shutter?p=1",
            "/command/shutter?p=0"), commands)
        assertEquals(listOf(
            "setLocalTime" to true,
            "setLocalTime" to true,
            "startCapture" to true,
            "stopCapture" to true
        ), timings)
        camera.checkClock()
        tick(50)
        assertTrue(camera.state.clockStatus.startsWith("Camera local clock Δ ="))
    }

    @Test fun lostStartReplyAndIdlePollCannotDeclareSuccess() {
        mode = 0
        loseStartReply = true
        connect()
        queue.want(true)
        tick(2000)
        assertTrue(camera.state.captureUncertain)
        assertFalse(camera.state.controlAvailable)
        assertEquals(listOf("setLocalTime" to true, "setLocalTime" to true, "startCapture" to false), timings)
        queue.want(false)
        tick(500)
        assertTrue(queue.satisfied)
        assertTrue(camera.state.controlAvailable)
    }

    @Test fun differentCameraAfterLinkLossCannotReceiveShutterCommands() {
        connect()
        online = false
        tick(1600)
        assertTrue(camera.state.linkLost)
        online = true
        serial = "other-camera"
        tick(1600)
        queue.want(false)
        tick(500)
        assertTrue(camera.state.linkLost)
        assertTrue(commands.isEmpty())
    }

    @Test fun unsupportedModelIsRejectedBeforeAnyCommand() {
        model = "HERO7 Silver"
        connect()
        assertFalse(camera.state.connected)
        assertTrue(camera.state.status.contains("HERO7 Silver"))
        assertTrue(commands.isEmpty())
    }

    @Test fun invalidEncodingFlagCannotBeReadAsIdle() {
        encoding = 2
        connect()
        assertFalse(camera.state.connected)
        assertFalse(camera.state.controlAvailable)
    }

    @Test fun bleTransportWakesCameraSwitchesToVideoAndConfirmsStartAndStop() {
        val bleCommands = mutableListOf<Pair<Boolean, List<Int>>>()
        var closed = 0
        var wakeAttempts = 0
        var statusWakeAttempts = 0
        val bleProtocol = Hero7BleProtocol({ query, payload ->
            // Verify packet framing round-trip on every outbound payload.
            val reader = GoProPacketReader()
            val roundTrip = goProPackets(payload).mapNotNull(reader::accept).single()
            assertArrayEquals(payload, roundTrip)
            bleCommands += query to payload.map { it.toInt() and 255 }
            when (payload[0].toInt() and 255) {
                0x3c -> {
                    if (wakeAttempts++ < 2) byteArrayOf(0x3c, 1)
                    else {
                        fun field(bytes: ByteArray) = byteArrayOf(bytes.size.toByte()) + bytes
                        fun text(value: String) = field(value.encodeToByteArray())
                        byteArrayOf(0x3c, 0) +
                            field(byteArrayOf(0, 0, 0, 30)) +
                            text(model) +
                            text("0x05") +
                            text("HD7.01.01.90.00") +
                            text("") +
                            text("GP25080257") +
                            text("D4:32:60:11:22:33")
                    }
                }
                0x13 -> {
                    if (statusWakeAttempts++ == 0) byteArrayOf(0x13, 1)
                    else byteArrayOf(
                        0x13, 0,
                        8, 1, busy.toByte(),
                        10, 1, encoding.toByte(),
                        89, 1, (if (mode == 0 && subMode == 0) 12 else 16).toByte()
                    )
                }
                0x03 -> {
                    mode = 0; subMode = 0
                    byteArrayOf(0x03, 0)
                }
                0x0d -> byteArrayOf(0x0d, 0)
                0x0e -> byteArrayOf(0x0e, 0, 8, 0x07, 0xea.toByte(), 11, 23, 17, 20, 0, 1)
                0x01 -> {
                    encoding = payload[2].toInt()
                    byteArrayOf(0x01, 0)
                }
                else -> error("Unexpected BLE command ${payload[0]}")
            }
        }, onClose = { closed++ })

        camera = GoProCamera({ error("Wi-Fi should not be used") }) {
            queue.onCameraState(it.busy, it.recording, it.controlAvailable)
        }
        camera.timing = CameraTimingSink { action, _, _, failure, _ -> timings += action to (failure == null) }
        queue = CameraReconciler({ camera.startRecording(afterAttempt = it) }, { camera.stopRecording(it) })
        var scanned = emptyList<GoProDevice>()
        camera.scan({ done, _ ->
            done(listOf(GoProDevice("GoPro 0257", "AA:BB:CC:DD:EE:FF", bonded = true)))
            ({})
        }) { scanned = it }
        assertEquals(1, scanned.size)
        camera.connect(null) { bleProtocol }
        tick(900)
        assertTrue(camera.state.connected)
        assertFalse(camera.state.wifi)
        assertEquals("D43260112233", camera.cameraId)

        queue.want(true)
        tick(500)
        assertTrue(camera.state.recording)
        queue.want(false)
        tick(500)
        assertFalse(camera.state.recording)
        assertTrue(queue.satisfied)
        assertEquals(listOf(
            "setLocalTime" to true,
            "setLocalTime" to true,
            "startCapture" to true,
            "stopCapture" to true
        ), timings)
        assertTrue(bleCommands.contains(false to listOf(3, 1, 0, 1, 0)))
        assertTrue(bleCommands.contains(false to listOf(1, 1, 1)))
        assertTrue(bleCommands.contains(false to listOf(1, 1, 0)))
        camera.disconnect()
        assertEquals(1, closed)
    }

    @Test fun rejectedBleCameraClosesGattImmediately() {
        var closed = 0
        val wrongBle = object : Hero7Control {
            override suspend fun identify(): String = hero7CameraIdentity("HERO8 Black", "123", null)
            override suspend fun status() = Hero7Protocol.Status(false, false, 0, 0)
            override suspend fun selectVideo() = Unit
            override suspend fun shutter(start: Boolean) = Unit
            override fun close() { closed++ }
        }
        camera = GoProCamera({ client }) {}
        camera.connect(null) { wrongBle }
        tick(50)
        assertFalse(camera.state.connected)
        assertEquals(1, closed)
    }
}
