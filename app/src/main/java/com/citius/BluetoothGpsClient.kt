package com.citius

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothSocket
import android.os.SystemClock
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.util.UUID

private val SERIAL_PORT = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")

interface GpsClient {
    fun connect()
    fun disconnect()
}

class BluetoothGpsClient(
    private val device: BluetoothDevice,
    private val onStatus: (String) -> Unit,
    private val onSentence: (String, Long) -> Unit
) : GpsClient {
    @Volatile private var active = false
    @Volatile private var socket: BluetoothSocket? = null
    private var worker: Thread? = null

    override fun connect() {
        if (active) return
        active = true
        worker = Thread({
            try {
                // SkyPro retries connect() every 5 s; the XGPS160 often drops the
                // first attempt while its SPP side is still coming up.
                var connection: BluetoothSocket? = null
                while (active && connection == null) {
                    try {
                        onStatus("Connecting to ${device.name ?: "GPS"}...")
                        BluetoothAdapter.getDefaultAdapter()?.cancelDiscovery()
                        val candidate = device.createInsecureRfcommSocketToServiceRecord(SERIAL_PORT)
                        socket = candidate
                        candidate.connect()
                        connection = candidate
                    } catch (error: IOException) {
                        runCatching { socket?.close() }
                        socket = null
                        if (active) {
                            onStatus("Connect failed (${error.message ?: "io error"}); retrying...")
                            Thread.sleep(5000)
                        }
                    }
                }
                if (connection == null) return@Thread
                // XGPS160 stays silent on SPP until the host sends a command, and a
                // frame sent before its link is ready is dropped. SkyPro waits 1.5 s
                // before its first firmware query; we re-send until bytes arrive.
                val input = BufferedInputStream(connection.inputStream, 1024)
                val kick = XgpsProtocol.command(XgpsProtocol.CMD_FIRMWARE_VERSION)
                var kicks = 0
                while (active && input.available() == 0 && kicks < 10) {
                    connection.outputStream.write(kick)
                    connection.outputStream.flush()
                    kicks++
                    val deadline = SystemClock.uptimeMillis() + 2000
                    while (active && input.available() == 0 && SystemClock.uptimeMillis() < deadline) {
                        Thread.sleep(50)
                    }
                }
                if (!active) return@Thread
                onStatus("GPS connected; waiting for valid NMEA RMC fixes")
                val line = ByteArrayOutputStream(128)
                while (active) {
                    val byte = input.read()
                    if (byte < 0) throw IOException("GPS connection closed")
                    if (byte == '\n'.code) {
                        if (line.size() > 0) {
                            onSentence(line.toString(StandardCharsets.US_ASCII.name()), SystemClock.elapsedRealtimeNanos())
                            line.reset()
                        }
                    } else if (byte != '\r'.code && line.size() < 256) {
                        line.write(byte)
                    }
                }
            } catch (error: Exception) {
                if (active) onStatus("GPS error: ${error.message ?: error.javaClass.simpleName}")
            } finally {
                active = false
                runCatching { socket?.close() }
                socket = null
                onStatus("GPS disconnected")
            }
        }, "gps-nmea").also { it.start() }
    }

    override fun disconnect() {
        active = false
        runCatching { socket?.close() }
        worker?.interrupt()
    }
}
