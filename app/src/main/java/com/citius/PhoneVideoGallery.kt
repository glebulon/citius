package com.citius

import android.content.ContentValues
import android.content.Context
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import java.io.File
import java.io.FileNotFoundException
import java.nio.file.Files

/** Owns the recorder's DCIM output. Session folders contain links, never video copies. */
object PhoneVideoGallery {
    const val DIRECTORY = "DCIM/Citius"

    class Recording internal constructor(
        private val context: Context,
        val sessionFile: File,
        val uri: Uri,
        val descriptor: ParcelFileDescriptor,
        private val partial: File? = null,
        private val completed: File? = null
    ) {
        private val reference = SessionStore.videoReferenceFile(sessionFile)
        private val pendingReference = File(reference.path + ".part")
        private var finalized = false
        private var discarded = false

        internal fun remember() {
            pendingReference.writeText("uri=$uri\nsize_bytes=0\n")
        }

        /** Called only after MediaRecorder.stop succeeds. No video bytes are moved or copied. */
        fun finish() {
            check(!discarded && !finalized) { "This video has already been closed" }
            val size = descriptor.statSize
            descriptor.close()
            check(size > 0) { "The recorded video is empty" }
            if (Build.VERSION.SDK_INT >= 29) {
                check(context.contentResolver.update(uri, ContentValues().apply {
                    put(MediaStore.Video.Media.IS_PENDING, 0)
                }, null, null) == 1) { "Could not publish the DCIM video" }
            } else {
                // Android 9 has no pending MediaStore entries. Rename within DCIM, then scan.
                Files.move(partial!!.toPath(), completed!!.toPath())
                MediaScannerConnection.scanFile(context, arrayOf(completed.absolutePath), arrayOf("video/mp4"), null)
            }
            finalized = true
            pendingReference.writeText("uri=$uri\nsize_bytes=$size\n")
            Files.move(pendingReference.toPath(), reference.toPath())
        }

        /** Cancelled/failed starts and failed stops must not leave a broken gallery video. */
        fun discard() {
            if (discarded || finalized) return
            runCatching { descriptor.close() }
            if (partial != null) partial.delete()
            else context.contentResolver.delete(uri, null, null)
            pendingReference.delete()
            discarded = true
        }
    }

    fun create(context: Context, sessionFile: File): Recording {
        require(sessionFile.extension == "mp4")
        check(!sessionFile.exists() && !SessionStore.videoReferenceFile(sessionFile).exists() &&
            !File(SessionStore.videoReferenceFile(sessionFile).path + ".part").exists()) {
            "This log already has a phone video"
        }
        val name = "${sessionFile.parentFile!!.name}-${sessionFile.name}"
        val recording = if (Build.VERSION.SDK_INT >= 29) createMediaStore(context, sessionFile, name)
            else createLegacy(context, sessionFile, name)
        try {
            recording.remember()
            return recording
        } catch (error: Exception) {
            runCatching { recording.discard() }
            throw error
        }
    }

    @android.annotation.TargetApi(29)
    private fun createMediaStore(context: Context, sessionFile: File, name: String): Recording {
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, name)
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.RELATIVE_PATH, "$DIRECTORY/")
            put(MediaStore.Video.Media.DATE_TAKEN, System.currentTimeMillis())
            put(MediaStore.Video.Media.IS_PENDING, 1)
        }
        val uri = checkNotNull(resolver.insert(
            MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), values
        )) { "Could not create the DCIM video" }
        try {
            val descriptor = checkNotNull(resolver.openFileDescriptor(uri, "rw")) { "Could not open the DCIM video" }
            return Recording(context, sessionFile, uri, descriptor)
        } catch (error: Exception) {
            runCatching { resolver.delete(uri, null, null) }
            throw error
        }
    }

    @Suppress("DEPRECATION")
    private fun legacyFolder() = File(
        Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DCIM), "Citius")

    private fun createLegacy(context: Context, sessionFile: File, name: String): Recording {
        val folder = legacyFolder()
        check(folder.isDirectory || folder.mkdirs()) { "Could not create $DIRECTORY" }
        var completed = File(folder, name)
        var partial = File(folder, ".${completed.name}.part")
        var suffix = 2
        while (completed.exists() || !partial.createNewFile()) {
            completed = File(folder, "${name.removeSuffix(".mp4")}-${suffix++}.mp4")
            partial = File(folder, ".${completed.name}.part")
        }
        try {
            return Recording(context, sessionFile, Uri.fromFile(completed),
                ParcelFileDescriptor.open(partial, ParcelFileDescriptor.MODE_READ_WRITE), partial, completed)
        } catch (error: Exception) {
            partial.delete()
            throw error
        }
    }

    /** Used by our read-only share provider; a link cannot expose an arbitrary local file. */
    fun openReference(context: Context, reference: SessionStore.VideoReference): ParcelFileDescriptor {
        val uri = Uri.parse(reference.uri)
        if (uri.scheme == "content" && uri.authority == MediaStore.AUTHORITY) {
            return context.contentResolver.openFileDescriptor(uri, "r")
                ?: throw FileNotFoundException(reference.name)
        }
        if (uri.scheme == "file") {
            val file = File(uri.path ?: throw FileNotFoundException(reference.name)).canonicalFile
            if (file.parentFile == legacyFolder().canonicalFile && file.extension == "mp4") {
                return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
            }
        }
        throw SecurityException("Invalid phone-video link")
    }
}
