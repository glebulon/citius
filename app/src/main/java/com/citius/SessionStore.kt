package com.citius

import java.io.File
import java.util.Locale

/**
 * Browses and maintains the on-device session folders under the sessions root
 * (see [LogFileProvider.sessionsRoot]). Free of Android types so it stays JVM-testable.
 */
object SessionStore {
    data class VideoReference(val name: String, val uri: String, val sizeBytes: Long)

    fun videoReferenceFile(video: File) = File(video.parentFile, video.name + ".uri")

    fun readVideoReference(file: File): VideoReference? = runCatching {
        if (!file.name.endsWith(".mp4.uri") || !file.isFile) return@runCatching null
        val lines = file.readLines()
        val uri = lines.firstOrNull { it.startsWith("uri=") }?.removePrefix("uri=") ?: return@runCatching null
        if (!uri.startsWith("content://media/") && !uri.startsWith("file:///")) return@runCatching null
        val size = lines.firstOrNull { it.startsWith("size_bytes=") }
            ?.removePrefix("size_bytes=")?.toLongOrNull()?.takeIf { it >= 0 } ?: return@runCatching null
        VideoReference(file.name.removeSuffix(".uri"), uri, size)
    }.getOrNull()

    data class Info(
        val dir: File,
        val name: String,
        val fit: File?,
        val csv: File?,
        /** Size of the exportable data files; phone videos are excluded (shared separately, see [videos]). */
        val sizeBytes: Long,
        val fileCount: Int,
        /** `runs.csv` summary of an autocross session, if present. */
        val runs: File? = null,
        /** Per-run `run-NNN.fit` / `run-NNN.csv` files of an autocross session. */
        val runFiles: List<File> = emptyList(),
        /** `course.txt` marker of an autocross session, present even with zero runs. */
        val course: File? = null,
        /** `run-NNN-clock.csv` / `clock.csv` clock-reference logs the overlay needs for alignment. */
        val clockFiles: List<File> = emptyList(),
        /**
         * Auxiliary per-run/session logs (`run-NNN-events.csv`, `camera.csv`,
         * `nmea.csv`, `gps.csv`, `obd.csv`) and `.txt` metadata —
         * the diagnostic detail behind the unified CSV.
         */
        val auxFiles: List<File> = emptyList(),
        /** Phone-camera videos: `<session>.mp4` or per-run `run-NNN.mp4`. */
        val videos: List<File> = emptyList(),
        /** User-assigned session name from the metadata `name=` key, if set. */
        val title: String? = null,
        /** Videos recorded directly into DCIM; only their small links live in this session. */
        val galleryVideos: List<VideoReference> = emptyList()
    ) {
        val videoCount get() = videos.size + galleryVideos.size
        val videoBytes get() = videos.sumOf { it.length() } + galleryVideos.sumOf { it.sizeBytes }

        val displayName get() = title?.let { "$it ($name)" } ?: name

        /** True once the session produced a shareable .fit or .csv file. */
        val hasData get() = fit != null || csv != null || runFiles.isNotEmpty() || runs != null

        /** Finalized .fit/.csv/.mp4 files a share sheet or email client can attach. */
        val shareable get() = (listOfNotNull(fit, csv) + runFiles + clockFiles + listOfNotNull(runs) + videos).filter { it.isFile }

        /** True for an autocross session folder (flat run files, no legacy stem files). */
        val isAutocross get() = course != null || runFiles.isNotEmpty() || runs != null
    }

    /** All session folders, newest first, including ones with no .fit/.csv yet. */
    fun list(root: File): List<Info> =
        (root.listFiles { f -> f.isDirectory } ?: emptyArray())
            .map(::info)
            // Strip the session prefix (race- and legacy autox-) so folders
            // sort by timestamp, not name.
            .sortedByDescending {
                it.name.removePrefix(AutocrossSession.FOLDER_PREFIX)
                    .removePrefix(AutocrossSession.LEGACY_FOLDER_PREFIX)
            }

    fun info(dir: File): Info {
        val children = dir.listFiles { f -> f.isFile } ?: emptyArray()
        val csv = children.firstOrNull { it.name == "${dir.name}.csv" }
        val runs = children.firstOrNull { it.name == AutocrossSession.RUNS_CSV }
        val runFiles = children.filter { it.name.matches(RUN_FILE) }
        val course = children.firstOrNull { it.name == AutocrossSession.COURSE_FILE }
        val isAutocross = course != null || runFiles.isNotEmpty() || runs != null
        return Info(
            dir = dir,
            name = dir.name,
            fit = children.firstOrNull { it.name == "${dir.name}.fit" },
            csv = csv,
            sizeBytes = children.filterNot { it.name.endsWith(".mp4") }.sumOf { it.length() },
            fileCount = children.size,
            runs = runs,
            runFiles = runFiles.sortedBy { it.name },
            course = course,
            clockFiles = children.filter { it.name.matches(CLOCK_FILE) }.sortedBy { it.name },
            auxFiles = children.filter {
                it.name.matches(AUX_FILE) || it.name.endsWith(".txt") || it.name.endsWith(".log")
            }.sortedBy { it.name },
            videos = children.filter { it.name.endsWith(".mp4") }.sortedBy { it.name },
            title = readTitle(dir, csv, isAutocross),
            galleryVideos = children.mapNotNull(::readVideoReference).sortedBy { it.name }
        )
    }

    /**
     * Display title: `name=` (user rename) from `course.txt` (autocross) or
     * `<stem>.txt` (manual session), falling back to the `track=` key written
     * when the session was armed from a saved track.
     */
    private fun readTitle(dir: File, csv: File?, autocross: Boolean): String? {
        val file = if (autocross) File(dir, AutocrossSession.COURSE_FILE)
            else csv?.let { File(dir, it.nameWithoutExtension + ".txt") }
        val lines = file?.takeIf { it.isFile }?.readLines() ?: return null
        fun value(key: String) = lines.firstOrNull { it.startsWith("$key=") }
            ?.substringAfter('=')?.takeIf { it.isNotBlank() }
        return value("name") ?: value("track")
    }

    private val RUN_FILE = Regex("""run-\d{3,}\.(fit|csv)""")
    private val CLOCK_FILE = Regex("""(run-\d{3,}-)?clock\.csv""")
    private val AUX_FILE = Regex("""(run-\d{3,}-)?(camera|gps|obd|nmea)\.csv""")

    /** Deletes a session folder, but only if it is directly inside [root]. */
    fun delete(root: File, dir: File): Boolean {
        val target = dir.canonicalFile
        if (target.parentFile != root.canonicalFile || !target.isDirectory) return false
        return target.deleteRecursively()
    }

    fun formatSize(bytes: Long): String = when {
        bytes >= 1_000_000 -> String.format(Locale.US, "%.1f MB", bytes / 1e6)
        bytes >= 1_000 -> String.format(Locale.US, "%.0f KB", bytes / 1e3)
        else -> "$bytes B"
    }
}
