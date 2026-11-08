package com.citius

import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.io.RandomAccessFile
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.roundToLong
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Pure-Kotlin Garmin FIT writer producing Activity (.fit) files compatible with
 * Garmin VIRB Edit / VIRB X (`manufacturer = garmin`, `product = virb_x`).
 *
 * Emits standard FIT messages:
 * - `file_id` (0), `device_info` (23), `timestamp_correlation` (162)
 * - `event` (21) and `camera_event` (161) for recording start/stop
 * - `gps_metadata` (160) for sub-second 10 Hz GPS fixes and `record` (20) for activity track
 * - `obdii_data` (174) for SAE J1979 Mode 01 OBD-II PID payloads
 * - `lap` (19), `session` (18), and `activity` (34) summaries on close
 */
class FitWriter(file: File, private val startUtcMs: Long) : Closeable {
    private val raf = RandomAccessFile(file, "rw")
    private var dataSize = 0L
    private var dataCrc = 0
    private var closed = false
    private var lastUtcMs = startUtcMs

    private val defined = BooleanArray(16)
    private var lastObdDataLen = -1

    private var startLatSemi: Int = SINT32_INVALID
    private var startLonSemi: Int = SINT32_INVALID
    private var lastLatDeg: Double? = null
    private var lastLonDeg: Double? = null
    private var lastLatSemi: Int = SINT32_INVALID
    private var lastLonSemi: Int = SINT32_INVALID
    private var totalDistanceMeters = 0.0
    private var maxSpeedMps: Double? = null
    private var speedSumMps = 0.0
    private var speedCount = 0L
    private var latestTempC: Int = SINT8_INVALID

    init {
        raf.setLength(0)
        // Reserve 14-byte header; populated with final dataSize and CRC on close().
        raf.write(ByteArray(HEADER_SIZE))
        writeFileId()
        writeDeviceInfo()
        writeTimestampCorrelation()
        writeTimerEvent(startUtcMs, start = true)
    }

    fun writeGps(fix: GpsFix, utcMs: Long, altitudeMeters: Double? = fix.altitudeMeters) {
        if (closed) return
        if (utcMs > lastUtcMs) lastUtcMs = utcMs
        val (fitSec, fitMs) = toFitTime(utcMs)
        val latSemi = degreesToSemicircles(fix.latitude)
        val lonSemi = degreesToSemicircles(fix.longitude)

        if (startLatSemi == SINT32_INVALID) {
            startLatSemi = latSemi
            startLonSemi = lonSemi
        }
        val prevLat = lastLatDeg
        val prevLon = lastLonDeg
        if (prevLat != null && prevLon != null) {
            val step = haversineMeters(prevLat, prevLon, fix.latitude, fix.longitude)
            if (step.isFinite() && step >= 0.0) totalDistanceMeters += step
        }
        lastLatDeg = fix.latitude
        lastLonDeg = fix.longitude
        lastLatSemi = latSemi
        lastLonSemi = lonSemi

        val speedMps = fix.speedKmh?.takeIf { it.isFinite() && it >= 0.0 }?.div(3.6)
        if (speedMps != null) {
            speedSumMps += speedMps
            speedCount++
            val curMax = maxSpeedMps
            if (curMax == null || speedMps > curMax) maxSpeedMps = speedMps
        }

        val enhancedAlt = altitudeMeters?.takeIf { it.isFinite() }
            ?.let { ((it + 500.0) * 5.0).roundToLong().coerceIn(0L, 0xFFFFFFFEL) }
            ?: UINT32_INVALID
        val alt16 = altitudeMeters?.takeIf { it.isFinite() }
            ?.let { ((it + 500.0) * 5.0).roundToInt().coerceIn(0, 0xFFFE) }
            ?: UINT16_INVALID
        val enhancedSpeed = speedMps
            ?.let { (it * 1000.0).roundToLong().coerceIn(0L, 0xFFFFFFFEL) }
            ?: UINT32_INVALID
        val speed16 = speedMps
            ?.let { (it * 1000.0).roundToInt().coerceIn(0, 0xFFFE) }
            ?: UINT16_INVALID
        val heading = fix.courseDeg?.takeIf { it.isFinite() && it in 0.0..360.0 }
            ?.let { (it * 100.0).roundToInt().coerceIn(0, 36000) }
            ?: UINT16_INVALID
        val distScaled = (totalDistanceMeters * 100.0).roundToLong().coerceIn(0L, 0xFFFFFFFEL)

        // 1. High-rate VIRB X gps_metadata (mesg 160) with millisecond precision.
        if (!defined[LOCAL_GPS_METADATA]) {
            writeDefinition(
                LOCAL_GPS_METADATA,
                MESG_GPS_METADATA,
                listOf(
                    FieldDef(253, 4, UINT32), // timestamp (s)
                    FieldDef(1, 4, SINT32),   // position_lat (semicircles)
                    FieldDef(2, 4, SINT32),   // position_long (semicircles)
                    FieldDef(3, 4, UINT32),   // enhanced_altitude (m * 5 + 2500)
                    FieldDef(4, 4, UINT32),   // enhanced_speed (m/s * 1000)
                    FieldDef(6, 4, UINT32),   // utc_timestamp (s)
                    FieldDef(0, 2, UINT16),   // timestamp_ms (ms)
                    FieldDef(5, 2, UINT16)    // heading (deg * 100)
                )
            )
            defined[LOCAL_GPS_METADATA] = true
        }
        writeData(LOCAL_GPS_METADATA) {
            putUInt32(fitSec)
            putSInt32(latSemi)
            putSInt32(lonSemi)
            putUInt32(enhancedAlt)
            putUInt32(enhancedSpeed)
            putUInt32(fitSec)
            putUInt16(fitMs)
            putUInt16(heading)
        }

        // 2. Standard FIT record (mesg 20) for broad compatibility with all FIT tools.
        if (!defined[LOCAL_RECORD]) {
            writeDefinition(
                LOCAL_RECORD,
                MESG_RECORD,
                listOf(
                    FieldDef(253, 4, UINT32), // timestamp (s)
                    FieldDef(0, 4, SINT32),   // position_lat (semicircles)
                    FieldDef(1, 4, SINT32),   // position_long (semicircles)
                    FieldDef(5, 4, UINT32),   // distance (m * 100)
                    FieldDef(73, 4, UINT32),  // enhanced_speed (m/s * 1000)
                    FieldDef(78, 4, UINT32),  // enhanced_altitude (m * 5 + 2500)
                    FieldDef(2, 2, UINT16),   // altitude (m * 5 + 2500)
                    FieldDef(6, 2, UINT16),   // speed (m/s * 1000)
                    FieldDef(13, 1, SINT8)    // temperature (C)
                )
            )
            defined[LOCAL_RECORD] = true
        }
        writeData(LOCAL_RECORD) {
            putUInt32(fitSec)
            putSInt32(latSemi)
            putSInt32(lonSemi)
            putUInt32(distScaled)
            putUInt32(enhancedSpeed)
            putUInt32(enhancedAlt)
            putUInt16(alt16)
            putUInt16(speed16)
            putSInt8(latestTempC)
        }
    }

    /**
     * GPS-derived accelerometer_data (mesg 165): the calibrated fields Virb
     * Edit reads for its G-Metrix gauges. X = longitudinal g, Y = lateral g;
     * Z stays absent because GPS cannot measure it.
     */
    fun writeAccel(accel: GpsAccel, utcMs: Long) {
        if (closed || (accel.lateralMps2 == null && accel.longitudinalMps2 == null)) return
        if (utcMs > lastUtcMs) lastUtcMs = utcMs
        val (fitSec, fitMs) = toFitTime(utcMs)
        if (!defined[LOCAL_ACCELEROMETER]) {
            writeDefinition(
                LOCAL_ACCELEROMETER,
                MESG_ACCELEROMETER_DATA,
                listOf(
                    FieldDef(253, 4, UINT32),  // timestamp (s)
                    FieldDef(0, 2, UINT16),    // timestamp_ms (ms)
                    FieldDef(1, 2, UINT16),    // sample_time_offset (ms)
                    FieldDef(5, 4, FLOAT32),   // calibrated_accel_x (g)
                    FieldDef(6, 4, FLOAT32)    // calibrated_accel_y (g)
                )
            )
            defined[LOCAL_ACCELEROMETER] = true
        }
        val x = accel.longitudinalMps2?.div(GpsAccelTracker.G_MPS2)?.toFloat() ?: Float.NaN
        val y = accel.lateralMps2?.div(GpsAccelTracker.G_MPS2)?.toFloat() ?: Float.NaN
        writeData(LOCAL_ACCELEROMETER) {
            putUInt32(fitSec)
            putUInt16(fitMs)
            putUInt16(0)
            putFloat32(x)
            putFloat32(y)
        }
    }

    fun writeObd(sample: ObdSample, utcMs: Long) {
        if (closed || sample.values.isEmpty()) return
        if (utcMs > lastUtcMs) lastUtcMs = utcMs

        // Track ambient/intake/coolant temperature only when reported by the vehicle.
        if (sample.pid.pid in intArrayOf(0x46, 0x0F, 0x05)) {
            val c = sample.values.firstOrNull()?.value
            if (c != null && c.isFinite()) {
                latestTempC = c.roundToInt().coerceIn(-127, 126)
            }
        }

        val raw = if (sample.rawBytes.isNotEmpty()) {
            sample.rawBytes
        } else {
            ObdPids.encodeRaw(sample.pid, sample.values)
        }
        if (raw.isEmpty()) return

        val (fitSec, fitMs) = toFitTime(utcMs)
        if (!defined[LOCAL_OBDII_DATA] || lastObdDataLen != raw.size) {
            writeDefinition(
                LOCAL_OBDII_DATA,
                MESG_OBDII_DATA,
                listOf(
                    FieldDef(253, 4, UINT32),        // timestamp (s)
                    FieldDef(6, 4, UINT32),          // start_timestamp (s)
                    FieldDef(0, 2, UINT16),          // timestamp_ms (ms)
                    FieldDef(7, 2, UINT16),          // start_timestamp_ms (ms)
                    FieldDef(1, 2, UINT16),          // time_offset (ms)
                    FieldDef(2, 1, BYTE),            // pid
                    FieldDef(4, 1, UINT8),           // pid_data_size
                    FieldDef(3, raw.size, BYTE)      // raw_data
                )
            )
            defined[LOCAL_OBDII_DATA] = true
            lastObdDataLen = raw.size
        }
        writeData(LOCAL_OBDII_DATA) {
            putUInt32(fitSec)
            putUInt32(fitSec)
            putUInt16(fitMs)
            putUInt16(fitMs)
            putUInt16(0)
            putUInt8(sample.pid.pid and 0xFF)
            putUInt8(raw.size)
            write(raw)
        }
    }

    fun writeCameraEvent(action: String, utcMs: Long, succeeded: Boolean) {
        if (closed || !succeeded) return
        val eventType = when (action) {
            "startCapture" -> CAMERA_EVENT_VIDEO_START
            "stopCapture" -> CAMERA_EVENT_VIDEO_END
            else -> return
        }
        if (utcMs > lastUtcMs) lastUtcMs = utcMs
        val (fitSec, fitMs) = toFitTime(utcMs)
        if (!defined[LOCAL_CAMERA_EVENT]) {
            writeDefinition(
                LOCAL_CAMERA_EVENT,
                MESG_CAMERA_EVENT,
                listOf(
                    FieldDef(253, 4, UINT32), // timestamp (s)
                    FieldDef(0, 2, UINT16),   // timestamp_ms (ms)
                    FieldDef(1, 1, ENUM),     // camera_event_type
                    FieldDef(3, 1, ENUM)      // camera_orientation
                )
            )
            defined[LOCAL_CAMERA_EVENT] = true
        }
        writeData(LOCAL_CAMERA_EVENT) {
            putUInt32(fitSec)
            putUInt16(fitMs)
            putUInt8(eventType)
            putUInt8(0) // camera_orientation_0
        }
    }

    fun flush() {
        if (!closed) raf.fd.sync()
    }

    override fun close() {
        if (closed) return
        closed = true
        runCatching {
            val endUtcMs = maxOf(lastUtcMs, startUtcMs)
            writeTimerEvent(endUtcMs, start = false)
            writeLapAndSessionAndActivity(endUtcMs)
            // Write 2-byte trailing CRC of all data records (and header, since header has its own CRC).
            raf.write(byteArrayOf((dataCrc and 0xFF).toByte(), ((dataCrc ushr 8) and 0xFF).toByte()))
            // Finalize 14-byte header at offset 0.
            val header = buildHeader(dataSize)
            raf.seek(0)
            raf.write(header)
        }
        runCatching { raf.close() }
    }

    private fun writeFileId() {
        val (fitSec, _) = toFitTime(startUtcMs)
        writeDefinition(
            LOCAL_FILE_ID,
            MESG_FILE_ID,
            listOf(
                FieldDef(3, 4, UINT32Z), // serial_number
                FieldDef(4, 4, UINT32),  // time_created
                FieldDef(1, 2, UINT16),  // manufacturer (1 = garmin)
                FieldDef(2, 2, UINT16),  // product (2134 = virb_x)
                FieldDef(0, 1, ENUM)     // type (4 = activity)
            )
        )
        defined[LOCAL_FILE_ID] = true
        writeData(LOCAL_FILE_ID) {
            putUInt32((startUtcMs / 1000L).coerceAtLeast(1L) and 0xFFFFFFFFL)
            putUInt32(fitSec)
            putUInt16(MANUFACTURER_GARMIN)
            putUInt16(PRODUCT_VIRB_X)
            putUInt8(FILE_TYPE_ACTIVITY)
        }
    }

    private fun writeDeviceInfo() {
        val (fitSec, _) = toFitTime(startUtcMs)
        writeDefinition(
            LOCAL_DEVICE_INFO,
            MESG_DEVICE_INFO,
            listOf(
                FieldDef(253, 4, UINT32), // timestamp
                FieldDef(3, 4, UINT32Z),  // serial_number
                FieldDef(2, 2, UINT16),   // manufacturer
                FieldDef(4, 2, UINT16),   // product
                FieldDef(5, 2, UINT16),   // software_version
                FieldDef(0, 1, UINT8)     // device_index (0 = creator)
            )
        )
        defined[LOCAL_DEVICE_INFO] = true
        writeData(LOCAL_DEVICE_INFO) {
            putUInt32(fitSec)
            putUInt32((startUtcMs / 1000L).coerceAtLeast(1L) and 0xFFFFFFFFL)
            putUInt16(MANUFACTURER_GARMIN)
            putUInt16(PRODUCT_VIRB_X)
            putUInt16(420)
            putUInt8(0)
        }
    }

    private fun writeTimestampCorrelation() {
        val (fitSec, fitMs) = toFitTime(startUtcMs)
        writeDefinition(
            LOCAL_TIMESTAMP_CORRELATION,
            MESG_TIMESTAMP_CORRELATION,
            listOf(
                FieldDef(253, 4, UINT32), // timestamp (UTC FIT s)
                FieldDef(1, 4, UINT32),   // system_timestamp (s)
                FieldDef(3, 2, UINT16),   // timestamp_ms (ms)
                FieldDef(4, 2, UINT16)    // system_timestamp_ms (ms)
            )
        )
        defined[LOCAL_TIMESTAMP_CORRELATION] = true
        writeData(LOCAL_TIMESTAMP_CORRELATION) {
            putUInt32(fitSec)
            putUInt32(fitSec)
            putUInt16(fitMs)
            putUInt16(fitMs)
        }
    }

    private fun writeTimerEvent(utcMs: Long, start: Boolean) {
        val (fitSec, _) = toFitTime(utcMs)
        if (!defined[LOCAL_EVENT]) {
            writeDefinition(
                LOCAL_EVENT,
                MESG_EVENT,
                listOf(
                    FieldDef(253, 4, UINT32), // timestamp
                    FieldDef(0, 1, ENUM),     // event (0 = timer)
                    FieldDef(1, 1, ENUM),     // event_type (0 = start, 4 = stop_all)
                    FieldDef(4, 1, UINT8)     // event_group
                )
            )
            defined[LOCAL_EVENT] = true
        }
        writeData(LOCAL_EVENT) {
            putUInt32(fitSec)
            putUInt8(0) // timer
            putUInt8(if (start) 0 else 4)
            putUInt8(0)
        }
    }

    private fun writeLapAndSessionAndActivity(endUtcMs: Long) {
        val (startFitSec, _) = toFitTime(startUtcMs)
        val (endFitSec, _) = toFitTime(endUtcMs)
        val durationMs = (endUtcMs - startUtcMs).coerceAtLeast(0L).coerceAtMost(0xFFFFFFFEL)
        val distScaled = (totalDistanceMeters * 100.0).roundToLong().coerceIn(0L, 0xFFFFFFFEL)
        val avgSpeedScaled = if (speedCount > 0) {
            ((speedSumMps / speedCount) * 1000.0).roundToLong().coerceIn(0L, 0xFFFFFFFEL)
        } else UINT32_INVALID
        val maxSpeedScaled = maxSpeedMps?.let { (it * 1000.0).roundToLong().coerceIn(0L, 0xFFFFFFFEL) }
            ?: UINT32_INVALID

        // Lap (mesg 19)
        writeDefinition(
            LOCAL_LAP,
            MESG_LAP,
            listOf(
                FieldDef(253, 4, UINT32), // timestamp
                FieldDef(2, 4, UINT32),   // start_time
                FieldDef(3, 4, SINT32),   // start_position_lat
                FieldDef(4, 4, SINT32),   // start_position_long
                FieldDef(5, 4, SINT32),   // end_position_lat
                FieldDef(6, 4, SINT32),   // end_position_long
                FieldDef(7, 4, UINT32),   // total_elapsed_time (ms)
                FieldDef(8, 4, UINT32),   // total_timer_time (ms)
                FieldDef(9, 4, UINT32),   // total_distance (m * 100)
                FieldDef(110, 4, UINT32), // enhanced_avg_speed (m/s * 1000)
                FieldDef(111, 4, UINT32), // enhanced_max_speed (m/s * 1000)
                FieldDef(254, 2, UINT16), // message_index
                FieldDef(0, 1, ENUM),     // event (9 = lap)
                FieldDef(1, 1, ENUM),     // event_type (1 = stop)
                FieldDef(25, 1, ENUM)     // sport (0 = generic)
            )
        )
        writeData(LOCAL_LAP) {
            putUInt32(endFitSec)
            putUInt32(startFitSec)
            putSInt32(startLatSemi)
            putSInt32(startLonSemi)
            putSInt32(lastLatSemi)
            putSInt32(lastLonSemi)
            putUInt32(durationMs)
            putUInt32(durationMs)
            putUInt32(distScaled)
            putUInt32(avgSpeedScaled)
            putUInt32(maxSpeedScaled)
            putUInt16(0)
            putUInt8(9)
            putUInt8(1)
            putUInt8(0)
        }

        // Session (mesg 18)
        writeDefinition(
            LOCAL_SESSION,
            MESG_SESSION,
            listOf(
                FieldDef(253, 4, UINT32), // timestamp
                FieldDef(2, 4, UINT32),   // start_time
                FieldDef(3, 4, SINT32),   // start_position_lat
                FieldDef(4, 4, SINT32),   // start_position_long
                FieldDef(7, 4, UINT32),   // total_elapsed_time (ms)
                FieldDef(8, 4, UINT32),   // total_timer_time (ms)
                FieldDef(9, 4, UINT32),   // total_distance (m * 100)
                FieldDef(124, 4, UINT32), // enhanced_avg_speed (m/s * 1000)
                FieldDef(125, 4, UINT32), // enhanced_max_speed (m/s * 1000)
                FieldDef(254, 2, UINT16), // message_index
                FieldDef(25, 2, UINT16),  // first_lap_index
                FieldDef(26, 2, UINT16),  // num_laps
                FieldDef(0, 1, ENUM),     // event (8 = session)
                FieldDef(1, 1, ENUM),     // event_type (1 = stop)
                FieldDef(5, 1, ENUM),     // sport (0 = generic)
                FieldDef(6, 1, ENUM),     // sub_sport (0 = generic)
                FieldDef(28, 1, ENUM)     // trigger (0 = activity_end)
            )
        )
        writeData(LOCAL_SESSION) {
            putUInt32(endFitSec)
            putUInt32(startFitSec)
            putSInt32(startLatSemi)
            putSInt32(startLonSemi)
            putUInt32(durationMs)
            putUInt32(durationMs)
            putUInt32(distScaled)
            putUInt32(avgSpeedScaled)
            putUInt32(maxSpeedScaled)
            putUInt16(0)
            putUInt16(0)
            putUInt16(1)
            putUInt8(8)
            putUInt8(1)
            putUInt8(0)
            putUInt8(0)
            putUInt8(0)
        }

        // Activity (mesg 34)
        writeDefinition(
            LOCAL_ACTIVITY,
            MESG_ACTIVITY,
            listOf(
                FieldDef(253, 4, UINT32), // timestamp
                FieldDef(0, 4, UINT32),   // total_timer_time (ms)
                FieldDef(5, 4, UINT32),   // local_timestamp
                FieldDef(1, 2, UINT16),   // num_sessions
                FieldDef(2, 1, ENUM),     // type (0 = manual)
                FieldDef(3, 1, ENUM),     // event (26 = activity)
                FieldDef(4, 1, ENUM)      // event_type (1 = stop)
            )
        )
        writeData(LOCAL_ACTIVITY) {
            putUInt32(endFitSec)
            putUInt32(durationMs)
            putUInt32(endFitSec)
            putUInt16(1)
            putUInt8(0)
            putUInt8(26)
            putUInt8(1)
        }
    }

    private data class FieldDef(val num: Int, val size: Int, val baseType: Int)

    private fun writeDefinition(localNum: Int, globalMesgNum: Int, fields: List<FieldDef>) {
        val buf = ByteBufferOut(6 + fields.size * 3)
        buf.putUInt8(0x40 or (localNum and 0x0F))
        buf.putUInt8(0) // reserved
        buf.putUInt8(0) // architecture: 0 = little-endian
        buf.putUInt16(globalMesgNum)
        buf.putUInt8(fields.size)
        for (f in fields) {
            buf.putUInt8(f.num)
            buf.putUInt8(f.size)
            buf.putUInt8(f.baseType)
        }
        appendBytes(buf.toByteArray())
    }

    private fun writeData(localNum: Int, block: ByteBufferOut.() -> Unit) {
        val buf = ByteBufferOut(64)
        buf.putUInt8(localNum and 0x0F)
        buf.block()
        appendBytes(buf.toByteArray())
    }

    private fun appendBytes(bytes: ByteArray) {
        raf.write(bytes)
        dataSize += bytes.size
        dataCrc = crc16(bytes, 0, bytes.size, dataCrc)
    }

    private class ByteBufferOut(initialCapacity: Int) : ByteArrayOutputStream(initialCapacity) {
        fun putUInt8(v: Int) = write(v and 0xFF)
        fun putSInt8(v: Int) = write(v and 0xFF)
        fun putUInt16(v: Int) {
            write(v and 0xFF)
            write((v ushr 8) and 0xFF)
        }
        fun putSInt32(v: Int) {
            write(v and 0xFF)
            write((v ushr 8) and 0xFF)
            write((v ushr 16) and 0xFF)
            write((v ushr 24) and 0xFF)
        }
        fun putUInt32(v: Long) = putSInt32(v.toInt())
        fun putFloat32(v: Float) = putSInt32(v.toRawBits())
    }

    companion object {
        const val FIT_EPOCH_MS = 631_065_600_000L // 1989-12-31T00:00:00Z
        const val HEADER_SIZE = 14
        const val PROTOCOL_VERSION = 0x10 // FIT Protocol 1.0
        const val PROFILE_VERSION = 2113  // 21.13

        const val MANUFACTURER_GARMIN = 1
        const val PRODUCT_VIRB_X = 2134
        const val FILE_TYPE_ACTIVITY = 4

        const val MESG_FILE_ID = 0
        const val MESG_SESSION = 18
        const val MESG_LAP = 19
        const val MESG_RECORD = 20
        const val MESG_EVENT = 21
        const val MESG_DEVICE_INFO = 23
        const val MESG_ACTIVITY = 34
        const val MESG_GPS_METADATA = 160
        const val MESG_CAMERA_EVENT = 161
        const val MESG_TIMESTAMP_CORRELATION = 162
        const val MESG_OBDII_DATA = 174
        const val MESG_ACCELEROMETER_DATA = 165

        const val CAMERA_EVENT_VIDEO_START = 0
        const val CAMERA_EVENT_VIDEO_END = 2

        private const val LOCAL_FILE_ID = 0
        private const val LOCAL_DEVICE_INFO = 1
        private const val LOCAL_TIMESTAMP_CORRELATION = 2
        private const val LOCAL_EVENT = 3
        private const val LOCAL_CAMERA_EVENT = 4
        private const val LOCAL_GPS_METADATA = 5
        private const val LOCAL_RECORD = 6
        private const val LOCAL_OBDII_DATA = 7
        private const val LOCAL_LAP = 8
        private const val LOCAL_ACCELEROMETER = 11
        private const val LOCAL_SESSION = 9
        private const val LOCAL_ACTIVITY = 10

        const val ENUM = 0x00
        const val SINT8 = 0x01
        const val UINT8 = 0x02
        const val SINT16 = 0x83
        const val UINT16 = 0x84
        const val SINT32 = 0x85
        const val UINT32 = 0x86
        const val FLOAT32 = 0x88
        const val UINT32Z = 0x8C
        const val BYTE = 0x0D

        const val SINT8_INVALID = 0x7F
        const val UINT16_INVALID = 0xFFFF
        const val SINT32_INVALID = 0x7FFFFFFF
        const val UINT32_INVALID = 0xFFFFFFFFL

        private val CRC_TABLE = intArrayOf(
            0x0000, 0xCC01, 0xD801, 0x1400,
            0xF001, 0x3C00, 0x2800, 0xE401,
            0xA001, 0x6C00, 0x7800, 0xB401,
            0x5000, 0x9C01, 0x8801, 0x4400
        )

        fun toFitTime(utcMs: Long): Pair<Long, Int> {
            val deltaMs = (utcMs - FIT_EPOCH_MS).coerceAtLeast(0L)
            return (deltaMs / 1000L) to (deltaMs % 1000L).toInt()
        }

        fun degreesToSemicircles(degrees: Double): Int =
            (degrees * (2147483648.0 / 180.0)).roundToLong().toInt()

        fun semicirclesToDegrees(semicircles: Int): Double =
            semicircles.toDouble() * (180.0 / 2147483648.0)

        fun buildHeader(dataSize: Long): ByteArray {
            val header = ByteArray(HEADER_SIZE)
            header[0] = HEADER_SIZE.toByte()
            header[1] = PROTOCOL_VERSION.toByte()
            header[2] = (PROFILE_VERSION and 0xFF).toByte()
            header[3] = ((PROFILE_VERSION ushr 8) and 0xFF).toByte()
            val size = dataSize.toInt()
            header[4] = (size and 0xFF).toByte()
            header[5] = ((size ushr 8) and 0xFF).toByte()
            header[6] = ((size ushr 16) and 0xFF).toByte()
            header[7] = ((size ushr 24) and 0xFF).toByte()
            header[8] = '.'.code.toByte()
            header[9] = 'F'.code.toByte()
            header[10] = 'I'.code.toByte()
            header[11] = 'T'.code.toByte()
            val crc = crc16(header, 0, 12)
            header[12] = (crc and 0xFF).toByte()
            header[13] = ((crc ushr 8) and 0xFF).toByte()
            return header
        }

        fun crc16(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size - offset, initial: Int = 0): Int {
            var crc = initial
            for (i in offset until offset + length) {
                val b = bytes[i].toInt() and 0xFF
                var tmp = CRC_TABLE[crc and 0x0F]
                crc = (crc ushr 4) and 0x0FFF
                crc = crc xor tmp xor CRC_TABLE[b and 0x0F]
                tmp = CRC_TABLE[crc and 0x0F]
                crc = (crc ushr 4) and 0x0FFF
                crc = crc xor tmp xor CRC_TABLE[(b ushr 4) and 0x0F]
            }
            return crc and 0xFFFF
        }

        private fun haversineMeters(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
            val r = 6_371_000.0
            val dLat = Math.toRadians(lat2 - lat1)
            val dLon = Math.toRadians(lon2 - lon1)
            val a = sin(dLat / 2) * sin(dLat / 2) +
                cos(Math.toRadians(lat1)) * cos(Math.toRadians(lat2)) * sin(dLon / 2) * sin(dLon / 2)
            return 2.0 * r * atan2(sqrt(a), sqrt((1.0 - a).coerceAtLeast(0.0)))
        }
    }
}
