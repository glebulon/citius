package com.citius

import java.util.ArrayDeque

// Service 01 definitions and formulas follow https://en.wikipedia.org/wiki/OBD-II_PIDs.
// Bit-encoded/enumerated PIDs and PIDs without a published formula are not polled.

enum class PollRate(val intervalNanos: Long) {
    FAST(0L),
    SLOW(2_000_000_000L),
    STATIC(30_000_000_000L)
}

class ObdField(val label: String, val unit: String, val decimals: Int, val decode: (IntArray) -> Double?)

class ObdPid(val pid: Int, val bytes: Int, val rate: PollRate, val fields: List<ObdField>) {
    val command: String = "01%02X".format(pid)
    override fun toString() = "PID %02X".format(pid)
}

data class ObdValue(val field: ObdField, val value: Double)

private fun word(d: IntArray, i: Int = 0) = d[i] * 256 + d[i + 1]
private fun signed16(value: Int) = if (value >= 0x8000) value - 0x10000 else value
private fun percent(value: Int) = value * 100.0 / 255
private fun trim(value: Int) = value * 100.0 / 128 - 100
private fun lambda(d: IntArray) = word(d) * 2.0 / 65536
private fun bit(value: Int, index: Int) = (value shr index) and 1 == 1

object ObdPids {
    val all: List<ObdPid> = buildList {
        fun pid(pid: Int, bytes: Int, rate: PollRate, vararg fields: ObdField) =
            add(ObdPid(pid, bytes, rate, fields.toList()))
        fun f(label: String, unit: String, decimals: Int, decode: (IntArray) -> Double?) =
            ObdField(label, unit, decimals, decode)
        fun pct(label: String) = f(label, "%", 1) { percent(it[0]) }
        fun temp(label: String) = f(label, "°C", 0) { it[0] - 40.0 }
        fun torque(label: String, index: Int) = f(label, "%", 0) { it[index] - 125.0 }

        pid(0x04, 1, PollRate.FAST, pct("Engine load"))
        pid(0x05, 1, PollRate.SLOW, temp("Coolant temp"))
        listOf("STFT bank 1", "LTFT bank 1", "STFT bank 2", "LTFT bank 2").forEachIndexed { i, label ->
            pid(0x06 + i, 1, PollRate.SLOW, f(label, "%", 1) { trim(it[0]) })
        }
        pid(0x0A, 1, PollRate.SLOW, f("Fuel pressure", "kPa", 0) { it[0] * 3.0 })
        pid(0x0B, 1, PollRate.FAST, f("Intake MAP", "kPa", 0) { it[0].toDouble() })
        pid(0x0C, 2, PollRate.FAST, f("Engine speed", "rpm", 0) { word(it) / 4.0 })
        pid(0x0D, 1, PollRate.FAST, f("Vehicle speed", "km/h", 0) { it[0].toDouble() })
        pid(0x0E, 1, PollRate.FAST, f("Timing advance", "°", 1) { it[0] / 2.0 - 64 })
        pid(0x0F, 1, PollRate.SLOW, temp("Intake air temp"))
        pid(0x10, 2, PollRate.FAST, f("MAF air flow", "g/s", 2) { word(it) / 100.0 })
        pid(0x11, 1, PollRate.FAST, pct("Throttle position"))
        for (n in 1..8) {
            pid(0x13 + n, 2, PollRate.SLOW,
                f("O2 sensor $n voltage", "V", 3) { it[0] / 200.0 },
                f("O2 sensor $n STFT", "%", 1) { if (it[1] == 0xFF) null else trim(it[1]) })
        }
        pid(0x1F, 2, PollRate.SLOW, f("Run time since start", "s", 0) { word(it).toDouble() })
        pid(0x21, 2, PollRate.STATIC, f("Distance with MIL on", "km", 0) { word(it).toDouble() })
        pid(0x22, 2, PollRate.SLOW, f("Fuel rail press (rel)", "kPa", 1) { word(it) * 0.079 })
        pid(0x23, 2, PollRate.SLOW, f("Fuel rail gauge press", "kPa", 0) { word(it) * 10.0 })
        for (n in 1..8) {
            pid(0x23 + n, 4, PollRate.SLOW,
                f("O2 S$n lambda", "λ", 3) { lambda(it) },
                f("O2 S$n wide voltage", "V", 3) { word(it, 2) * 8.0 / 65536 })
        }
        pid(0x2C, 1, PollRate.SLOW, pct("Commanded EGR"))
        pid(0x2D, 1, PollRate.SLOW, f("EGR error", "%", 1) { trim(it[0]) })
        pid(0x2E, 1, PollRate.SLOW, pct("Commanded evap purge"))
        pid(0x2F, 1, PollRate.SLOW, pct("Fuel tank level"))
        pid(0x30, 1, PollRate.STATIC, f("Warm-ups since clear", "", 0) { it[0].toDouble() })
        pid(0x31, 2, PollRate.STATIC, f("Distance since clear", "km", 0) { word(it).toDouble() })
        pid(0x32, 2, PollRate.SLOW, f("Evap vapor pressure", "Pa", 2) { signed16(word(it)) / 4.0 })
        pid(0x33, 1, PollRate.SLOW, f("Barometric pressure", "kPa", 0) { it[0].toDouble() })
        for (n in 1..8) {
            pid(0x33 + n, 4, PollRate.SLOW,
                f("O2 S$n lambda", "λ", 3) { lambda(it) },
                f("O2 S$n current", "mA", 2) { word(it, 2) / 256.0 - 128 })
        }
        listOf("B1S1", "B2S1", "B1S2", "B2S2").forEachIndexed { i, sensor ->
            pid(0x3C + i, 2, PollRate.SLOW, f("Catalyst temp $sensor", "°C", 1) { word(it) / 10.0 - 40 })
        }
        pid(0x42, 2, PollRate.SLOW, f("Module voltage", "V", 2) { word(it) / 1000.0 })
        pid(0x43, 2, PollRate.FAST, f("Absolute load", "%", 1) { percent(word(it)) })
        pid(0x44, 2, PollRate.FAST, f("Commanded lambda", "λ", 3) { lambda(it) })
        pid(0x45, 1, PollRate.FAST, pct("Relative throttle"))
        pid(0x46, 1, PollRate.SLOW, temp("Ambient air temp"))
        pid(0x47, 1, PollRate.SLOW, pct("Abs throttle B"))
        pid(0x48, 1, PollRate.SLOW, pct("Abs throttle C"))
        pid(0x49, 1, PollRate.FAST, pct("Accel pedal D"))
        pid(0x4A, 1, PollRate.SLOW, pct("Accel pedal E"))
        pid(0x4B, 1, PollRate.SLOW, pct("Accel pedal F"))
        pid(0x4C, 1, PollRate.FAST, pct("Cmd throttle actuator"))
        pid(0x4D, 2, PollRate.STATIC, f("Run time with MIL on", "min", 0) { word(it).toDouble() })
        pid(0x4E, 2, PollRate.STATIC, f("Time since clear", "min", 0) { word(it).toDouble() })
        pid(0x4F, 4, PollRate.STATIC,
            f("Max lambda", "λ", 0) { it[0].toDouble() },
            f("Max O2 voltage", "V", 0) { it[1].toDouble() },
            f("Max O2 current", "mA", 0) { it[2].toDouble() },
            f("Max intake MAP", "kPa", 0) { it[3] * 10.0 })
        pid(0x50, 4, PollRate.STATIC, f("Max MAF air flow", "g/s", 0) { it[0] * 10.0 })
        pid(0x52, 1, PollRate.STATIC, pct("Ethanol fuel"))
        pid(0x53, 2, PollRate.SLOW, f("Abs evap vapor press", "kPa", 3) { word(it) / 200.0 })
        pid(0x54, 2, PollRate.SLOW, f("Evap vapor press wide", "Pa", 0) { signed16(word(it)).toDouble() })
        listOf("ST" to "B1/B3", "LT" to "B1/B3", "ST" to "B2/B4", "LT" to "B2/B4").forEachIndexed { i, (term, banks) ->
            val (first, second) = banks.split('/')
            pid(0x55 + i, 2, PollRate.SLOW,
                f("$term 2nd O2 trim $first", "%", 1) { trim(it[0]) },
                f("$term 2nd O2 trim $second", "%", 1) { trim(it[1]) })
        }
        pid(0x59, 2, PollRate.SLOW, f("Fuel rail abs press", "kPa", 0) { word(it) * 10.0 })
        pid(0x5A, 1, PollRate.FAST, pct("Relative accel pedal"))
        pid(0x5B, 1, PollRate.SLOW, pct("Hybrid battery life"))
        pid(0x5C, 1, PollRate.SLOW, temp("Engine oil temp"))
        pid(0x5D, 2, PollRate.SLOW, f("Injection timing", "°", 2) { word(it) / 128.0 - 210 })
        pid(0x5E, 2, PollRate.SLOW, f("Engine fuel rate", "L/h", 2) { word(it) / 20.0 })
        pid(0x61, 1, PollRate.FAST, torque("Driver demand torque", 0))
        pid(0x62, 1, PollRate.FAST, torque("Actual engine torque", 0))
        pid(0x63, 2, PollRate.STATIC, f("Reference torque", "N·m", 0) { word(it).toDouble() })
        pid(0x64, 5, PollRate.STATIC, torque("Torque idle", 0),
            torque("Torque point 1", 1), torque("Torque point 2", 2),
            torque("Torque point 3", 3), torque("Torque point 4", 4))
        pid(0x66, 5, PollRate.FAST,
            f("MAF sensor A", "g/s", 2) { if (bit(it[0], 0)) word(it, 1) / 32.0 else null },
            f("MAF sensor B", "g/s", 2) { if (bit(it[0], 1)) word(it, 3) / 32.0 else null })
        pid(0x67, 3, PollRate.SLOW,
            f("Coolant temp sensor 1", "°C", 0) { if (bit(it[0], 0)) it[1] - 40.0 else null },
            f("Coolant temp sensor 2", "°C", 0) { if (bit(it[0], 1)) it[2] - 40.0 else null })
        pid(0x68, 3, PollRate.SLOW,
            f("Intake air temp 1", "°C", 0) { if (bit(it[0], 0)) it[1] - 40.0 else null },
            f("Intake air temp 2", "°C", 0) { if (bit(it[0], 1)) it[2] - 40.0 else null })
        // Wikipedia writes (256D+E)/0.03125 but lists a 2047.96875 kPa max, which implies x0.03125.
        pid(0x70, 10, PollRate.FAST, f("Boost pressure 1", "kPa", 1) { word(it, 3) * 0.03125 })
        pid(0x8D, 1, PollRate.FAST, pct("Throttle position G"))
        pid(0x8E, 1, PollRate.STATIC, torque("Engine friction torque", 0))
        pid(0xA2, 2, PollRate.SLOW, f("Cylinder fuel rate", "mg/st", 2) { word(it) / 32.0 })
        pid(0xA4, 4, PollRate.FAST,
            f("Gear ratio", "", 3) { if (bit(it[0], 1)) word(it, 2) / 1000.0 else null })
        pid(0xA5, 4, PollRate.SLOW, f("DEF dosing", "%", 1) { if (bit(it[0], 0)) it[1] / 2.0 else null })
        pid(0xA6, 4, PollRate.STATIC, f("Odometer", "km", 1) {
            ((it[0].toLong() shl 24) or (it[1].toLong() shl 16) or (it[2].toLong() shl 8) or it[3].toLong()) / 10.0
        })
    }

    private val byPid = all.associateBy { it.pid }

    /**
     * Coaching PID set: the fast driving channels the coach needs (RPM, pedal,
     * throttle plate, OBD speed, gear ratio) plus the slow condition
     * temperatures. Dropping everything else roughly doubles the fast-channel
     * sample rate on a typical adapter.
     */
    val coaching = setOf(
        0x0C, // Engine speed
        0x0D, // Vehicle speed
        0x11, // Throttle position
        0x45, // Relative throttle
        0x49, // Accel pedal D
        0x4A, // Accel pedal E
        0x5A, // Relative accel pedal
        0x8D, // Throttle position G
        0xA4, // Gear ratio (bit-encoded)
        0x05, // Coolant temp
        0x0F, // Intake air temp
        0x46, // Ambient air temp
        0x5C  // Engine oil temp
    )

    fun forPid(pid: Int): ObdPid? = byPid[pid]

    fun decode(pid: ObdPid, response: String): List<ObdValue>? {
        val data = Elm327Response.data(response, pid.pid).firstOrNull { it.size >= pid.bytes } ?: return null
        val values = pid.fields.mapNotNull { field ->
            field.decode(data)?.takeIf { it.isFinite() }?.let { ObdValue(field, it) }
        }
        return values.ifEmpty { null }
    }

    fun rawBytes(pid: ObdPid, response: String): ByteArray {
        val data = Elm327Response.data(response, pid.pid).firstOrNull { it.size >= pid.bytes } ?: return ByteArray(0)
        return ByteArray(pid.bytes) { i -> (data[i] and 0xFF).toByte() }
    }

    /** Reconstructs standard SAE J1979 Mode 01 payload bytes when only decoded [values] were supplied. */
    fun encodeRaw(pid: ObdPid, values: List<ObdValue>): ByteArray {
        val v = values.firstOrNull()?.value ?: return ByteArray(0)
        if (!v.isFinite()) return ByteArray(0)
        fun u8(x: Double) = byteArrayOf(kotlin.math.round(x).toInt().coerceIn(0, 255).toByte())
        fun u16(x: Double): ByteArray {
            val w = kotlin.math.round(x).toInt().coerceIn(0, 65535)
            return byteArrayOf(((w ushr 8) and 0xFF).toByte(), (w and 0xFF).toByte())
        }
        return when (pid.pid) {
            0x04, 0x11, 0x2C, 0x2E, 0x2F, 0x45, 0x47, 0x48, 0x49, 0x4A, 0x4B, 0x4C, 0x52, 0x5A, 0x5B, 0x8D ->
                u8(v * 255.0 / 100.0)
            0x05, 0x0F, 0x46, 0x5C -> u8(v + 40.0)
            0x06, 0x07, 0x08, 0x09, 0x2D -> u8((v + 100.0) * 128.0 / 100.0)
            0x0A -> u8(v / 3.0)
            0x0B, 0x0D, 0x30, 0x33 -> u8(v)
            0x0C -> u16(v * 4.0)
            0x0E -> u8((v + 64.0) * 2.0)
            0x10 -> u16(v * 100.0)
            0x1F, 0x21, 0x31, 0x4D, 0x4E, 0x63 -> u16(v)
            0x42 -> u16(v * 1000.0)
            0x5E -> u16(v * 20.0)
            0x61, 0x62, 0x8E -> u8(v + 125.0)
            else -> ByteArray(0)
        }
    }
}

object Elm327Response {
    private val errors = listOf("NO DATA", "UNABLE TO CONNECT", "STOPPED", "BUFFER FULL", "BUS BUSY",
        "LV RESET", "ACT ALERT", "ERROR")
    private val frameIndex = Regex("^([0-9A-F]):\\s*(.*)$")
    private val hexBytes = Regex("([0-9A-F]{2})+")

    fun error(response: String): String? {
        for (line in response.uppercase().split('\r', '\n').map { it.trim() }) {
            if (line == "?") return "Command not understood"
            if (Regex("ERR\\d+").containsMatchIn(line) || errors.any { it in line }) return line
        }
        return null
    }

    /** Frames from all responding ECUs; CAN multi-frame ("0:", "1:", ...) replies are reassembled. */
    fun frames(response: String): List<IntArray> {
        val frames = mutableListOf<MutableList<Int>>()
        for (raw in response.uppercase().split('\r', '\n')) {
            val line = raw.trim()
            if (line.isEmpty()) continue
            val indexed = frameIndex.find(line)
            val hex = (indexed?.groupValues?.get(2) ?: line).replace(" ", "")
            if (!hexBytes.matches(hex)) continue
            val bytes = hex.chunked(2).map { it.toInt(16) }
            val index = indexed?.groupValues?.get(1)?.toInt(16)
            if (index != null && index > 0 && frames.isNotEmpty()) frames.last().addAll(bytes)
            else frames.add(bytes.toMutableList())
        }
        return frames.map { it.toIntArray() }
    }

    /** Data bytes (after the 41/PID header) of each Service 01 reply for [pid]. */
    fun data(response: String, pid: Int): List<IntArray> =
        frames(response).filter { it.size >= 2 && it[0] == 0x41 && it[1] == pid }
            .map { it.copyOfRange(2, it.size) }

    fun supportedPids(response: String, base: Int): Set<Int> {
        val supported = sortedSetOf<Int>()
        for (data in data(response, base)) {
            if (data.size < 4) continue
            for (i in 0 until 32) {
                if ((data[i / 8] shr (7 - i % 8)) and 1 == 1) supported += base + i + 1
            }
        }
        return supported
    }
}

class ObdRateMeter(private val windowNanos: Long = 5_000_000_000L) {
    private val times = ArrayDeque<Long>()

    fun add(nanos: Long): Double? {
        times.addLast(nanos)
        while (times.first < nanos - windowNanos) times.removeFirst()
        if (times.size < 2) return null
        val seconds = (times.last - times.first) / 1_000_000_000.0
        return if (seconds > 0) (times.size - 1) / seconds else null
    }
}

/** Round-robins FAST PIDs; SLOW/STATIC PIDs are interleaved (at most every other request) when due. */
class ObdScheduler(pids: Collection<ObdPid>, private val clock: () -> Long) {
    private val fast = pids.filter { it.rate == PollRate.FAST }.toMutableList()
    private val timed = LinkedHashMap<ObdPid, Long>().apply {
        pids.filter { it.rate != PollRate.FAST }.forEach { put(it, Long.MIN_VALUE) }
    }
    private var fastIndex = 0
    private var lastWasTimed = false

    val isEmpty: Boolean get() = fast.isEmpty() && timed.isEmpty()

    fun next(): ObdPid? {
        val now = clock()
        if (!(lastWasTimed && fast.isNotEmpty())) {
            val due = timed.entries.filter { it.value <= now }.minByOrNull { it.value }
            if (due != null) {
                due.setValue(now + due.key.rate.intervalNanos)
                lastWasTimed = true
                return due.key
            }
        }
        lastWasTimed = false
        if (fast.isEmpty()) return null
        fastIndex %= fast.size
        return fast[fastIndex++]
    }

    fun remove(pid: ObdPid) {
        fast.remove(pid)
        timed.remove(pid)
    }
}
