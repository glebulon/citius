package com.citius

import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothSocket
import android.os.SystemClock
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.util.UUID

data class ObdSample(
    val pid: ObdPid,
    val values: List<ObdValue>,
    val receivedNanos: Long,
    val latencyMs: Double,
    val hz: Double?,
    val rawBytes: ByteArray = ByteArray(0)
)

data class ObdAdapterInfo(val adapter: String, val protocol: String, val pids: List<ObdPid>)

class NoEcuResponseException(message: String) : IOException(message)

sealed interface ObdRead {
    data class Values(val values: List<ObdValue>, val rawBytes: ByteArray = ByteArray(0)) : ObdRead
    data class Failed(val reason: String) : ObdRead
}

/** ELM327 command protocol, independent of the Bluetooth transport. */
class Elm327Session(private val send: (command: String, timeoutMs: Long) -> String) {
    fun initialize(): String {
        val reset = send("ATZ", 4000)
        for (setup in listOf("ATE0", "ATL0", "ATS0", "ATH0", "ATSP0")) {
            val response = send(setup, 3000)
            if ("?" in response) throw IOException("Adapter rejected $setup")
        }
        return reset.split('\r', '\n').map { it.trim() }.firstOrNull { "ELM" in it.uppercase() } ?: "ELM327"
    }

    /** Queries PIDs 00, 20, 40, ... and returns every supported Service 01 PID from any ECU. */
    fun discoverSupported(): Set<Int> {
        val supported = sortedSetOf<Int>()
        var base = 0x00
        while (base <= 0xE0) {
            // The first request triggers protocol search, which can take several seconds.
            val response = send("01%02X".format(base), if (base == 0) 15000 else 3000)
            val found = Elm327Response.supportedPids(response, base)
            if (base == 0 && found.isEmpty()) {
                throw NoEcuResponseException(Elm327Response.error(response) ?: "no reply to 0100")
            }
            supported += found
            if (base + 0x20 !in supported) break
            base += 0x20
        }
        return supported
    }

    fun protocol(): String = send("ATDP", 2000).split('\r', '\n').map { it.trim() }
        .firstOrNull { it.isNotEmpty() } ?: "unknown"

    fun read(pid: ObdPid): ObdRead {
        val response = send(pid.command, 2000)
        val values = ObdPids.decode(pid, response)
        return if (values != null) ObdRead.Values(values, ObdPids.rawBytes(pid, response))
        else ObdRead.Failed(Elm327Response.error(response) ?: "unexpected reply")
    }
}

class Elm327Client(
    private val device: BluetoothDevice,
    private val listener: Listener,
    private val pidFilter: ((ObdPid) -> Boolean)? = null
) {
    interface Listener {
        fun onStatus(status: String)
        fun onConnected(info: ObdAdapterInfo)
        fun onSample(sample: ObdSample)
        fun onPidUnavailable(pid: ObdPid, reason: String)
    }

    @Volatile private var active = false
    @Volatile private var socket: BluetoothSocket? = null
    private var worker: Thread? = null

    fun connect() {
        if (active) return
        active = true
        worker = Thread({
            try {
                listener.onStatus("Connecting to ${device.name ?: "ELM327"}...")
                val connection = device.createRfcommSocketToServiceRecord(SERIAL_PORT_UUID)
                socket = connection
                connection.connect()
                if (!active) return@Thread
                val session = Elm327Session { text, timeout -> command(connection, text, timeout) }
                listener.onStatus("Initializing ELM327...")
                val adapter = session.initialize()
                val supported = discover(session) ?: return@Thread
                val pids = ObdPids.all.filter { it.pid in supported }
                    .filter { pidFilter?.invoke(it) ?: true }
                if (pids.isEmpty()) throw IOException("ECU reports no decodable Service 01 PIDs")
                val info = ObdAdapterInfo(adapter, session.protocol(), pids)
                listener.onConnected(info)
                listener.onStatus("${info.adapter} | ${info.protocol} | ${pids.size} PIDs")
                poll(session, pids)
            } catch (error: Exception) {
                if (active) listener.onStatus("OBD error: ${error.message ?: error.javaClass.simpleName}")
            } finally {
                active = false
                runCatching { socket?.close() }
                socket = null
                listener.onStatus("OBD disconnected")
            }
        }, "obd-elm327").also { it.start() }
    }

    fun disconnect() {
        active = false
        runCatching { socket?.close() }
        worker?.interrupt()
    }

    private fun discover(session: Elm327Session): Set<Int>? {
        while (active) {
            listener.onStatus("Searching for OBD protocol and supported PIDs...")
            try {
                return session.discoverSupported()
            } catch (error: NoEcuResponseException) {
                listener.onStatus("No ECU response (${error.message}). Is the ignition on? Retrying...")
                Thread.sleep(3000)
            }
        }
        return null
    }

    private fun poll(session: Elm327Session, pids: List<ObdPid>) {
        val scheduler = ObdScheduler(pids) { SystemClock.elapsedRealtimeNanos() }
        val meters = HashMap<ObdPid, ObdRateMeter>()
        val failures = HashMap<ObdPid, Int>()
        while (active) {
            val pid = scheduler.next()
            if (pid == null) {
                Thread.sleep(20)
                continue
            }
            val started = SystemClock.elapsedRealtimeNanos()
            when (val result = session.read(pid)) {
                is ObdRead.Values -> {
                    val received = SystemClock.elapsedRealtimeNanos()
                    failures.remove(pid)
                    val hz = meters.getOrPut(pid) { ObdRateMeter() }.add(received)
                    listener.onSample(
                        ObdSample(pid, result.values, received, (received - started) / 1e6, hz, result.rawBytes)
                    )
                }
                is ObdRead.Failed -> {
                    val count = (failures[pid] ?: 0) + 1
                    failures[pid] = count
                    if (count >= MAX_CONSECUTIVE_FAILURES) {
                        scheduler.remove(pid)
                        listener.onPidUnavailable(pid, result.reason)
                        if (scheduler.isEmpty) throw IOException("No PIDs are responding")
                    }
                }
            }
        }
    }

    private fun command(connection: BluetoothSocket, text: String, timeoutMs: Long): String {
        val input = connection.inputStream
        val buffer = ByteArray(256)
        while (input.available() > 0) input.read(buffer, 0, minOf(input.available(), buffer.size))
        connection.outputStream.write("$text\r".toByteArray(StandardCharsets.US_ASCII))
        connection.outputStream.flush()
        val response = StringBuilder()
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        // Bluetooth sockets have no read timeout, so poll available() against the deadline.
        while (active && SystemClock.elapsedRealtime() < deadline) {
            val available = input.available()
            if (available == 0) {
                Thread.sleep(2)
                continue
            }
            val count = input.read(buffer, 0, minOf(available, buffer.size))
            if (count < 0) throw IOException("Adapter closed the connection")
            for (i in 0 until count) {
                val char = (buffer[i].toInt() and 0xFF).toChar()
                if (char == '>') return response.toString()
                if (response.length < 4096) response.append(char)
            }
        }
        throw IOException("No ELM327 prompt after $text")
    }

    companion object {
        private val SERIAL_PORT_UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")
        private const val MAX_CONSECUTIVE_FAILURES = 5
    }
}
