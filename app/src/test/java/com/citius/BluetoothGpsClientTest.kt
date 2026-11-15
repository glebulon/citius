package com.citius

import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothSocket
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.util.concurrent.CopyOnWriteArrayList
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever

class BluetoothGpsClientTest {
    private fun sentence(time: String): String {
        val body = "GPRMC,$time,A,4235.6183,N,07105.3403,W,20.0,90.0,061126,,,A"
        return "$" + body + "*" + "%02X".format(body.fold(0) { sum, ch -> sum xor ch.code })
    }

    private fun awaitStatus(statuses: List<String>, needle: String, timeoutMs: Long = 10_000) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (statuses.any { it.contains(needle) }) return
            Thread.sleep(10)
        }
        throw AssertionError("Timed out waiting for status '$needle'; saw $statuses")
    }

    private fun device(stream: InputStream): Pair<BluetoothDevice, BluetoothSocket> {
        val socket = mock<BluetoothSocket>()
        whenever(socket.inputStream).thenReturn(stream)
        whenever(socket.outputStream).thenReturn(ByteArrayOutputStream())
        val device = mock<BluetoothDevice>()
        whenever(device.name).thenReturn("XGPS160")
        whenever(device.createInsecureRfcommSocketToServiceRecord(any())).thenReturn(socket)
        return device to socket
    }

    @Test fun readsNmeaSentencesThenReportsDisconnectWhenTheSocketEnds() {
        val nmea = sentence("213240.100") + "\r\n" + sentence("213240.200") + "\r\n"
        val (device, socket) = device(ByteArrayInputStream(nmea.toByteArray(Charsets.US_ASCII)))
        val statuses = CopyOnWriteArrayList<String>()
        val sentences = CopyOnWriteArrayList<String>()
        val bytes = CopyOnWriteArrayList<Int>()

        val client = BluetoothGpsClient(device, statuses::add, { s, _ -> sentences += s },
            { _, _, buf, count -> bytes += count })

        client.connect()
        awaitStatus(statuses, "GPS disconnected")

        verify(socket).connect()
        assertEquals(listOf(sentence("213240.100"), sentence("213240.200")), sentences)
        assertTrue(statuses.any { it.contains("Connecting to XGPS160") })
        assertTrue(statuses.any { it.contains("GPS connected") })
        assertTrue(statuses.any { it.contains("GPS error") })
        assertTrue(bytes.isNotEmpty())
    }

    @Test fun disconnectStopsAWorkerThatIsStillStreaming() {
        val endless = object : InputStream() {
            override fun read() = ' '.code
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (len == 0) return 0
                b[off] = ' '.code.toByte()
                return 1
            }
            override fun available() = 1
        }
        val (device, _) = device(endless)
        val statuses = CopyOnWriteArrayList<String>()
        val client = BluetoothGpsClient(device, statuses::add, { _, _ -> })

        client.connect()
        awaitStatus(statuses, "GPS connected")
        client.connect() // Second call is a no-op while active.
        client.disconnect()
        awaitStatus(statuses, "GPS disconnected")
        client.disconnect() // Safe to call again.
    }

    @Test fun retriesWhenConnectFails() {
        val socket = mock<BluetoothSocket>()
        whenever(socket.connect()).thenThrow(java.io.IOException("refused"))
        val device = mock<BluetoothDevice>()
        whenever(device.createInsecureRfcommSocketToServiceRecord(any())).thenReturn(socket)
        val statuses = CopyOnWriteArrayList<String>()
        val client = BluetoothGpsClient(device, statuses::add, { _, _ -> })

        client.connect()
        awaitStatus(statuses, "retrying")
        client.disconnect()
    }
}
