package com.citius

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class XgpsProtocolTest {
    @Test fun buildsFirmwareVersionFrame() {
        // Same frame SkyPro sends 1.5 s after connect (cmd 27, no payload).
        assertArrayEquals(
            byteArrayOf(0x88.toByte(), 0xEE.toByte(), 0x01, 0x1B, 0x92.toByte()),
            XgpsProtocol.command(XgpsProtocol.CMD_FIRMWARE_VERSION)
        )
    }

    @Test fun checksumIsSumOfAllPrecedingBytes() {
        val frame = XgpsProtocol.command(XgpsProtocol.CMD_GET_SETTINGS)
        var sum = 0
        for (i in 0 until frame.size - 1) sum += frame[i].toInt()
        assertEquals(frame.last(), sum.toByte())
    }

    @Test fun carriesPayload() {
        val frame = XgpsProtocol.command(XgpsProtocol.CMD_SET_REFRESH_RATE, byteArrayOf(5))
        assertEquals(6, frame.size)
        assertEquals(0x02.toByte(), frame[2])
        assertEquals(5.toByte(), frame[4])
    }

    @Test fun rejectsOversizedPayload() {
        assertThrows(IllegalArgumentException::class.java) {
            XgpsProtocol.command(XgpsProtocol.CMD_GET_SETTINGS, ByteArray(247))
        }
    }
}
