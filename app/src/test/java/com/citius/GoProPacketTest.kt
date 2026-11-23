package com.citius

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class GoProPacketTest {
    @Test fun shutterFitsOneLegacyPacket() {
        assertArrayEquals(byteArrayOf(3, 1, 1, 1), goProPackets(byteArrayOf(1, 1, 1)).single())
    }

    @Test fun fragmentedMessagesRoundTripAcrossHeaderAndSequenceBoundaries() {
        for (length in listOf(1, 19, 20, 31, 32, 255, 256, 400, 8191)) {
            val payload = ByteArray(length) { it.toByte() }
            val packets = goProPackets(payload)
            val reader = GoProPacketReader()
            packets.dropLast(1).forEach { assertNull(reader.accept(it)) }
            assertArrayEquals(payload, reader.accept(packets.last()))
        }
    }

    @Test fun acceptsIndependentExtendedResponseVector() {
        val reader = GoProPacketReader()
        assertNull(reader.accept(byteArrayOf(0x40, 0, 5, 0x3c, 0)))
        assertArrayEquals(byteArrayOf(0x3c, 0, 2, 0, 50),
            reader.accept(byteArrayOf(0x80.toByte(), 2, 0, 50)))
    }

    @Test fun rejectsDroppedPacketAndMalformedLengths() {
        val reader = GoProPacketReader()
        assertNull(reader.accept(byteArrayOf(0x20, 5, 0x3c, 0)))
        assertThrows(IllegalArgumentException::class.java) { reader.accept(byteArrayOf(0x81.toByte(), 1)) }
        assertThrows(IllegalArgumentException::class.java) { reader.accept(byteArrayOf(0x40, 1)) }
        assertThrows(IllegalArgumentException::class.java) { reader.accept(byteArrayOf(1, 0, 0)) }
    }
}
