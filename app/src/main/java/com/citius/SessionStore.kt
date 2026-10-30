package com.citius

import java.io.File
import java.util.Locale

/**
 * Browses and maintains the on-device session folders under the sessions root
 * (see [LogFileProvider.sessionsRoot]). Free of Android types so it stays JVM-testable.
 */
object SessionStore {
    data class Info(
        val dir: File,
        val name: String,
        val fit: File?,
        val csv: File?,
        val sizeBytes: Long,
        val fileCount: Int,
        /** `runs.csv` summary of an autocross session, if present. */
        val runs: File? = null,
        /** Per-run `run-NNN.fit` / `run-NNN.csv` files of an autocross session. */
        val runFiles: List<File> = emptyList(),
        /** `course.txt` marker of an autocross session, present even with zero runs. */
        val course: File? = null
    ) {
        /** True once the session produced a shareable .fit or .csv file. */
        val hasData get() = fit != null || csv != null || runFiles.isNotEmpty() || runs != null

        /** Finalized .fit/.csv files a share sheet or email client can attach. */
        val shareable get() = (listOfNotNull(fit, csv) + runFiles + listOfNotNull(runs)).filter { it.isFile }

        /** True for an autocross session folder (flat run files, no legacy stem files). */
        val isAutocross get() = course != null || runFiles.isNotEmpty() || runs != null
    }

    /** All session folders, newest first, including ones with no .fit/.csv yet. */
    fun list(root: File): List<Info> =
        (root.listFiles { f -> f.isDirectory } ?: emptyArray())
            .map(::info)
            // Strip the autox- prefix so sessions sort by timestamp, not name.
            .sortedByDescending { it.name.removePrefix(AutocrossSession.FOLDER_PREFIX) }

    fun info(dir: File): Info {
        val children = dir.listFiles { f -> f.isFile } ?: emptyArray()
        return Info(
            dir = dir,
            name = dir.name,
            fit = children.firstOrNull { it.name == "${dir.name}.fit" },
            csv = children.firstOrNull { it.name == "${dir.name}.csv" },
            sizeBytes = children.sumOf { it.length() },
            fileCount = children.size,
            runs = children.firstOrNull { it.name == AutocrossSession.RUNS_CSV },
            runFiles = children.filter { it.name.matches(RUN_FILE) }.sortedBy { it.name },
            course = children.firstOrNull { it.name == AutocrossSession.COURSE_FILE }
        )
    }

    private val RUN_FILE = Regex("""run-\d{3,}\.(fit|csv)""")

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
