package com.citius

import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * App-private storage for the sector analysis screen. Imported CSV files are
 * copied into a unique folder under [root] so the selection survives restarts;
 * original names live only as labels in `index.csv`, while the on-disk file
 * names are sanitized (`lap-000.csv`, ...). All mutations and index reads are
 * serialized on a private lock so imports/appends/clears cannot interleave,
 * including across activity instances. Free of Android types so it stays
 * JVM-testable.
 */
object AnalysisStore {
    data class ImportEntry(val fileName: String, val label: String) {
        fun file(dir: File) = File(dir, fileName)
    }

    /** Per-file import cap; keeps a rogue multi-hundred-MB pick from filling storage. */
    const val MAX_FILE_BYTES = 32L * 1024 * 1024

    const val INDEX_FILE = "index.csv"
    const val DIR_PREFIX = "import-"
    private const val CURRENT_FILE = "current"
    private val DIR_NAME = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss", Locale.US)
    private val SAFE_NAME = Regex("""[A-Za-z0-9._-]+""")
    private val LOCK = Any()

    /** Runs [block] under the store lock; use for analysis index+file reads. */
    fun <T> locked(block: () -> T): T = synchronized(LOCK, block)

    /** Deterministic internal name; the original name is only a label. */
    fun sanitizedFileName(index: Int) = "lap-%03d.csv".format(Locale.US, index)

    /** A fresh, non-colliding import folder name under [root]. */
    fun newImportDir(root: File, nowMs: Long = System.currentTimeMillis()): File {
        val base = DIR_PREFIX + LocalDateTime.ofInstant(Instant.ofEpochMilli(nowMs), ZoneId.systemDefault())
            .format(DIR_NAME)
        var dir = File(root, base)
        var suffix = 2
        while (dir.exists()) dir = File(root, "$base-${suffix++}")
        return dir
    }

    /**
     * Copies each source into a new unique import folder under [root], in
     * selection order, and marks it current. [open] must return a fresh stream
     * for the source at the same position in [labels]. Throws
     * [ImportTooLargeException] when a source exceeds [MAX_FILE_BYTES].
     */
    fun importFiles(
        root: File,
        labels: List<String>,
        nowMs: Long = System.currentTimeMillis(),
        open: (Int) -> InputStream
    ): File = locked { importInto(root, emptyList(), labels, nowMs, open) }

    /**
     * Appends [labels] after the current selection: builds a NEW import folder
     * containing the existing files (recopied) followed by the new sources, in
     * order, then flips the current pointer. The previous selection stays the
     * current one if anything fails, and its folder is preserved even after
     * success — imported copies are only removed by an explicit clear.
     */
    fun appendFiles(
        root: File,
        labels: List<String>,
        nowMs: Long = System.currentTimeMillis(),
        open: (Int) -> InputStream
    ): File = locked {
        val oldDir = current(root)
        val oldEntries = oldDir?.let(::readIndex) ?: emptyList()
        importInto(root, oldEntries.map { oldDir!! to it }, labels, nowMs, open)
    }

    /**
     * [previous] entries are recopied first (each as `(dir, entry)`), then the
     * new sources. Caller holds [LOCK]; never touches the previous folder.
     */
    private fun importInto(
        root: File,
        previous: List<Pair<File, ImportEntry>>,
        labels: List<String>,
        nowMs: Long,
        open: (Int) -> InputStream
    ): File {
        require(labels.isNotEmpty() || previous.isNotEmpty()) { "Nothing to import" }
        val dir = newImportDir(root, nowMs)
        check(dir.mkdirs()) { "Cannot create $dir" }
        try {
            val entries = ArrayList<ImportEntry>()
            previous.forEachIndexed { index, (oldDir, entry) ->
                val fileName = sanitizedFileName(index)
                entry.file(oldDir).inputStream().use { input ->
                    copyCapped(input, File(dir, fileName), entry.label)
                }
                entries += ImportEntry(fileName, entry.label)
            }
            labels.forEachIndexed { index, rawLabel ->
                val label = rawLabel.ifBlank { "File ${previous.size + index + 1}" }
                val fileName = sanitizedFileName(previous.size + index)
                open(index).use { input ->
                    copyCapped(input, File(dir, fileName), label)
                }
                entries += ImportEntry(fileName, label)
            }
            writeIndex(dir, entries)
            setCurrent(root, dir)
            return dir
        } catch (error: Exception) {
            dir.deleteRecursively()
            throw error
        }
    }

    private fun copyCapped(input: InputStream, target: File, label: String) {
        target.outputStream().use { out ->
            copyCapped(input, out, label)
        }
    }

    private fun copyCapped(input: InputStream, out: OutputStream, label: String) {
        val buffer = ByteArray(64 * 1024)
        var total = 0L
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            total += read
            if (total > MAX_FILE_BYTES) {
                throw ImportTooLargeException(label)
            }
            out.write(buffer, 0, read)
        }
    }

    class ImportTooLargeException(val label: String) : Exception(
        "'$label' is larger than ${MAX_FILE_BYTES / (1024 * 1024)} MB; export a shorter log or trim the CSV."
    )

    private fun writeIndex(dir: File, entries: List<ImportEntry>) {
        File(dir, INDEX_FILE).writeText(
            entries.joinToString("\n") { Csv.row(listOf(it.fileName, it.label)) } + "\n"
        )
    }

    /** Entries of [dir] in stored selection order; missing/broken index = empty. */
    fun readIndex(dir: File): List<ImportEntry> {
        val index = File(dir, INDEX_FILE)
        if (!index.isFile) return emptyList()
        val entries = ArrayList<ImportEntry>()
        index.bufferedReader().use { reader ->
            Csv.forEachRecord(reader) { r ->
                if (r.size < 2) return@forEachRecord
                if (r[0] == INDEX_FILE || !r[0].matches(SAFE_NAME)) return@forEachRecord
                entries += ImportEntry(r[0], r[1])
            }
        }
        return entries.filter { it.file(dir).isFile }
    }

    /** The import folder currently loaded by the analysis screen, if any. */
    fun current(root: File): File? {
        val name = runCatching { File(root, CURRENT_FILE).readText().trim() }.getOrNull()
            ?: return null
        if (!name.matches(SAFE_NAME)) return null
        val dir = File(root, name).canonicalFile
        val rootCanonical = root.canonicalFile
        if (dir.parentFile != rootCanonical || !dir.isDirectory) return null
        return dir
    }

    private fun setCurrent(root: File, dir: File) {
        check(dir.parentFile?.canonicalFile == root.canonicalFile) { "Import dir outside root" }
        File(root, CURRENT_FILE).writeText(dir.name)
    }

    /**
     * Deletes EVERY folder this store created — direct children of [root] with
     * the `import-` prefix containing an `index.csv` — plus the current
     * pointer. Only invoked on explicit user clear; unrelated directories in
     * [root] are never touched.
     */
    fun clearAll(root: File): Int = locked {
        var removed = 0
        for (dir in root.listFiles { f -> f.isDirectory } ?: emptyArray()) {
            if (!dir.name.startsWith(DIR_PREFIX)) continue
            val canonical = dir.canonicalFile
            if (canonical.parentFile != root.canonicalFile) continue
            if (!File(dir, INDEX_FILE).isFile) continue
            if (canonical.deleteRecursively()) removed++
        }
        File(root, CURRENT_FILE).delete()
        removed
    }

    /**
     * Resolves a session folder by its plain [name] under [sessionsRoot]
     * (intent extras carry the name only, never a path). Returns null for
     * anything that is not a direct child directory of the root.
     */
    fun resolveSessionDir(sessionsRoot: File, name: String?): File? {
        if (name.isNullOrBlank() || !name.matches(SAFE_NAME) || name == "." || name == "..") return null
        val root = sessionsRoot.canonicalFile
        val dir = File(root, name).canonicalFile
        return if (dir.parentFile == root && dir.isDirectory) dir else null
    }
}
