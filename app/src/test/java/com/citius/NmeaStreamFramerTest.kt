package com.citius

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class NmeaStreamFramerTest {
    private fun sentence(time: String): String {
        val body = "GPRMC,$time,A,4235.6183,N,07105.3403,W,20.0,90.0,061126,,,A"
        return "$" + body + "*" + "%02X".format(body.fold(0) { sum, ch -> sum xor ch.code })
    }
    @Test fun binaryPacketsWithNewlinesAndDollarSignsDoNotCorruptFollowingFixes() {
        val first = sentence("213240.100")
        val fake = sentence("213240.200") // Must never escape a binary payload as a GPS fix.
        val last = sentence("213240.300")
        val binary = XgpsProtocol.command(XgpsProtocol.CMD_FIRMWARE_VERSION,
            ("\n$fake\r\n").toByteArray(Charsets.US_ASCII))
        val emitted = mutableListOf<String>()
        val framer = NmeaStreamFramer(emitted::add)
        val stream = (first + "\r\n").toByteArray() + binary + (last + "\r\n").toByteArray()
        stream.forEach { framer.accept(it.toInt() and 255) }
        assertEquals(listOf(first, last), emitted)
        assertTrue(emitted.all { NmeaParser.parse(it, 1) is NmeaEvent.Fix })
    }
    @Test fun resynchronizesAfterNoisePartialAndOversizedSentences() {
        val good = sentence("213240.100")
        val emitted = mutableListOf<String>()
        val framer = NmeaStreamFramer(emitted::add)
        val stream = "noise without newline" + "$" + "broken sentence" + good + "\r\n" +
            "$" + "x".repeat(300) + "\r\n" + good + "\n"
        stream.toByteArray().forEach { framer.accept(it.toInt() and 255) }
        assertEquals(listOf(good, good), emitted)
    }
    @Test fun falseBinaryPrefixDoesNotSwallowTheNextDollarSign() {
        val good = sentence("213240.100")
        val emitted = mutableListOf<String>()
        val framer = NmeaStreamFramer(emitted::add)
        framer.accept(0x88)
        (good + "\n").toByteArray().forEach { framer.accept(it.toInt() and 255) }
        assertEquals(listOf(good), emitted)
    }
}
