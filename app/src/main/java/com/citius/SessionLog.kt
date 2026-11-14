package com.citius

import android.os.SystemClock
import java.io.BufferedWriter
import java.io.Closeable
import java.io.File
import java.io.Reader
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit

/** Paired phone wall-clock and monotonic (elapsedRealtime) readings. */
data class PhoneStamp(val epochMs: Long, val elapsedNs: Long) {
    companion object {
        fun now() = PhoneStamp(System.currentTimeMillis(), SystemClock.elapsedRealtimeNanos())
    }
}

object Csv {
    fun row(values: List<Any?>): String = values.joinToString(",") { field(it) }

    /** Parses RFC 4180-style records, including quoted fields that span lines. */
    fun forEachRecord(reader: Reader, action: (List<String>) -> Unit) {
        val input = reader.buffered()
        val fields = ArrayList<String>()
        val field = StringBuilder()
        var inQuotes = false
        var pending = false
        while (true) {
            val c = input.read()
            if (c == -1) break
            val ch = c.toChar()
            if (inQuotes) {
                if (ch == '"') {
                    input.mark(1)
                    if (input.read() == '"'.code) field.append('"') else { inQuotes = false; input.reset() }
                } else field.append(ch)
                continue
            }
            when (ch) {
                '"' -> { inQuotes = true; pending = true }
                ',' -> { fields += field.toString(); field.setLength(0); pending = true }
                '\r' -> {}
                '\n' -> if (pending) {
                    fields += field.toString()
                    action(fields.toList())
                    fields.clear(); field.setLength(0); pending = false
                }
                else -> { field.append(ch); pending = true }
            }
        }
        if (pending) {
            fields += field.toString()
            action(fields.toList())
        }
    }

    private fun field(value: Any?): String {
        val text = value?.toString() ?: ""
        return if (text.any { it == ',' || it == '"' || it == '\n' || it == '\r' }) {
            "\"" + text.replace("\"", "\"\"") + "\""
        } else text
    }
}

/**
 * One recording session: a folder of CSV files that share the phone's monotonic clock
 * (`elapsed_ns`). `phone_utc_ms` is derived from the single wall-clock anchor in
 * `session.txt`, so it never jumps if the phone adjusts its clock mid-session.
 * Writes are queued to a background thread and flushed about once per second.
 */
class SessionLog private constructor(
    val dir: File,
    private val start: PhoneStamp,
    private val stem: String,
    private val tablePrefix: String
) : Closeable {
    val csvFile: File = File(dir, "$stem.csv")
    /** Logical phone-video name; the recorder writes to DCIM and stores a `.mp4.uri` link here. */
    val videoFile: File = File(dir, "$stem.mp4")

    private enum class Table(val file: String, val header: String) {
        NMEA("nmea.csv", "elapsed_ns,phone_utc_ms,sentence"),
        GPS_BYTES("gps-bytes.csv", "before_elapsed_ns,after_elapsed_ns,count,hex"),
        GPS("gps.csv", "elapsed_ns,phone_utc_ms,gps_utc,latitude,longitude,speed_kmh,${ACCEL_COLUMNS},lap"),
        OBD("obd.csv", "elapsed_ns,phone_utc_ms,pid,channel,value,unit,latency_ms"),
        CAMERA("camera.csv",
            "action,before_elapsed_ns,before_utc_ms,after_elapsed_ns,after_utc_ms,call_ms,outcome,detail"),
        CLOCK("clock.csv", "kind,before_elapsed_ns,after_elapsed_ns,value,rtt_ms,uncertainty_ms,detail"),
        EVENTS("events.log", "# elapsed_s iso_utc source message")
    }

    private val executor = Executors.newSingleThreadExecutor { Thread(it, "session-log").apply { isDaemon = true } }
    // Touched only on the executor thread.
    private val writers = HashMap<Table, BufferedWriter>()
    private var unifiedCsvWriter: BufferedWriter? = null
    private var latestAltitudeMeters: Double? = null
    private var latestSatellites: Int? = null
    private var latestHdop: Double? = null
    private val accelTracker = GpsAccelTracker()
    private var finished = false
    private var lastFlushNs = 0L
    private var diagnosticBytes = 0

    @Volatile var closed = false
        private set
    @Volatile var error: String? = null
        private set
    /**
     * Current lap/run index within the session (1-based; 0 before timing
     * starts). Written as the trailing `lap` column so every row can be
     * attributed to a lap inside a single race-session log.
     */
    @Volatile var lapIndex = 0

    private fun lapOrNull() = lapIndex.takeIf { it > 0 }

    init {
        enqueue {
            unifiedCsvWriter = csvFile.bufferedWriter().apply {
                write(UNIFIED_CSV_HEADER)
                write("\n")
            }
        }
    }

    fun utcMs(elapsedNs: Long) = start.epochMs + Math.floorDiv(elapsedNs - start.elapsedNs, 1_000_000L)

    fun nmea(elapsedNs: Long, sentence: String) =
        append(Table.NMEA, Csv.row(listOf(elapsedNs, utcMs(elapsedNs), sentence)))

    /** Debug-only caller: bounded pre-framing evidence; never feeds telemetry. */
    @Synchronized
    fun gpsBytes(before: Long, after: Long, bytes: ByteArray, count: Int) {
        if (closed || count <= 0 || diagnosticBytes >= 2 * 1024 * 1024) return
        val saved = bytes.copyOf(count.coerceAtMost(2 * 1024 * 1024 - diagnosticBytes))
        diagnosticBytes += saved.size
        enqueue {
            val digits = "0123456789abcdef"
            val hex = buildString(saved.size * 2) {
                for (b in saved) {
                    val v = b.toInt() and 0xff
                    append(digits[v ushr 4]); append(digits[v and 15])
                }
            }
            write(Table.GPS_BYTES, Csv.row(listOf(before, after, saved.size, hex)))
        }
    }

    fun quality(quality: NmeaEvent.Quality) = enqueue {
        latestSatellites = quality.satellites
        latestHdop = quality.hdop
        if (quality.altitudeMeters != null) latestAltitudeMeters = quality.altitudeMeters
    }

    fun fix(fix: GpsFix) {
        val lap = lapOrNull()
        val t = fix.receivedNanos
        val utc = utcMs(t)
        val iso = Instant.ofEpochMilli(utc).toString()
        enqueue {
            val accel = accelTracker.update(fix)
            val accelFields = listOf(
                fmt3(accel.lateralMps2), fmt3(accel.lateralMps2?.div(GpsAccelTracker.G_MPS2)),
                fmt3(accel.longitudinalMps2), fmt3(accel.longitudinalMps2?.div(GpsAccelTracker.G_MPS2))
            )
            write(
                Table.GPS,
                Csv.row(listOf(t, utc, fix.utc, fix.latitude, fix.longitude, fix.speedKmh) +
                    accelFields + lap)
            )
            val alt = fix.altitudeMeters ?: latestAltitudeMeters
            writeUnifiedCsv(
                Csv.row(
                    listOf(
                        t, utc, iso, "gps", fix.utc,
                        fix.latitude, fix.longitude, alt, fix.speedKmh, fix.courseDeg,
                        latestSatellites, latestHdop,
                        null, null, null, null, null,
                        null, null, null
                    ) + accelFields + listOf(null, null, null, null, lap)
                )
            )
        }
    }

    fun obd(sample: ObdSample) {
        if (sample.values.isEmpty()) return
        val t = sample.receivedNanos
        val utc = utcMs(t)
        val iso = Instant.ofEpochMilli(utc).toString()
        val pid = "%02X".format(sample.pid.pid)
        val latency = String.format(Locale.US, "%.1f", sample.latencyMs)
        append(Table.OBD, sample.values.joinToString("\n") {
            Csv.row(listOf(t, utc, pid, it.field.label, it.value, it.field.unit, latency))
        })
        val unifiedLines = sample.values.joinToString("\n") {
            Csv.row(
                listOf(
                    t, utc, iso, "obd", null,
                    null, null, null, null, null,
                    null, null,
                    pid, it.field.label, it.value, it.field.unit, latency,
                    null, null, null,
                    null, null, null, null,
                    null, null, null, null, lapOrNull()
                )
            )
        }
        enqueue {
            writeUnifiedCsv(unifiedLines)
        }
    }

    fun camera(action: String, before: PhoneStamp, after: PhoneStamp, failure: Throwable?, clockDetail: String = "") {
        val outcome = if (failure == null) "ok" else "error"
        val clockBrackets = if (action == "setLocalTime")
            "before_elapsed_ns=${before.elapsedNs}; after_elapsed_ns=${after.elapsedNs}; before_phone_utc_ms=${before.epochMs}; after_phone_utc_ms=${after.epochMs}" else ""
        val detail = listOfNotNull(clockDetail.takeIf { it.isNotEmpty() }, clockBrackets.takeIf { it.isNotEmpty() }, failure?.stackTraceToString()).joinToString("; ")
        append(Table.CAMERA, Csv.row(listOf(
            action, before.elapsedNs, before.epochMs, after.elapsedNs, after.epochMs,
            String.format(Locale.US, "%.3f", (after.elapsedNs - before.elapsedNs) / 1e6),
            outcome,
            detail)))
        val utc = utcMs(after.elapsedNs)
        val iso = Instant.ofEpochMilli(utc).toString()
        val unifiedRow = Csv.row(
            listOf(
                after.elapsedNs, utc, iso, "camera", null,
                null, null, null, null, null,
                null, null,
                null, null, null, null, null,
                action, outcome, detail,
                null, null, null, null,
                null, null, null, null, lapOrNull()
            )
        )
        enqueue {
            writeUnifiedCsv(unifiedRow)
        }
    }

    /**
     * A camera media-clock probe: the phone clock brackets a fetchMediaTime
     * call so the overlay can map camera media time onto elapsed_ns.
     * [mediaTime] is the raw value the SDK returned (its unit is detected by
     * the overlay, not here). Not written to FIT.
     */
    fun cameraClock(before: PhoneStamp, after: PhoneStamp, mediaTime: Long, phase: String) {
        val lap = lapOrNull()
        val midNs = (before.elapsedNs + after.elapsedNs) / 2
        val rttMs = String.format(Locale.US, "%.3f", (after.elapsedNs - before.elapsedNs) / 1e6)
        append(Table.CLOCK, Csv.row(listOf(
            "camera", before.elapsedNs, after.elapsedNs, mediaTime, rttMs, null, phase)))
        val utc = utcMs(midNs)
        val iso = Instant.ofEpochMilli(utc).toString()
        enqueue {
            writeUnifiedCsv(
                Csv.row(
                    listOf(
                        midNs, utc, iso, "camera_clock", null,
                        null, null, null, null, null,
                        null, null,
                        null, null, null, null, null,
                        null, null, phase,
                        null, null, null, null,
                        mediaTime, rttMs, null, null, lap
                    )
                )
            )
        }
    }

    /** Explicit clock metadata in the same CSV shared with the web alignment app. */
    fun cameraDiagnostic(value: CameraClockDiagnostic, phase: String, loggedAtNs: Long = value.midpointNs) {
        val values = mapOf<String, Any?>(
            "elapsed_ns" to loggedAtNs, "phone_utc_ms" to utcMs(loggedAtNs),
            "iso_utc" to Instant.ofEpochMilli(utcMs(loggedAtNs)), "source" to "camera_sync",
            "camera_action" to "clock_diagnostic", "camera_outcome" to value.status,
            "detail" to value.detail(phase), "camera_media_time" to value.raw,
            "probe_rtt_ms" to fmt3(value.rttMs), "clock_uncertainty_ms" to fmt3(value.uncertaintyMs),
            "lap" to lapOrNull()
        )
        enqueue { writeUnifiedCsv(Csv.row(UNIFIED_CSV_HEADER.split(',').map { values[it] })) }
    }

    /**
     * A GNSS clock reference point: [gnssUtcMs] is the receiver's own UTC fix
     * time (Location.time) stamped on the phone clock via
     * elapsedRealtimeNanos — an exact link between GPS time and session time.
     * Not written to FIT.
     */
    fun gnssClock(elapsedNs: Long, gnssUtcMs: Long, uncertaintyMs: Double?) {
        val lap = lapOrNull()
        append(Table.CLOCK, Csv.row(listOf(
            "gnss", elapsedNs, null, gnssUtcMs, null, fmt3(uncertaintyMs), null)))
        val utc = utcMs(elapsedNs)
        val iso = Instant.ofEpochMilli(utc).toString()
        enqueue {
            writeUnifiedCsv(
                Csv.row(
                    listOf(
                        elapsedNs, utc, iso, "gnss_clock", null,
                        null, null, null, null, null,
                        null, null,
                        null, null, null, null, null,
                        null, null, null,
                        null, null, null, null,
                        null, null, gnssUtcMs, fmt3(uncertaintyMs), lap
                    )
                )
            )
        }
    }

    /**
     * One line of the human-readable session log: everything that is not
     * telemetry data (GPS/NMEA status, camera transitions, autocross events,
     * OBD status) lands here so the unified CSV stays datapoints-only.
     */
    fun event(source: String, message: String, elapsedNs: Long = SystemClock.elapsedRealtimeNanos()) {
        val relS = (elapsedNs - start.elapsedNs) / 1e9
        append(Table.EVENTS, String.format(Locale.US, "%.3f %s %s: %s",
            relS, Instant.ofEpochMilli(utcMs(elapsedNs)), source, message))
    }

    /** Portable, exact timing metadata travels with the CSV, including single-run shares. */
    fun lapTiming(kind: String, index: Int, gpsUtcSeconds: Double, elapsedNs: Long, duration: Double? = null) {
        require(kind == "start" || kind == "finish")
        val day = (gpsUtcSeconds % 86400.0 + 86400.0) % 86400.0
        val gpsUtc = String.format(Locale.US, "%02d%02d%09.6f", day.toInt() / 3600,
            day.toInt() / 60 % 60, day % 60.0)
        val detail = "{\"event\":\"$kind\",\"lap\":$index" +
            (duration?.let { ",\"duration_s\":$it" } ?: "") + "}"
        val values = MutableList<Any?>(UNIFIED_CSV_HEADER.split(',').size) { null }
        values[0] = elapsedNs
        values[1] = utcMs(elapsedNs)
        values[2] = Instant.ofEpochMilli(utcMs(elapsedNs)).toString()
        values[3] = "lap"
        values[4] = gpsUtc
        values[19] = detail
        values[values.lastIndex] = index
        enqueue { writeUnifiedCsv(Csv.row(values)) }
    }

    private fun append(table: Table, lines: String) = enqueue { write(table, lines) }

    private fun enqueue(task: () -> Unit) {
        if (closed) return
        try {
            executor.execute {
                if (finished) return@execute
                try {
                    task()
                    maybeFlush()
                } catch (e: Exception) {
                    error = "Log write failed: ${e.message ?: e.javaClass.simpleName}"
                }
            }
        } catch (_: RejectedExecutionException) {
            // Closed concurrently.
        }
    }

    private fun write(table: Table, lines: String) {
        val out = writers.getOrPut(table) {
            File(dir, tablePrefix + table.file).bufferedWriter().apply { write(table.header); write("\n") }
        }
        out.write(lines)
        out.write("\n")
    }

    private fun writeUnifiedCsv(lines: String) {
        val out = unifiedCsvWriter ?: return
        out.write(lines)
        out.write("\n")
    }

    private fun maybeFlush() {
        val now = System.nanoTime()
        if (now - lastFlushNs > 1_000_000_000L) {
            writers.values.forEach { it.flush() }
            unifiedCsvWriter?.flush()
            lastFlushNs = now
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        executor.execute {
            finished = true
            writers.values.forEach { runCatching { it.close() } }
            writers.clear()
            runCatching { unifiedCsvWriter?.close() }
            unifiedCsvWriter = null
        }
        executor.shutdown()
        executor.awaitTermination(3, TimeUnit.SECONDS)
    }

    companion object {
        private val FOLDER_NAME = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss", Locale.US)
        private const val ACCEL_COLUMNS =
            "accel_lateral_mps2,accel_lateral_g,accel_longitudinal_mps2,accel_longitudinal_g"
        const val UNIFIED_CSV_HEADER =
            "elapsed_ns,phone_utc_ms,iso_utc,source,gps_utc,latitude,longitude,altitude_m,speed_kmh,heading_deg," +
                "satellites,hdop,obd_pid,obd_channel,obd_value,obd_unit,obd_latency_ms,camera_action,camera_outcome,detail," +
                ACCEL_COLUMNS +
                ",camera_media_time,probe_rtt_ms,gnss_utc_ms,clock_uncertainty_ms,lap"

        private fun fmt3(value: Double?) = value?.let { String.format(Locale.US, "%.3f", it) }

        fun start(root: File, metadata: Map<String, String>, now: PhoneStamp = PhoneStamp.now()): SessionLog {
            val track = (metadata["track"] ?: "session").lowercase(Locale.US)
                .replace(Regex("[^a-z0-9]+"), "-").trim('-').ifEmpty { "session" }
            val base = track + "-" + LocalDateTime.ofInstant(Instant.ofEpochMilli(now.epochMs), ZoneId.systemDefault())
                .format(FOLDER_NAME)
            var dir = File(root, base)
            var suffix = 2
            while (dir.exists()) dir = File(root, "$base-${suffix++}")
            check(dir.mkdirs()) { "Cannot create $dir" }
            File(dir, "session.txt").writeText(metadataText(metadata, now))
            return SessionLog(dir, now, dir.name, "")
        }

        /**
         * Opens a log inside an existing session [dir] using [stem] as the base
         * file name (`<stem>.fit`, `<stem>.csv`, `<stem>-nmea.csv`, ...), used
         * for the runs of an autocross session. Metadata goes to `<stem>.txt`.
         */
        fun startRun(dir: File, stem: String, metadata: Map<String, String>, now: PhoneStamp = PhoneStamp.now()): SessionLog {
            check(dir.isDirectory) { "Session folder does not exist: $dir" }
            require(stem.matches(Regex("""[A-Za-z0-9._-]+"""))) { "Bad run stem: $stem" }
            check(!File(dir, "$stem.csv").exists() &&
                !File(dir, "$stem.txt").exists()) { "Run $stem already exists in $dir" }
            File(dir, "$stem.txt").writeText(metadataText(metadata, now))
            return SessionLog(dir, now, stem, "$stem-")
        }

        private fun metadataText(metadata: Map<String, String>, now: PhoneStamp) = buildString {
            append("start_utc=${Instant.ofEpochMilli(now.epochMs)}\n")
            append("start_epoch_ms=${now.epochMs}\n")
            append("start_elapsed_ns=${now.elapsedNs}\n")
            metadata.forEach { (key, value) -> append("$key=${value.replace('\n', ' ')}\n") }
        }
    }
}
