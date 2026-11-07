package com.citius

import java.util.ArrayDeque

data class GpsFix(
    val latitude: Double,
    val longitude: Double,
    val speedKmh: Double?,
    val utc: String,
    val receivedNanos: Long,
    val courseDeg: Double? = null,
    val altitudeMeters: Double? = null,
    val date: String? = null
)

sealed interface NmeaEvent {
    data class Fix(val value: GpsFix) : NmeaEvent
    data class Quality(
        val fixType: Int,
        val satellites: Int?,
        val hdop: Double?,
        val altitudeMeters: Double? = null
    ) : NmeaEvent
    data class Invalid(val reason: String, val raw: String? = null) : NmeaEvent
}

object NmeaParser {
    private val utcPattern = Regex("""\d{6}(\.\d+)?""")

    fun parse(raw: String, receivedNanos: Long): NmeaEvent? {
        val line = raw.trim()
        if (!line.startsWith("$") || line.length < 10) return null
        val kind = line.substring(3, 6)
        if (kind != "RMC" && kind != "GGA") return null
        val star = line.lastIndexOf('*')
        if (star != line.length - 3) return NmeaEvent.Invalid("Missing NMEA checksum", line)
        val expected = line.substring(star + 1).toIntOrNull(16)
            ?: return NmeaEvent.Invalid("Invalid NMEA checksum", line)
        // Standard NMEA checksum; the XGPS160 instead XORs 'GP'-style sentences
        // with the leading 'G' skipped, so accept that variant before rejecting.
        val actual = line.substring(1, star).fold(0) { sum, char -> sum xor char.code }
        if (expected != actual &&
            !(line.startsWith("\$GP") &&
                expected == line.substring(2, star).fold(0) { sum, char -> sum xor char.code })
        ) return NmeaEvent.Invalid("NMEA checksum mismatch", line)
        val fields = line.substring(1, star).split(',')

        if (kind == "GGA") {
            val quality = fields.getOrNull(6)?.toIntOrNull() ?: 0
            val altitude = if (quality > 0) {
                fields.getOrNull(9)?.toDoubleOrNull()?.takeIf { it.isFinite() }
            } else null
            return NmeaEvent.Quality(
                quality,
                fields.getOrNull(7)?.toIntOrNull(),
                fields.getOrNull(8)?.toDoubleOrNull(),
                altitude
            )
        }
        if (fields.size < 7 || fields[2] != "A") {
            return NmeaEvent.Invalid("GPS reports no valid position", line)
        }
        val utc = fields[1]
        if (!validUtc(utc)) return NmeaEvent.Invalid("Invalid GPS timestamp", line)
        val latitude = coordinate(fields[3], fields[4], 90)
        val longitude = coordinate(fields[5], fields[6], 180)
        if (latitude == null || longitude == null) {
            return NmeaEvent.Invalid("Coordinates outside valid range", line)
        }
        val knots = fields.getOrNull(7)?.toDoubleOrNull()
        val speed = knots?.takeIf { it.isFinite() && it >= 0 }?.times(1.852)
        val course = fields.getOrNull(8)?.toDoubleOrNull()?.takeIf { it.isFinite() && it in 0.0..360.0 }
        val date = fields.getOrNull(9)?.takeIf { it.length == 6 && it.all(Char::isDigit) }
        return NmeaEvent.Fix(GpsFix(latitude, longitude, speed, utc, receivedNanos, course, null, date))
    }

    private fun validUtc(value: String): Boolean {
        if (!utcPattern.matches(value)) return false
        return value.substring(0, 2).toInt() < 24 &&
            value.substring(2, 4).toInt() < 60 &&
            value.substring(4, 6).toInt() < 60
    }

    private fun coordinate(value: String, hemisphere: String, limit: Int): Double? {
        if (hemisphere !in listOf("N", "S", "E", "W")) return null
        if ((limit == 90 && hemisphere !in listOf("N", "S")) ||
            (limit == 180 && hemisphere !in listOf("E", "W"))) return null
        val degreesDigits = if (limit == 90) 2 else 3
        if (value.length < degreesDigits + 2) return null
        val degrees = value.take(degreesDigits).toIntOrNull() ?: return null
        val minutes = value.drop(degreesDigits).toDoubleOrNull() ?: return null
        if (!minutes.isFinite() || minutes !in 0.0..<60.0) return null
        val result = degrees + minutes / 60.0
        if (result > limit) return null
        return if (hemisphere == "S" || hemisphere == "W") -result else result
    }
}

data class RateSnapshot(val messagesHz: Double, val timestampHz: Double?, val verified10Hz: Boolean)

class GpsRateMeter {
    private val samples = ArrayDeque<Pair<Long, String>>()

    fun add(fix: GpsFix): RateSnapshot? {
        samples.addLast(fix.receivedNanos to fix.utc)
        while (samples.isNotEmpty() && samples.first.first < fix.receivedNanos - 5_000_000_000L) {
            samples.removeFirst()
        }
        if (samples.size < 2) return null
        val seconds = (samples.last.first - samples.first.first) / 1_000_000_000.0
        if (seconds <= 0) return null
        val messagesHz = (samples.size - 1) / seconds
        val timestampHz = if (samples.all { '.' in it.second }) {
            (samples.map { it.second }.distinct().size - 1) / seconds
        } else null
        return RateSnapshot(messagesHz, timestampHz, seconds >= 3 && (timestampHz ?: 0.0) >= 9.0)
    }
}
