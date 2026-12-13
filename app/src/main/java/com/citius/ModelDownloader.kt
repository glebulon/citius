package com.citius

import android.app.DownloadManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import androidx.core.net.toUri

/**
 * Thin Android wrapper around the system DownloadManager. No new library,
 * permission or background service: the download keeps going if Citius is
 * closed, resumes after network drops, respects Wi-Fi-only, and shows a
 * system notification. The file lands in the app's own external storage,
 * which Android deletes on uninstall.
 *
 * Hugging Face redirects `/resolve/` links to a short-lived CDN URL; if the
 * download fails after a long pause, restart from the original URL.
 */
object ModelDownloader {

    fun start(context: Context, model: ModelCatalog.Model, mobileData: Boolean): Long {
        val root = context.getExternalFilesDir(null)!!
        ModelStore.dir(root).mkdirs()
        val partial = ModelStore.downloadFile(root, model)
        if (partial.exists()) partial.delete()

        val request = DownloadManager.Request(model.url.toUri())
            .setTitle("Citius AI coach model")
            .setDescription("${model.displayName}, %.1f GB".format(model.sizeBytes / (1024.0 * 1024 * 1024)))
            .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE)
            // DownloadManager writes directly into the partial file.
            .setDestinationUri(partial.toUri())
            .setAllowedOverMetered(mobileData)
            .setAllowedOverRoaming(mobileData)
        val dm = context.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
        val id = dm.enqueue(request)
        ModelStore.writeDownloadState(root, ModelStore.Download(id, model.id, System.currentTimeMillis(), mobileData))
        return id
    }

    fun cancel(context: Context) {
        val root = context.getExternalFilesDir(null) ?: return
        val state = ModelStore.downloadState(root) ?: return
        val dm = context.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
        dm.remove(state.downloadId)
        ModelCatalog.forId(state.modelId)?.let { ModelStore.downloadFile(root, it).delete() }
        ModelStore.clearDownloadState(root)
    }

    /** Progress bytes/total for the in-flight download, or null. */
    fun progress(context: Context): Pair<Long, Long>? {
        val root = context.getExternalFilesDir(null) ?: return null
        val state = ModelStore.downloadState(root) ?: return null
        val dm = context.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
        val cursor = dm.query(DownloadManager.Query().setFilterById(state.downloadId)) ?: return null
        cursor.use {
            if (!it.moveToFirst()) return null
            val got = it.getLong(it.getColumnIndexOrThrow(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR))
            val total = it.getLong(it.getColumnIndexOrThrow(DownloadManager.COLUMN_TOTAL_SIZE_BYTES))
            return got to total
        }
    }

    enum class Completion { INSTALLED, CORRUPT, FAILED, IRRELEVANT }

    /**
     * Called from the completion broadcast (and re-checked when the app opens,
     * in case the broadcast fired while Citius wasn't running). Verifies the
     * hash and installs, or cleans up a failure. Hash verification is heavy;
     * callers must run it off the main thread and skip it while recording.
     */
    fun onCompletion(context: Context, downloadId: Long): Completion {
        val root = context.getExternalFilesDir(null) ?: return Completion.IRRELEVANT
        val state = ModelStore.downloadState(root) ?: return Completion.IRRELEVANT
        if (state.downloadId != downloadId) return Completion.IRRELEVANT
        val model = ModelCatalog.forId(state.modelId) ?: return Completion.IRRELEVANT

        val dm = context.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
        val cursor = dm.query(DownloadManager.Query().setFilterById(downloadId)) ?: return Completion.FAILED
        val status = cursor.use {
            if (!it.moveToFirst()) return Completion.FAILED
            it.getInt(it.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS))
        }
        if (status != DownloadManager.STATUS_SUCCESSFUL) {
            ModelStore.downloadFile(root, model).delete()
            ModelStore.clearDownloadState(root)
            return Completion.FAILED
        }
        // Size fast-path, then the streamed hash.
        if (!ModelStore.matchesCatalog(root, model)) {
            ModelStore.downloadFile(root, model).delete()
            ModelStore.clearDownloadState(root)
            return Completion.CORRUPT
        }
        ModelStore.install(root, model)
        return Completion.INSTALLED
    }

    /** Registers a receiver for download completions. Callers own the lifecycle. */
    fun completionReceiver(onDone: (Long) -> Unit): Pair<BroadcastReceiver, IntentFilter> {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.action == DownloadManager.ACTION_DOWNLOAD_COMPLETE) {
                    onDone(intent.getLongExtra(DownloadManager.EXTRA_DOWNLOAD_ID, -1))
                }
            }
        }
        return receiver to IntentFilter(DownloadManager.ACTION_DOWNLOAD_COMPLETE)
    }
}
