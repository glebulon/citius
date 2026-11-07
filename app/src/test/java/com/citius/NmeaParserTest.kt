package com.citius

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NmeaParserTest {
    private fun sentence(body: String): String {
        val checksum = body.fold(0) { sum, char -> sum xor char.code }
        return "$" + body + "*" + "%02X".format(checksum)
    }

    @Test fun acceptsValidCoordinatesAndSpeed() {
        val line = sentence("GPRMC,131058.800,A,6100.1624,N,02425.1196,E,20.0,185.5,010126,,,A")
        val fix = (NmeaParser.parse(line, 123L) as NmeaEvent.Fix).value
        assertEquals(61.0027066667, fix.latitude, 0.000001)
        assertEquals(24.41866, fix.longitude, 0.000001)
        assertEquals(37.04, fix.speedKmh!!, 0.001)
        assertEquals(185.5, fix.courseDeg!!, 0.001)
        assertEquals("010126", fix.date)
        assertEquals(123L, fix.receivedNanos)
    }

    @Test fun acceptsXgps160ChecksumThatSkipsLeadingG() {
        // The XGPS160 XORs 'GP'-style sentences with the leading 'G' skipped.
        val body = "GPRMC,131058.800,A,6100.1624,N,02425.1196,E,20.0,185.5,010126,,,A"
        val quirky = "$" + body + "*" + "%02X".format(body.drop(1).fold(0) { sum, c -> sum xor c.code })
        assertTrue(NmeaParser.parse(quirky, 0) is NmeaEvent.Fix)
        // A GN-talkered sentence still needs the standard checksum.
        val gn = sentence("GNRMC,000000.1,A,0000.0000,N,00000.0000,E,0.0,,,")
        assertTrue(NmeaParser.parse(gn, 0) is NmeaEvent.Fix)
        val gnBody = gn.substring(1, gn.lastIndexOf('*'))
        val gnSkipG = "$" + gnBody + "*" + "%02X".format(gnBody.drop(1).fold(0) { s, c -> s xor c.code })
        assertTrue(NmeaParser.parse(gnSkipG, 0) is NmeaEvent.Invalid)
    }

    @Test fun rejectsCorruptNoFixAndOutOfRangeCoordinates() {
        val good = sentence("GNRMC,000000.1,A,0000.0000,N,00000.0000,E,0.0,,,")
        assertTrue(NmeaParser.parse(good.dropLast(2) + "00", 0) is NmeaEvent.Invalid)
        assertTrue(NmeaParser.parse(sentence("GNRMC,000000.1,V,0000.0000,N,00000.0000,E"), 0)
            is NmeaEvent.Invalid)
        assertTrue(NmeaParser.parse(sentence("GNRMC,000000.1,A,9100.0000,N,00000.0000,E"), 0)
            is NmeaEvent.Invalid)
        assertNull(NmeaParser.parse(sentence("GPGSV,1,1,00"), 0))
    }

    @Test fun tenHertzRequiresDistinctSubsecondGpsTimes() {
        val meter = GpsRateMeter()
        var rate: RateSnapshot? = null
        for (index in 0..40) {
            val seconds = index / 10
            val tenths = index % 10
            rate = meter.add(GpsFix(1.0, 2.0, null, "1200%02d.%d".format(seconds, tenths),
                index * 100_000_000L))
        }
        assertEquals(10.0, rate!!.messagesHz, 0.01)
        assertEquals(10.0, rate.timestampHz!!, 0.01)
        assertTrue(rate.verified10Hz)

        val repeated = GpsRateMeter()
        for (index in 0..40) {
            rate = repeated.add(GpsFix(1.0, 2.0, null, "120000.0", index * 100_000_000L))
        }
        assertFalse(rate!!.verified10Hz)
    }

    @Test fun parsesGgaQuality() {
        val event = NmeaParser.parse(
            sentence("GPGGA,131058.800,6100.1624,N,02425.1196,E,1,09,1.12,89.4,M,19.9,M,,"),
            0
        ) as NmeaEvent.Quality
        assertEquals(1, event.fixType)
        assertEquals(9, event.satellites)
        assertEquals(1.12, event.hdop!!, 0.001)
        assertEquals(89.4, event.altitudeMeters!!, 0.001)
    }
}
