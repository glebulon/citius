package com.citius

/**
 * Frames NMEA sentences in the XGPS mixed binary/text SPP stream.
 * Binary replies use 88 EE, length (command + payload), command/payload, checksum.
 * Their contents, including '$' or newline, must not become NMEA text. A fresh '$'
 * outside a binary frame resynchronizes after damaged or unterminated text.
 */
class NmeaStreamFramer(private val onSentence: (String) -> Unit) {
    private val sentence = StringBuilder()
    private var binaryState = 0 // idle, saw 88, waiting for length, consuming body
    private var remaining = 0

    fun accept(value: Int) {
        require(value in 0..255)
        when (binaryState) {
            1 -> {
                if (value == 0xEE) { binaryState = 2; return }
                binaryState = 0 // Reprocess this byte: it may begin a real sentence.
            }
            2 -> {
                if (value > 0) {
                    remaining = value + 1 // command/payload and checksum
                    binaryState = 3
                } else binaryState = 0
                return
            }
            3 -> {
                remaining--
                if (remaining == 0) binaryState = 0
                return
            }
        }
        if (value == 0x88) {
            sentence.setLength(0)
            binaryState = 1
            return
        }
        when (value) {
            '$'.code -> { sentence.setLength(0); sentence.append('$') }
            '\r'.code -> Unit
            '\n'.code -> {
                if (sentence.isNotEmpty()) onSentence(sentence.toString())
                sentence.setLength(0)
            }
            else -> if (sentence.isNotEmpty()) {
                if (value !in 0x20..0x7E || sentence.length >= 256) sentence.setLength(0)
                else sentence.append(value.toChar())
            }
        }
    }
}
