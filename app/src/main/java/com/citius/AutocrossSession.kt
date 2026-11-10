package com.citius

import java.io.File
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/** One recorded run's summary row in `runs.csv`. */
data class RunRecord(
    val index: Int,
    /** Run file stem, e.g. `run-001`. */
    val stem: String,
    /** Monotonic elapsedRealtimeNanos at the pre-start crossing. */
    val recordingStartNanos: Long,
    /** Interpolated GPS UTC seconds-of-day at the start line, or null if never crossed. */
    val timingStartUtcSec: Double?,
    /** Interpolated GPS UTC seconds-of-day at the finish line, or null. */
    val timingFinishUtcSec: Double?,
    /** GPS-measured run time in seconds; null when timing never finished. */
    val durationSeconds: Double?,
    /** `completed` when timing reached the finish, `aborted` otherwise. */
    val status: String
) {
    fun csvRow() = Csv.row(listOf(
        index, stem, recordingStartNanos,
        timingStartUtcSec?.let { fmt3(it) } ?: "",
        timingFinishUtcSec?.let { fmt3(it) } ?: "",
        durationSeconds?.let { fmt3(it) } ?: "",
        status
    ))

    private fun fmt3(value: Double) = String.format(Locale.US, "%.3f", value)

    companion object {
        const val HEADER = "run,stem,recording_start_ns,timing_start_gps_utc_s,timing_finish_gps_utc_s,duration_s,status"
    }
}

/**
 * An autocross session: one FLAT folder under the sessions root holding the
 * course metadata, a `runs.csv` summary, and per-run logs (`run-001.fit`,
 * `run-001.csv`, `run-001-gps.csv`, ...). The folder is created when the
 * session is armed, before any run, so a session with zero completed runs is
 * still a real artifact. Free of Android types so it stays JVM-testable.
 */
class AutocrossSession private constructor(val dir: File) {
    private var runs = 0

    init {
        runs = runRecords().mapNotNull {
            RUN_STEM.find(it.stem)?.groupValues?.get(1)?.toIntOrNull() ?: it.index
        }.maxOrNull() ?: 0
    }

    /**
     * Allocates the next run stem (`run-001`, `run-002`, ...), skipping any
     * stem whose files already exist so an orphaned, uncommitted run log is
     * never overwritten.
     */
    fun nextRunStem(): String {
        var index = runs + 1
        while (true) {
            val stem = "run-%03d".format(Locale.US, index)
            val taken = dir.listFiles { f ->
                f.name == "$stem.txt" || f.name.startsWith("$stem.") || f.name.startsWith("$stem-")
            }
            if (taken == null || taken.isEmpty()) return stem
            index++
        }
    }

    /**
     * Highest `run-NNN` number known — committed rows plus run files on disk
     * (an orphaned, never-committed run still consumed its stem). Used to seed
     * run numbering when a session is resumed; 0 when the folder has no runs.
     */
    fun highestRunIndex(): Int {
        val fromFiles = (dir.listFiles() ?: emptyArray())
            .mapNotNull { RUN_STEM.find(it.name)?.groupValues?.get(1)?.toIntOrNull() }
            .maxOrNull() ?: 0
        // Lap rows share one stint stem, so the row index can outrun the stem
        // number; run rows keep index == stem.
        val fromRows = runRecords().maxOfOrNull { it.index } ?: 0
        return maxOf(runs, maxOf(fromFiles, fromRows))
    }

    /** Records a finished run under its previously allocated [stem]. */
    fun commitRun(stem: String, record: RunRecord) {
        require(record.stem == stem) { "Run record stem ${record.stem} does not match $stem" }
        runs = maxOf(runs, record.index)
        val file = File(dir, RUNS_CSV)
        if (!file.isFile) file.writeText(RunRecord.HEADER + "\n")
        file.appendText(record.csvRow() + "\n")
    }

    /** Parsed `runs.csv` rows, blank numeric fields as null. */
    fun runRecords(): List<RunRecord> {
        val file = File(dir, RUNS_CSV)
        if (!file.isFile) return emptyList()
        val rows = ArrayList<RunRecord>()
        var header = true
        file.bufferedReader().use { reader ->
        Csv.forEachRecord(reader) { r ->
            if (header) {
                header = false
                return@forEachRecord
            }
            if (r.size < 7) return@forEachRecord
            rows += RunRecord(
                r[0].toIntOrNull() ?: return@forEachRecord,
                r[1],
                r[2].toLongOrNull() ?: 0L,
                r[3].toDoubleOrNull(),
                r[4].toDoubleOrNull(),
                r[5].toDoubleOrNull(),
                r[6]
            )
        }
        }
        return rows
    }

    companion object {
        private val FOLDER_NAME = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss", Locale.US)
        private val RUN_STEM = Regex("""run-(\d{3,})""")
        const val RUNS_CSV = "runs.csv"
        const val COURSE_FILE = "course.txt"
        const val FOLDER_PREFIX = "race-"
        /** Pre-0.8 autocross sessions still load, resume and sort by timestamp. */
        const val LEGACY_FOLDER_PREFIX = "autox-"

        /** Creates a new flat session folder under [root]; never collides with an existing name. */
        fun create(root: File, metadata: Map<String, String>, course: Course, now: PhoneStamp = PhoneStamp.now()): AutocrossSession {
            // Mirror SessionLog.start: an armed track name joins the folder
            // name (`race-devens-20261108-163350`) so exports carry it too.
            val track = (metadata["track"] ?: "").lowercase(Locale.US)
                .replace(Regex("[^a-z0-9]+"), "-").trim('-')
            val base = FOLDER_PREFIX + (if (track.isEmpty()) "" else "$track-") +
                LocalDateTime.ofInstant(Instant.ofEpochMilli(now.epochMs), ZoneId.systemDefault())
                .format(FOLDER_NAME)
            var dir = File(root, base)
            var suffix = 2
            while (dir.exists()) dir = File(root, "$base-${suffix++}")
            check(dir.mkdirs()) { "Cannot create $dir" }
            File(dir, RUNS_CSV).writeText(RunRecord.HEADER + "\n")
            File(dir, COURSE_FILE).writeText(courseText(course) + buildString {
                append("start_utc=${Instant.ofEpochMilli(now.epochMs)}\n")
                append("start_epoch_ms=${now.epochMs}\n")
                append("start_elapsed_ns=${now.elapsedNs}\n")
                metadata.forEach { (key, value) -> append("$key=${value.replace('\n', ' ')}\n") }
            })
            return AutocrossSession(dir)
        }

        fun load(dir: File) = AutocrossSession(dir)

        /** The `key=value` course block shared by `course.txt` and named track files. */
        fun courseText(course: Course): String = buildString {
            append("format=race-session\n")
            append("start_lat=${course.start.center.latitude}\n")
            append("start_lon=${course.start.center.longitude}\n")
            append("start_heading_deg=${course.start.headingDeg}\n")
            append("start_width_m=${course.start.widthMeters}\n")
            append("finish_lat=${course.finish.center.latitude}\n")
            append("finish_lon=${course.finish.center.longitude}\n")
            append("finish_heading_deg=${course.finish.headingDeg}\n")
            append("finish_width_m=${course.finish.widthMeters}\n")
            append("buffer_m=${course.bufferMeters}\n")
            course.staging?.let {
                append("staging_lat=${it.latitude}\n")
                append("staging_lon=${it.longitude}\n")
            }
            append("staging_radius_m=${course.stagingRadiusMeters}\n")
            append("lapping=${if (course.lapping) 1 else 0}\n")
            course.sectors.forEachIndexed { i, g ->
                append("sector_${i}_lat=${g.center.latitude}\n")
                append("sector_${i}_lon=${g.center.longitude}\n")
                append("sector_${i}_heading_deg=${g.headingDeg}\n")
                append("sector_${i}_width_m=${g.widthMeters}\n")
            }
        }

        /** Parses the `key=value` course format; null on any missing/invalid field. */
        fun parseCourse(lines: List<String>): Course? {
            val values = lines.mapNotNull { line ->
                val eq = line.indexOf('=')
                if (eq <= 0) null else line.substring(0, eq) to line.substring(eq + 1)
            }.toMap()
            fun d(key: String) = values[key]?.toDoubleOrNull()
            return try {
                Course(
                    TimingLine(GeoPoint(d("start_lat")!!, d("start_lon")!!),
                        d("start_heading_deg")!!, d("start_width_m")!!),
                    TimingLine(GeoPoint(d("finish_lat")!!, d("finish_lon")!!),
                        d("finish_heading_deg")!!, d("finish_width_m")!!),
                    d("buffer_m") ?: 3.048,
                    d("staging_lat")?.let { lat -> GeoPoint(lat, d("staging_lon")!!) },
                    d("staging_radius_m") ?: 20.0,
                    generateSequence(0) { it + 1 }.map { i ->
                        val lat = d("sector_${i}_lat") ?: return@map null
                        val lon = d("sector_${i}_lon") ?: return@map null
                        TimingLine(GeoPoint(lat, lon),
                            d("sector_${i}_heading_deg") ?: 0.0,
                            d("sector_${i}_width_m") ?: 30.0)
                    }.takeWhile { it != null }.map { it!! }.toList(),
                    d("lapping") == 1.0
                )
            } catch (e: Exception) {
                null
            }
        }

        /** Reads a saved [Course] from a session's `course.txt`, or null. */
        fun loadCourse(dir: File): Course? {
            val file = File(dir, COURSE_FILE)
            return if (file.isFile) parseCourse(file.readLines()) else null
        }
    }
}
