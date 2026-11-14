package com.citius

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import java.io.File
import java.io.FileNotFoundException

/**
 * Read-only [ContentProvider] exposing recorded `.fit` and `.csv` session files to
 * email clients and the Android share sheet without external storage permissions.
 * Also serves staged export `.zip` files from `cacheDir/exports` under the
 * `zips/` URI segment. A `?n=` query parameter overrides the display name a
 * share target sees, so an exported file can carry its session's name.
 */
class LogFileProvider : ContentProvider() {
    override fun onCreate(): Boolean = true

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?
    ): Cursor {
        val file = resolveFile(uri)
        val reference = if (file.isFile) null else SessionStore.readVideoReference(SessionStore.videoReferenceFile(file))
        val display = uri.getQueryParameter("n") ?: file.name
        val cols = projection ?: arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        val row = Array<Any?>(cols.size) { i ->
            when (cols[i]) {
                OpenableColumns.DISPLAY_NAME -> display
                OpenableColumns.SIZE -> reference?.sizeBytes ?: file.length()
                else -> null
            }
        }
        return MatrixCursor(cols, 1).apply { addRow(row) }
    }

    override fun getType(uri: Uri): String {
        val name = (uri.getQueryParameter("n") ?: uri.lastPathSegment)?.lowercase() ?: ""
        return when {
            name.endsWith(".csv") -> "text/csv"
            name.endsWith(".zip") -> "application/zip"
            name.endsWith(".mp4") -> "video/mp4"
            name.endsWith(".fit") -> "application/octet-stream"
            name.endsWith(".txt") || name.endsWith(".log") -> "text/plain"
            else -> "application/octet-stream"
        }
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        if (mode != "r") throw SecurityException("LogFileProvider is read-only")
        val file = resolveFile(uri)
        if (file.isFile) return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
        val reference = SessionStore.readVideoReference(SessionStore.videoReferenceFile(file))
            ?: throw FileNotFoundException(uri.toString())
        return PhoneVideoGallery.openReference(context ?: throw FileNotFoundException("No context"), reference)
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0

    private fun resolveFile(uri: Uri): File {
        val ctx = context ?: throw FileNotFoundException("No context")
        val segments = uri.pathSegments
        if (segments.size != 2) throw FileNotFoundException("Invalid URI path: $uri")
        val root = if (segments[0] == ZIP_SEGMENT) {
            File(ctx.cacheDir, ZIP_DIR).canonicalFile
        } else {
            File(sessionsRoot(ctx), segments[0]).canonicalFile
        }
        val target = File(root, segments[1]).canonicalFile
        val rootPrefix = root.path + File.separator
        if (!target.path.startsWith(rootPrefix)) {
            throw SecurityException("Path outside export root")
        }
        return target
    }

    companion object {
        /** URI segment serving staged export zips from `cacheDir/exports`. */
        const val ZIP_SEGMENT = "zips"
        const val ZIP_DIR = "exports"

        fun authority(context: Context): String = "${context.packageName}.fileprovider"

        fun sessionsRoot(context: Context): File =
            File(context.getExternalFilesDir(null) ?: context.filesDir, "sessions")

        /** Directory holding staged `.zip` exports; also reachable via [uriForZip]. */
        fun exportStagingDir(context: Context): File = File(context.cacheDir, ZIP_DIR)

        fun uriForFile(
            context: Context,
            sessionDirName: String,
            fileName: String,
            displayName: String? = null
        ): Uri =
            Uri.Builder()
                .scheme("content")
                .authority(authority(context))
                .appendPath(sessionDirName)
                .appendPath(fileName)
                .apply { if (displayName != null) appendQueryParameter("n", displayName) }
                .build()

        fun uriForZip(context: Context, fileName: String, displayName: String): Uri =
            Uri.Builder()
                .scheme("content")
                .authority(authority(context))
                .appendPath(ZIP_SEGMENT)
                .appendPath(fileName)
                .appendQueryParameter("n", displayName)
                .build()
    }
}
