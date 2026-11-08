package com.citius

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothSocket
import android.os.SystemClock
import android.util.Log
import java.io.BufferedInputStream
import java.io.IOException
import java.util.UUID

private val SERIAL_PORT = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")
private const val TAG = "CitiusGps"

interface GpsClient {
    fun connect()
    fun disconnect()
}

class BluetoothGpsClient(
    private val device: BluetoothDevice,
    private val onStatus: (String) -> Unit,
    private val onSentence: (String, Long) -> Unit,
    private val onBytes: ((Long, Long, ByteArray, Int) -> Unit)? = null
) : GpsClient {
    @Volatile private var active = false
    @Volatile private var socket: BluetoothSocket? = null
    private var worker: Thread? = null
    private var keepAlive: Thread? = null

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
                val input = BufferedInputStream(connection.inputStream, 8192)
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
                // RaceChrono's RFCOMM workaround: a timed space write keeps the
                // XGPS160 link in active mode; without TX traffic the stream
                // collapses into ~500 ms batches with dropped 10 Hz epochs.
                val output = connection.outputStream
                keepAlive = Thread({
                    while (active) {
                        try {
                            output.write(' '.code)
                            output.flush()
                        } catch (error: IOException) {
                            break
                        }
                        try {
                            Thread.sleep(1000)
                        } catch (error: InterruptedException) {
                            break
                        }
                    }
                }, "gps-keepalive").also { it.start() }
                onStatus("GPS connected; waiting for valid NMEA RMC fixes")
                val framer = NmeaStreamFramer { sentence ->
                    if (onBytes != null) Log.d(TAG, "nmea $sentence")
                    onSentence(sentence, SystemClock.elapsedRealtimeNanos())
                }
                val buffer = ByteArray(4096)
                while (active) {
                    val before = SystemClock.elapsedRealtimeNanos()
                    val count = input.read(buffer)
                    val after = SystemClock.elapsedRealtimeNanos()
                    if (count < 0) throw IOException("GPS connection closed")
                    if (count == 0) continue
                    onBytes?.invoke(before, after, buffer, count)
                    if (onBytes != null) {
                        Log.d(TAG, "raw[$count] " + String(buffer, 0, count, Charsets.US_ASCII)
                            .replace("\r", "\\r").replace("\n", "\\n"))
                    }
                    for (i in 0 until count) framer.accept(buffer[i].toInt() and 0xff)
                }
            } catch (error: Exception) {
                if (active) onStatus("GPS error: ${error.message ?: error.javaClass.simpleName}")
            } finally {
                active = false
                keepAlive?.interrupt()
                keepAlive = null
                runCatching { socket?.close() }
                socket = null
                onStatus("GPS disconnected")
            }
        }, "gps-nmea").also { it.start() }
    }

    override fun disconnect() {
        active = false
        keepAlive?.interrupt()
        runCatching { socket?.close() }
        worker?.interrupt()
    }
}
