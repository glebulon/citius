package com.citius

import kotlinx.coroutines.delay

/** The GATT transport exchanges complete, unframed payloads on the command and query channels. */
internal class Hero7BleProtocol(
    private val exchange: suspend (Boolean, ByteArray) -> ByteArray,
    private val onClose: () -> Unit = {}
) : Hero7Control {
    override fun close() = onClose()

    override suspend fun identify(): String {
        // A newly connected or waking camera can report that the command is not ready yet.
        // Retry only read-only queries, never a shutter command.
        val command = byteArrayOf(0x3c)
        var reply = exchange(false, command)
        for (attempt in 1..6) {
            if (reply.size < 2 || reply[0] != command[0] || reply[1] == 0.toByte()) break
            delay(300)
            reply = exchange(false, command)
        }
        checkReply(command[0], reply)
        val fields = mutableListOf<String>()
        var offset = 2
        while (offset < reply.size) {
            val size = reply[offset++].toInt() and 255
            check(size <= reply.size - offset) { "Truncated GoPro hardware information" }
            fields.add(reply.decodeToString(offset, offset + size).trimEnd('\u0000'))
            offset += size
        }
        check(fields.size >= 5) { "Incomplete GoPro hardware information" }
        return hero7CameraIdentity(fields[1], fields[4], fields.getOrNull(6))
    }

    override suspend fun status(): Hero7Protocol.Status {
        val ids = byteArrayOf(8, 10, 43, 44, 89)
        val command = byteArrayOf(0x13) + ids
        var reply = exchange(true, command)
        for (attempt in 1..3) {
            if (reply.size < 2 || reply[0] != command[0] || reply[1] == 0.toByte()) break
            delay(200)
            reply = exchange(true, command)
        }
        checkReply(command[0], reply)
        val values = mutableMapOf<Int, Int>()
        var offset = 2
        while (offset < reply.size) {
            check(reply.size - offset >= 2) { "Truncated GoPro status field" }
            val id = reply[offset++]
            val size = reply[offset++].toInt() and 255
            check(size <= reply.size - offset) { "Truncated GoPro status value" }
            if (id in ids) {
                check(size in 1..4) { "Invalid GoPro status size for $id" }
                var value = 0
                for (index in offset until offset + size) value = (value shl 8) or (reply[index].toInt() and 255)
                check(value >= 0 && values.put(id.toInt(), value) == null) { "Invalid GoPro status $id" }
            }
            offset += size
        }
        fun required(id: Int) = values[id] ?: error("GoPro did not report status $id")
        fun flag(id: Int) = when (required(id)) {
            0 -> false
            1 -> true
            else -> error("Invalid GoPro status $id")
        }
        val mode = values[43]
        val subMode = values[44]
        val flatMode = values[89]
        val (resolvedMode, resolvedSubMode) = when {
            mode != null && subMode != null -> mode to subMode
            flatMode != null -> if (flatMode == 12) 0 to 0 else 1 to 0
            else -> error("GoPro did not report capture mode")
        }
        return Hero7Protocol.Status(flag(10), flag(8), resolvedMode, resolvedSubMode)
    }

    override suspend fun selectVideo() = command(byteArrayOf(3, 1, 0, 1, 0))

    override suspend fun shutter(start: Boolean) = command(byteArrayOf(1, 1, if (start) 1 else 0))

    override suspend fun readLocalDateTime(): Hero7DateTime {
        val reply = exchange(false, byteArrayOf(0x0e))
        checkReply(0x0e, reply)
        check(reply.size >= 10 && (reply[2].toInt() and 255) >= 7) { "Truncated GoPro BLE date_time" }
        val year = ((reply[3].toInt() and 255) shl 8) or (reply[4].toInt() and 255)
        return Hero7DateTime(
            year,
            reply[5].toInt() and 255,
            reply[6].toInt() and 255,
            reply[7].toInt() and 255,
            reply[8].toInt() and 255,
            reply[9].toInt() and 255
        )
    }

    override suspend fun writeLocalDateTime(value: Hero7DateTime) = command(
        byteArrayOf(
            0x0d, 7,
            (value.year shr 8).toByte(), value.year.toByte(),
            value.month.toByte(), value.day.toByte(),
            value.hour.toByte(), value.minute.toByte(), value.second.toByte()
        )
    )

    private suspend fun command(payload: ByteArray) {
        checkReply(payload[0], exchange(false, payload))
    }

    private fun checkReply(id: Byte, reply: ByteArray) {
        check(reply.size >= 2 && reply[0] == id) { "Unexpected GoPro reply for command $id" }
        check(reply[1] == 0.toByte()) { "GoPro command $id returned error ${reply[1].toInt() and 255}" }
    }
}

/** A camera's serial is shared by BLE hardware information and Wi-Fi gpControl. */
internal fun hero7CameraIdentity(model: String, serial: String?, apMac: String?): String {
    check(model.trim().equals("HERO7 Black", ignoreCase = true)) { "Expected HERO7 Black, found $model" }
    serial?.trim()?.takeIf { it.isNotEmpty() && !it.equals("null", ignoreCase = true) }?.let { return it }
    val mac = apMac?.trim()?.replace(":", "")?.replace("-", "")?.uppercase()
    check(mac != null && mac.matches(Regex("[0-9A-F]{12}"))) { "GoPro did not return its camera identity" }
    return mac
}
