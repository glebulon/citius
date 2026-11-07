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
        val cols = projection ?: arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        val row = Array<Any?>(cols.size) { i ->
            when (cols[i]) {
                OpenableColumns.DISPLAY_NAME -> file.name
                OpenableColumns.SIZE -> file.length()
                else -> null
            }
        }
        return MatrixCursor(cols, 1).apply { addRow(row) }
    }

    override fun getType(uri: Uri): String {
        val name = uri.lastPathSegment?.lowercase() ?: ""
        return when {
            name.endsWith(".csv") -> "text/csv"
            name.endsWith(".fit") -> "application/octet-stream"
            name.endsWith(".txt") || name.endsWith(".log") -> "text/plain"
            else -> "application/octet-stream"
        }
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        if (mode != "r") throw SecurityException("LogFileProvider is read-only")
        val file = resolveFile(uri)
        if (!file.isFile) throw FileNotFoundException(uri.toString())
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0

    private fun resolveFile(uri: Uri): File {
        val ctx = context ?: throw FileNotFoundException("No context")
        val root = sessionsRoot(ctx).canonicalFile
        val segments = uri.pathSegments
        if (segments.size != 2) throw FileNotFoundException("Invalid URI path: $uri")
        val target = File(File(root, segments[0]), segments[1]).canonicalFile
        val rootPrefix = root.path + File.separator
        if (!target.path.startsWith(rootPrefix)) {
            throw SecurityException("Path outside sessions root")
        }
        return target
    }

    companion object {
        fun authority(context: Context): String = "${context.packageName}.fileprovider"

        fun sessionsRoot(context: Context): File =
            File(context.getExternalFilesDir(null) ?: context.filesDir, "sessions")

        fun uriForFile(context: Context, sessionDirName: String, fileName: String): Uri =
            Uri.Builder()
                .scheme("content")
                .authority(authority(context))
                .appendPath(sessionDirName)
                .appendPath(fileName)
                .build()
    }
}
