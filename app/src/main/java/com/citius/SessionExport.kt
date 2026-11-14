package com.citius

import java.io.File
import java.util.Locale
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Packages a session's files into one `.zip` so a share-sheet export keeps the
 * session's identity: the archive is named after the session folder and every
 * entry lives under a top-level `<dirName>/` inside it. Videos never go into a
 * zip — copying an MP4 into cache would waste storage for no gain; they export
 * directly under a session-prefixed display name instead. Free of Android
 * types so it stays JVM-testable.
 */
object SessionExport {
    /** Already-packed formats: stored uncompressed to skip a wasted deflate pass. */
    private val PACKED_EXTENSIONS = setOf("mp4", "zip", "jpg", "png", "insv")

    private val SAFE_STEM = Regex("""[A-Za-z0-9._-]+""")
    private const val BUFFER = 64 * 1024

    /**
     * Display name for a session zip: `<dirName>.zip`, or
     * `<dirName>-<suffix>.zip` for a subset (one run, diagnostics, CSVs only).
     */
    fun zipName(dirName: String, suffix: String? = null): String {
        require(dirName.matches(SAFE_STEM)) { "Bad session dir name: $dirName" }
        return if (suffix.isNullOrEmpty()) "$dirName.zip" else "$dirName-$suffix.zip"
    }

    /**
     * Human-facing stem for an export: the session's title/track slug plus the
     * timestamp part of the folder name (`test-20261108-163350`, matching the
     * manual-session `<track>-<timestamp>` convention). Falls back to the bare
     * folder name when no usable title exists.
     */
    fun sessionLabel(dirName: String, title: String?): String {
        val slug = title.orEmpty().lowercase(Locale.US)
            .replace(Regex("[^a-z0-9]+"), "-").trim('-')
        if (slug.isEmpty()) return dirName
        val stamp = dirName.removePrefix(AutocrossSession.FOLDER_PREFIX)
            .removePrefix(AutocrossSession.LEGACY_FOLDER_PREFIX)
        val label = "$slug-$stamp"
        return if (label.matches(SAFE_STEM)) label else dirName
    }

    /** True for names that must stay out of session archives. */
    fun excludedFromZip(name: String): Boolean {
        val lower = name.lowercase(Locale.US)
        return lower.endsWith(".mp4") || lower.endsWith(".zip") ||
            lower.endsWith(".mp4.uri") || lower.endsWith(".mp4.uri.part")
    }

    /**
     * Writes [files] to [out] under a `<dirName>/` top folder. Duplicate
     * basenames keep only the first file — a zip cannot hold two identically
     * named entries — and non-files are skipped.
     */
    fun zip(dirName: String, files: List<File>, out: File) {
        require(dirName.matches(SAFE_STEM)) { "Bad session dir name: $dirName" }
        out.parentFile?.mkdirs()
        ZipOutputStream(out.outputStream().buffered()).use { stream ->
            for (file in files.distinctBy { it.name }) {
                if (!file.isFile) continue
                val entryName = "$dirName/${file.name}"
                val packed = file.extension.lowercase(Locale.US) in PACKED_EXTENSIONS
                stream.putNextEntry(if (packed) storedEntry(file, entryName) else ZipEntry(entryName))
                file.inputStream().buffered().use { it.copyTo(stream, BUFFER) }
                stream.closeEntry()
            }
        }
    }

    /**
     * A STORED entry needs its size and CRC32 up front, so packed files are
     * read twice — once here, once when the entry content is written.
     */
    private fun storedEntry(file: File, entryName: String): ZipEntry {
        val crc = CRC32()
        file.inputStream().buffered().use { input ->
            val buffer = ByteArray(BUFFER)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                crc.update(buffer, 0, read)
            }
        }
        return ZipEntry(entryName).apply {
            method = ZipEntry.STORED
            size = file.length()
            compressedSize = file.length()
            this.crc = crc.value
        }
    }
}
