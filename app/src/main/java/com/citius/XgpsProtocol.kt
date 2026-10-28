package com.citius

/**
 * Dual XGPS binary command channel, recovered from SkyPro 3.8.7
 * (com.namsung.xgps160) decompilation.
 *
 * Frames written to the SPP socket have the layout:
 *   0x88 0xEE | len = payload.size + 1 | cmd | payload... | checksum
 * where checksum is the 8-bit sum of every preceding byte in the frame.
 * Responses use the same framing; NMEA text and these frames are
 * interleaved on the same stream.
 */
object XgpsProtocol {
    const val CMD_STREAM_STOP = 0x0A
    const val CMD_STREAM_RESUME = 0x0B
    const val CMD_GET_SETTINGS = 0x14
    const val CMD_FIRMWARE_VERSION = 0x1B
    const val CMD_COLD_START = 0x2C
    const val CMD_SET_REFRESH_RATE = 0x47
    const val CMD_SET_POWER_GPS = 0x48
    const val CMD_SET_POWER_BT = 0x49
    const val CMD_SET_STREAM_MODE = 0x64
    const val CMD_GET_STREAM_MODE = 0x65

    /** Device emits this frame when it is about to drop the link; expect a reconnect. */
    val DISCONNECT_FRAME = byteArrayOf(0xFF.toByte(), 0x55, 0x02, 0x00, 0xEE.toByte(), 0x10)

    fun command(cmd: Int, payload: ByteArray = ByteArray(0)): ByteArray {
        require(cmd in 0..255) { "cmd out of range: $cmd" }
        require(payload.size <= 246) { "payload too large: ${payload.size}" }
        val frame = ByteArray(payload.size + 5)
        frame[0] = 0x88.toByte()
        frame[1] = 0xEE.toByte()
        frame[2] = (payload.size + 1).toByte()
        frame[3] = cmd.toByte()
        payload.copyInto(frame, 4)
        var sum = 0
        for (i in 0 until frame.size - 1) sum += frame[i].toInt()
        frame[frame.size - 1] = sum.toByte()
        return frame
    }
}
