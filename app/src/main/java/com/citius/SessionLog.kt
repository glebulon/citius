package com.citius

import android.os.SystemClock
import java.io.BufferedWriter
import java.io.Closeable
import java.io.File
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
class SessionLog private constructor(val dir: File, private val start: PhoneStamp) : Closeable {
    private enum class Table(val file: String, val header: String) {
        NMEA("nmea.csv", "elapsed_ns,phone_utc_ms,sentence"),
        GPS("gps.csv", "elapsed_ns,phone_utc_ms,gps_utc,latitude,longitude,speed_kmh"),
        OBD("obd.csv", "elapsed_ns,phone_utc_ms,pid,channel,value,unit,latency_ms"),
        CAMERA("camera.csv",
            "action,before_elapsed_ns,before_utc_ms,after_elapsed_ns,after_utc_ms,call_ms,outcome,detail"),
        EVENTS("events.csv", "elapsed_ns,phone_utc_ms,source,message")
    }

    private val executor = Executors.newSingleThreadExecutor { Thread(it, "session-log").apply { isDaemon = true } }
    // Touched only on the executor thread.
    private val writers = HashMap<Table, BufferedWriter>()
    private var finished = false
    private var lastFlushNs = 0L

    @Volatile var closed = false
        private set
    @Volatile var error: String? = null
        private set

    fun utcMs(elapsedNs: Long) = start.epochMs + Math.floorDiv(elapsedNs - start.elapsedNs, 1_000_000L)

    fun nmea(elapsedNs: Long, sentence: String) =
        append(Table.NMEA, Csv.row(listOf(elapsedNs, utcMs(elapsedNs), sentence)))

    fun fix(fix: GpsFix) = append(Table.GPS, Csv.row(listOf(
        fix.receivedNanos, utcMs(fix.receivedNanos), fix.utc, fix.latitude, fix.longitude, fix.speedKmh)))

    fun obd(sample: ObdSample) {
        if (sample.values.isEmpty()) return
        val t = sample.receivedNanos
        val pid = "%02X".format(sample.pid.pid)
        val latency = String.format(Locale.US, "%.1f", sample.latencyMs)
        append(Table.OBD, sample.values.joinToString("\n") {
            Csv.row(listOf(t, utcMs(t), pid, it.field.label, it.value, it.field.unit, latency))
        })
    }

    fun camera(action: String, before: PhoneStamp, after: PhoneStamp, failure: Throwable?) =
        append(Table.CAMERA, Csv.row(listOf(
            action, before.elapsedNs, before.epochMs, after.elapsedNs, after.epochMs,
            String.format(Locale.US, "%.3f", (after.elapsedNs - before.elapsedNs) / 1e6),
            if (failure == null) "ok" else "error",
            failure?.let { it.message ?: it.javaClass.simpleName } ?: "")))

    fun event(source: String, message: String, elapsedNs: Long = SystemClock.elapsedRealtimeNanos()) =
        append(Table.EVENTS, Csv.row(listOf(elapsedNs, utcMs(elapsedNs), source, message)))

    private fun append(table: Table, lines: String) {
        if (closed) return
        try {
            executor.execute { write(table, lines) }
        } catch (_: RejectedExecutionException) {
            // Closed concurrently.
        }
    }

    private fun write(table: Table, lines: String) {
        if (finished) return
        try {
            val out = writers.getOrPut(table) {
                File(dir, table.file).bufferedWriter().apply { write(table.header); write("\n") }
            }
            out.write(lines)
            out.write("\n")
            val now = System.nanoTime()
            if (now - lastFlushNs > 1_000_000_000L) {
                writers.values.forEach { it.flush() }
                lastFlushNs = now
            }
        } catch (e: Exception) {
            error = "Log write failed: ${e.message ?: e.javaClass.simpleName}"
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        executor.execute {
            finished = true
            writers.values.forEach { runCatching { it.close() } }
            writers.clear()
        }
        executor.shutdown()
        executor.awaitTermination(3, TimeUnit.SECONDS)
    }

    companion object {
        private val FOLDER_NAME = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss", Locale.US)

        fun start(root: File, metadata: Map<String, String>, now: PhoneStamp = PhoneStamp.now()): SessionLog {
            val base = LocalDateTime.ofInstant(Instant.ofEpochMilli(now.epochMs), ZoneId.systemDefault())
                .format(FOLDER_NAME)
            var dir = File(root, base)
            var suffix = 2
            while (dir.exists()) dir = File(root, "$base-${suffix++}")
            check(dir.mkdirs()) { "Cannot create $dir" }
            File(dir, "session.txt").writeText(buildString {
                append("start_utc=${Instant.ofEpochMilli(now.epochMs)}\n")
                append("start_epoch_ms=${now.epochMs}\n")
                append("start_elapsed_ns=${now.elapsedNs}\n")
                metadata.forEach { (key, value) -> append("$key=${value.replace('\n', ' ')}\n") }
            })
            return SessionLog(dir, now)
        }
    }
}
