package com.citius

import java.io.File
import java.security.MessageDigest
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * Model install/download state in `models/` under the app's external files
 * dir. The heavy lifting (download, resume, network policy) is Android's
 * DownloadManager; this is the bookkeeping: what is installed, what is
 * downloading, hash verification, and stale-state cleanup. JVM-testable.
 */
object ModelStore {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    @Serializable
    data class Installed(val id: String, val file: String, val sizeBytes: Long, val sha256: String)

    @Serializable
    data class Download(val downloadId: Long, val modelId: String, val startedMs: Long,
                        val mobileData: Boolean = false)

    @Serializable
    data class Benchmark(
        val modelId: String, val loadMs: Long, val ttftMs: Long,
        val decodeTokensPerSecond: Double, val peakRssBytes: Long, val gpu: Boolean
    )

    fun dir(root: File) = File(root, "models")
    fun modelFile(root: File, model: ModelCatalog.Model) = File(dir(root), model.file)
    fun downloadFile(root: File, model: ModelCatalog.Model) = File(dir(root), model.file + ".download")
    private fun installedFile(root: File) = File(dir(root), "installed.json")
    private fun downloadStateFile(root: File) = File(dir(root), "download.json")
    fun benchmarksFile(root: File) = File(dir(root), "benchmarks.csv")
    /** Written before a GPU benchmark load, cleared after; presence means the GPU crashed. */
    fun gpuCrashMarkerFile(root: File) = File(dir(root), "gpu-benchmark-running")

    fun installed(root: File): Installed? = runCatching {
        json.decodeFromString(Installed.serializer(), installedFile(root).readText())
    }.getOrNull()?.takeIf { File(dir(root), it.file).isFile }

    fun writeInstalled(root: File, installed: Installed) {
        dir(root).mkdirs()
        installedFile(root).writeText(json.encodeToString(Installed.serializer(), installed))
    }

    fun downloadState(root: File): Download? = runCatching {
        json.decodeFromString(Download.serializer(), downloadStateFile(root).readText())
    }.getOrNull()

    fun writeDownloadState(root: File, state: Download) {
        dir(root).mkdirs()
        downloadStateFile(root).writeText(json.encodeToString(Download.serializer(), state))
    }

    fun clearDownloadState(root: File) {
        downloadStateFile(root).delete()
    }

    /** Streamed SHA-256; large files never load into memory. */
    fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().buffered(1024 * 1024).use { input ->
            val buffer = ByteArray(1024 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    /** Size fast-path before the expensive hash. */
    fun matchesCatalog(root: File, model: ModelCatalog.Model): Boolean {
        val file = downloadFile(root, model)
        if (!file.isFile || file.length() != model.sizeBytes) return false
        return sha256(file) == model.sha256
    }

    /**
     * Installs a verified download: renames `<file>.download` into place and
     * writes installed.json. Caller must have verified the hash first.
     */
    fun install(root: File, model: ModelCatalog.Model): Installed {
        val from = downloadFile(root, model)
        require(from.isFile) { "download file missing" }
        require(from.length() == model.sizeBytes) { "download size mismatch" }
        val to = modelFile(root, model)
        if (to.exists()) to.delete()
        check(from.renameTo(to)) { "cannot move download into place" }
        val installed = Installed(model.id, model.file, model.sizeBytes, model.sha256)
        writeInstalled(root, installed)
        clearDownloadState(root)
        return installed
    }

    fun deleteInstalled(root: File) {
        installed(root)?.let { File(dir(root), it.file).delete() }
        installedFile(root).delete()
    }

    /** On launch: drop partial downloads whose state is gone, and stale state without files. */
    fun cleanStale(root: File, downloadInProgress: Boolean) {
        if (!downloadInProgress) {
            clearDownloadState(root)
            dir(root).listFiles { f -> f.name.endsWith(".download") }?.forEach { it.delete() }
        }
    }

    fun appendBenchmark(root: File, b: Benchmark) {
        dir(root).mkdirs()
        val file = benchmarksFile(root)
        if (!file.isFile) {
            file.writeText("model,gpu,load_ms,ttft_ms,decode_tps,peak_rss_mb\n")
        }
        file.appendText(Csv.row(listOf(b.modelId, b.gpu, b.loadMs, b.ttftMs,
            String.format(java.util.Locale.US, "%.1f", b.decodeTokensPerSecond),
            b.peakRssBytes / (1024 * 1024))) + "\n")
    }

    /** The measured peak RSS for free-memory checks; null until benchmarked. */
    fun peakRss(root: File, modelId: String): Long? {
        val file = benchmarksFile(root)
        if (!file.isFile) return null
        var peakMb: Long? = null
        file.bufferedReader().use { reader ->
            Csv.forEachRecord(reader) { row ->
                if (row.getOrNull(0) == modelId) {
                    val mb = row.getOrNull(5)?.toLongOrNull()
                    if (mb != null) peakMb = maxOf(peakMb ?: 0, mb)
                }
            }
        }
        return peakMb?.let { it * 1024 * 1024 }
    }
}
