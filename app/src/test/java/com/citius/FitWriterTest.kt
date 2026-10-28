package com.citius

import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class FitWriterTest {
    @get:Rule val tmp = TemporaryFolder()

    private data class DecodedField(val num: Int, val size: Int, val baseType: Int, val bytes: ByteArray) {
        fun uint8(): Int = bytes[0].toInt() and 0xFF
        fun sint8(): Int = bytes[0].toInt()
        fun uint16(): Int = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).short.toInt() and 0xFFFF
        fun sint32(): Int = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).int
        fun uint32(): Long = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).int.toLong() and 0xFFFFFFFFL
    }

    private data class DecodedMesg(val globalNum: Int, val fields: Map<Int, DecodedField>)

    private fun decodeFit(bytes: ByteArray): List<DecodedMesg> {
        assertTrue("FIT file too short", bytes.size >= 16)
        assertEquals(14, bytes[0].toInt() and 0xFF)
        assertEquals(FitWriter.PROTOCOL_VERSION, bytes[1].toInt() and 0xFF)
        assertEquals(".FIT", String(bytes, 8, 4, Charsets.US_ASCII))

        // Header CRC check: CRC over first 14 bytes (including the 2-byte header CRC) must be 0.
        assertEquals(0, FitWriter.crc16(bytes, 0, 14))
        // Full file CRC check: CRC over entire file (including trailing 2-byte CRC) must be 0.
        assertEquals(0, FitWriter.crc16(bytes, 0, bytes.size))

        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val dataSize = buf.getInt(4).toLong() and 0xFFFFFFFFL
        assertEquals(14L + dataSize + 2L, bytes.size.toLong())

        data class FieldSpec(val num: Int, val size: Int, val baseType: Int)
        data class MesgDef(val globalNum: Int, val fields: List<FieldSpec>)

        val defs = HashMap<Int, MesgDef>()
        val messages = mutableListOf<DecodedMesg>()
        var pos = 14
        val end = 14 + dataSize.toInt()
        while (pos < end) {
            val header = bytes[pos++].toInt() and 0xFF
            val isDef = (header and 0x40) != 0
            val localNum = header and 0x0F
            if (isDef) {
                pos++ // reserved
                val arch = bytes[pos++].toInt() and 0xFF
                assertEquals(0, arch)
                val globalNum = (bytes[pos].toInt() and 0xFF) or ((bytes[pos + 1].toInt() and 0xFF) shl 8)
                pos += 2
                val numFields = bytes[pos++].toInt() and 0xFF
                val specs = ArrayList<FieldSpec>(numFields)
                for (i in 0 until numFields) {
                    specs += FieldSpec(
                        bytes[pos].toInt() and 0xFF,
                        bytes[pos + 1].toInt() and 0xFF,
                        bytes[pos + 2].toInt() and 0xFF
                    )
                    pos += 3
                }
                defs[localNum] = MesgDef(globalNum, specs)
            } else {
                val def = defs[localNum] ?: error("Undefined local message $localNum at offset $pos")
                val fieldMap = LinkedHashMap<Int, DecodedField>()
                for (spec in def.fields) {
                    val slice = bytes.copyOfRange(pos, pos + spec.size)
                    pos += spec.size
                    fieldMap[spec.num] = DecodedField(spec.num, spec.size, spec.baseType, slice)
                }
                messages += DecodedMesg(def.globalNum, fieldMap)
            }
        }
        assertEquals(end, pos)
        return messages
    }

    @Test
    fun encodesValidVirbXFitFileWithGpsObdAndCameraEvents() {
        val file = tmp.newFile("test.fit")
        val startUtc = 1_792_967_000_250L // 2026-10-25T22:23:20.250Z
        val rpmPid = ObdPids.forPid(0x0C)!!
        val speedPid = ObdPids.forPid(0x0D)!!
        val tempPid = ObdPids.forPid(0x05)!!

        FitWriter(file, startUtc).use { writer ->
            writer.writeCameraEvent("startCapture", startUtc + 100L, succeeded = true)
            writer.writeGps(
                GpsFix(42.3601, -71.0589, 72.0, "222320.500", 1_000_000_000L, courseDeg = 90.25, altitudeMeters = 15.0),
                startUtc + 250L
            )
            writer.writeObd(
                ObdSample(
                    rpmPid,
                    ObdPids.decode(rpmPid, "41 0C 1A F8")!!,
                    1_100_000_000L,
                    12.0,
                    10.0,
                    ObdPids.rawBytes(rpmPid, "41 0C 1A F8")
                ),
                startUtc + 350L
            )
            writer.writeObd(
                ObdSample(
                    speedPid,
                    ObdPids.decode(speedPid, "41 0D 48")!!,
                    1_200_000_000L,
                    11.0,
                    10.0,
                    ObdPids.rawBytes(speedPid, "41 0D 48")
                ),
                startUtc + 450L
            )
            writer.writeObd(
                ObdSample(
                    tempPid,
                    ObdPids.decode(tempPid, "41 05 82")!!, // 90 C
                    1_300_000_000L,
                    11.0,
                    1.0,
                    ObdPids.rawBytes(tempPid, "41 05 82")
                ),
                startUtc + 550L
            )
            writer.writeGps(
                GpsFix(42.3601, -71.0577, 90.0, "222321.500", 2_000_000_000L, courseDeg = 90.0, altitudeMeters = 16.0),
                startUtc + 1250L
            )
            writer.writeCameraEvent("stopCapture", startUtc + 1500L, succeeded = true)
        }

        val messages = decodeFit(file.readBytes())

        // 1. file_id (mesg 0) identifies Garmin VIRB X Activity
        val fileId = messages.first { it.globalNum == FitWriter.MESG_FILE_ID }
        assertEquals(FitWriter.FILE_TYPE_ACTIVITY, fileId.fields.getValue(0).uint8())
        assertEquals(FitWriter.MANUFACTURER_GARMIN, fileId.fields.getValue(1).uint16())
        assertEquals(FitWriter.PRODUCT_VIRB_X, fileId.fields.getValue(2).uint16())

        // 2. timestamp_correlation (mesg 162)
        val tsCorr = messages.first { it.globalNum == FitWriter.MESG_TIMESTAMP_CORRELATION }
        assertEquals(250, tsCorr.fields.getValue(3).uint16())

        // 3. camera_event (mesg 161) start and end
        val camEvents = messages.filter { it.globalNum == FitWriter.MESG_CAMERA_EVENT }
        assertEquals(2, camEvents.size)
        assertEquals(FitWriter.CAMERA_EVENT_VIDEO_START, camEvents[0].fields.getValue(1).uint8())
        assertEquals(350, camEvents[0].fields.getValue(0).uint16())
        assertEquals(FitWriter.CAMERA_EVENT_VIDEO_END, camEvents[1].fields.getValue(1).uint8())
        assertEquals(750, camEvents[1].fields.getValue(0).uint16())

        // 4. gps_metadata (mesg 160)
        val gpsMeta = messages.filter { it.globalNum == FitWriter.MESG_GPS_METADATA }
        assertEquals(2, gpsMeta.size)
        assertEquals(42.3601, FitWriter.semicirclesToDegrees(gpsMeta[0].fields.getValue(1).sint32()), 1e-6)
        assertEquals(-71.0589, FitWriter.semicirclesToDegrees(gpsMeta[0].fields.getValue(2).sint32()), 1e-6)
        assertEquals(20_000L, gpsMeta[0].fields.getValue(4).uint32()) // 72 km/h = 20 m/s -> 20000
        assertEquals(9025, gpsMeta[0].fields.getValue(5).uint16())    // 90.25 deg -> 9025
        assertEquals(500, gpsMeta[0].fields.getValue(0).uint16())     // 250 + 250 = 500 ms

        // 5. obdii_data (mesg 174) with variable raw_data lengths (2-byte RPM, 1-byte speed, 1-byte coolant temp)
        val obdMsgs = messages.filter { it.globalNum == FitWriter.MESG_OBDII_DATA }
        assertEquals(3, obdMsgs.size)
        assertEquals(0x0C, obdMsgs[0].fields.getValue(2).uint8())
        assertArrayEquals(byteArrayOf(0x1A, 0xF8.toByte()), obdMsgs[0].fields.getValue(3).bytes)
        assertEquals(0x0D, obdMsgs[1].fields.getValue(2).uint8())
        assertArrayEquals(byteArrayOf(0x48), obdMsgs[1].fields.getValue(3).bytes)
        assertEquals(0x05, obdMsgs[2].fields.getValue(2).uint8())
        assertArrayEquals(byteArrayOf(0x82.toByte()), obdMsgs[2].fields.getValue(3).bytes)

        // 6. record (mesg 20) includes cumulative distance and latest OBD temperature
        val records = messages.filter { it.globalNum == FitWriter.MESG_RECORD }
        assertEquals(2, records.size)
        assertEquals(FitWriter.SINT8_INVALID, records[0].fields.getValue(13).sint8()) // before temp PID
        assertEquals(90, records[1].fields.getValue(13).sint8())                      // after temp PID (90 C)
        assertTrue(records[1].fields.getValue(5).uint32() > 9000L)                    // ~98 m -> > 9000 cm

        // 7. lap (19), session (18), activity (34)
        val lap = messages.single { it.globalNum == FitWriter.MESG_LAP }
        val session = messages.single { it.globalNum == FitWriter.MESG_SESSION }
        val activity = messages.single { it.globalNum == FitWriter.MESG_ACTIVITY }
        assertEquals(1500L, lap.fields.getValue(7).uint32())
        assertEquals(1500L, session.fields.getValue(7).uint32())
        assertEquals(1, activity.fields.getValue(1).uint16())
    }
}
