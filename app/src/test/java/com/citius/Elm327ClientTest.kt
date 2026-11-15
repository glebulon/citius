package com.citius

import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothSocket
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever

class Elm327ClientTest {
    /** A scripted ELM327 on the other end of a pipe pair: answers each `...\r` command. */
    private class FakeAdapter(val responses: MutableMap<String, String>) {
        val clientInput = PipedInputStream(64 * 1024)
        val clientOutput = PipedOutputStream()
        private val adapterInput = PipedInputStream(clientOutput)
        private val adapterOutput = PipedOutputStream(clientInput)
        private val thread = Thread({
            val command = StringBuilder()
            try {
                while (true) {
                    val c = adapterInput.read()
                    if (c < 0) break
                    if (c == '\r'.code) {
                        val response = responses[command.toString()]
                            ?: "?" // Adapter echoes '?' for unknown commands.
                        adapterOutput.write((response + "\r>").toByteArray(Charsets.US_ASCII))
                        adapterOutput.flush()
                        command.setLength(0)
                    } else command.append(c.toChar())
                }
            } catch (error: java.io.IOException) {
                // Client hung up.
            }
        }, "fake-elm327").apply { isDaemon = true; start() }
    }

    private fun device(adapter: FakeAdapter): BluetoothDevice {
        val socket = mock<BluetoothSocket>()
        whenever(socket.inputStream).thenReturn(adapter.clientInput)
        whenever(socket.outputStream).thenReturn(adapter.clientOutput)
        val device = mock<BluetoothDevice>()
        whenever(device.name).thenReturn("OBDLink")
        whenever(device.createRfcommSocketToServiceRecord(any())).thenReturn(socket)
        return device
    }

    private class Probe : Elm327Client.Listener {
        val statuses = CopyOnWriteArrayList<String>()
        val samples = CopyOnWriteArrayList<ObdSample>()
        val unavailable = CopyOnWriteArrayList<Pair<Int, String>>()
        val connected = CountDownLatch(1)
        val disconnected = CountDownLatch(1)
        var info: ObdAdapterInfo? = null
        override fun onStatus(status: String) {
            statuses += status
            if (status == "OBD disconnected") disconnected.countDown()
        }
        override fun onConnected(info: ObdAdapterInfo) {
            this.info = info
            connected.countDown()
        }
        override fun onSample(sample: ObdSample) { samples += sample }
        override fun onPidUnavailable(pid: ObdPid, reason: String) { unavailable += pid.pid to reason }
    }

    private fun healthyResponses() = mutableMapOf(
        "ATZ" to "ELM327 v1.5",
        "ATE0" to "OK", "ATL0" to "OK", "ATS0" to "OK", "ATH0" to "OK", "ATSP0" to "OK",
        // Supports exactly PID 0x0C (engine speed) and 0x0D (vehicle speed).
        "0100" to "41 00 00 18 00 00",
        "ATDP" to "ISO 15765-4 (CAN 11/500)",
        "010C" to "41 0C 1A F8", // 0x1AF8 / 4 = 1726 rpm
        "010D" to "41 0D 64"    // 100 km/h
    )

    @Test fun initializesDiscoversPidsAndStreamsSamples() {
        val listener = Probe()
        val client = Elm327Client(device(FakeAdapter(healthyResponses())), listener)

        client.connect()
        assertTrue("never connected; statuses=${listener.statuses}",
            listener.connected.await(15, TimeUnit.SECONDS))
        assertEquals("ELM327 v1.5", listener.info?.adapter)
        assertEquals("ISO 15765-4 (CAN 11/500)", listener.info?.protocol)
        assertEquals(listOf(0x0C, 0x0D), listener.info?.pids?.map { it.pid })

        val deadline = System.currentTimeMillis() + 15_000
        while (listener.samples.isEmpty() && System.currentTimeMillis() < deadline) Thread.sleep(10)
        assertTrue("no samples; statuses=${listener.statuses}", listener.samples.isNotEmpty())
        val sample = listener.samples.first()
        assertEquals("Engine speed", sample.values.single().field.label)
        assertEquals(1726.0, sample.values.single().value, 1e-9)
        assertTrue(sample.rawBytes.isNotEmpty())

        client.connect() // Already active: a no-op, not a second worker.
        client.disconnect()
        assertTrue(listener.disconnected.await(15, TimeUnit.SECONDS))
        assertEquals("OBD disconnected", listener.statuses.last())
    }

    @Test fun ecuSilenceRetriesDiscoveryAndBadRepliesRetirePids() {
        val responses = healthyResponses()
        responses["0100"] = "NO DATA"
        responses["010C"] = "NO DATA"
        responses["010D"] = "NO DATA"
        val adapter = FakeAdapter(responses)
        val listener = Probe()
        val client = Elm327Client(device(adapter), listener)

        client.connect()
        val deadline = System.currentTimeMillis() + 15_000
        while (!listener.statuses.any { it.contains("No ECU response") } &&
            System.currentTimeMillis() < deadline) Thread.sleep(10)
        assertTrue("discovery never reported silence; statuses=${listener.statuses}",
            listener.statuses.any { it.contains("No ECU response") })

        // Ignition "comes on": discovery succeeds on the next retry.
        adapter.responses["0100"] = "41 00 00 18 00 00"
        assertTrue("never connected; statuses=${listener.statuses}",
            listener.connected.await(15, TimeUnit.SECONDS))

        // Every poll gets NO DATA; both PIDs are retired after 5 failures each.
        val retireDeadline = System.currentTimeMillis() + 20_000
        while (listener.unavailable.size < 2 && System.currentTimeMillis() < retireDeadline) Thread.sleep(20)
        assertEquals(setOf(0x0C, 0x0D), listener.unavailable.map { it.first }.toSet())
        assertTrue(listener.unavailable.all { it.second.isNotEmpty() })
        assertTrue("worker never gave up; statuses=${listener.statuses}",
            listener.disconnected.await(15, TimeUnit.SECONDS))
        client.disconnect()
    }
}
