package com.citius

import android.content.pm.ProviderInfo
import android.provider.OpenableColumns
import java.io.File
import java.io.FileNotFoundException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class LogFileProviderTest {
    private val appContext: android.content.Context = RuntimeEnvironment.getApplication()
    private val provider = LogFileProvider().apply {
        attachInfo(appContext, ProviderInfo().apply {
            authority = LogFileProvider.authority(appContext)
        })
    }

    private fun sessionFile(name: String = "run.csv"): File {
        val dir = File(LogFileProvider.sessionsRoot(appContext), "session-1").apply { mkdirs() }
        return File(dir, name).apply { writeText("a,b,c\n") }
    }

    @Test fun uriHelpersBuildTheExpectedContentUris() {
        assertEquals("${appContext.packageName}.fileprovider", LogFileProvider.authority(appContext))

        val uri = LogFileProvider.uriForFile(appContext, "session-1", "run.csv", "Pretty name.csv")
        assertEquals("content", uri.scheme)
        assertEquals(listOf("session-1", "run.csv"), uri.pathSegments)
        assertEquals("Pretty name.csv", uri.getQueryParameter("n"))

        val zip = LogFileProvider.uriForZip(appContext, "export.zip", "My export.zip")
        assertEquals(listOf("zips", "export.zip"), zip.pathSegments)

        assertEquals(File(appContext.cacheDir, "exports"), LogFileProvider.exportStagingDir(appContext))
        assertTrue(LogFileProvider.sessionsRoot(appContext).name == "sessions")
    }

    @Test fun mimeTypesFollowFileExtensions() {
        val cases = mapOf(
            "a.csv" to "text/csv", "a.zip" to "application/zip", "a.mp4" to "video/mp4",
            "a.fit" to "application/octet-stream", "a.txt" to "text/plain",
            "a.log" to "text/plain", "a.bin" to "application/octet-stream")
        for ((name, mime) in cases) {
            assertEquals(mime, provider.getType(LogFileProvider.uriForFile(appContext, "s", name)))
        }
        // The share display name wins over the real extension.
        val renamed = LogFileProvider.uriForFile(appContext, "s", "a.bin", "renamed.csv")
        assertEquals("text/csv", provider.getType(renamed))
    }

    @Test fun queryReportsDisplayNameAndSize() {
        val file = sessionFile()
        val uri = LogFileProvider.uriForFile(appContext, "session-1", file.name, "Shown.csv")
        provider.query(uri, null, null, null, null).use { cursor ->
            assertTrue(cursor.moveToFirst())
            assertEquals("Shown.csv", cursor.getString(0))
            assertEquals(file.length(), cursor.getLong(1))
        }
        // Custom projection keeps column order and drops unknown columns.
        provider.query(uri, arrayOf(OpenableColumns.SIZE, "bogus"), null, null, null).use { cursor ->
            assertTrue(cursor.moveToFirst())
            assertEquals(file.length(), cursor.getLong(0))
            assertTrue(cursor.isNull(1))
        }
    }

    @Test fun openFileServesRealFilesAndRejectsWrites() {
        val file = sessionFile()
        val uri = LogFileProvider.uriForFile(appContext, "session-1", file.name)
        provider.openFile(uri, "r").use { fd ->
            assertTrue(fd.statSize == file.length())
        }
        assertThrows(SecurityException::class.java) { provider.openFile(uri, "w") }

        val missing = LogFileProvider.uriForFile(appContext, "session-1", "gone.csv")
        assertThrows(FileNotFoundException::class.java) { provider.openFile(missing, "r") }
    }

    @Test fun malformedAndEscapingPathsAreRejected() {
        val shallow = android.net.Uri.parse("content://${LogFileProvider.authority(appContext)}/one")
        assertThrows(FileNotFoundException::class.java) { provider.query(shallow, null, null, null, null) }

        val escape = android.net.Uri.parse(
            "content://${LogFileProvider.authority(appContext)}/session-1/%2E%2E%2Fpasswd")
        assertThrows(SecurityException::class.java) { provider.query(escape, null, null, null, null) }
    }

    @Test fun zipSegmentReadsFromTheExportStagingDir() {
        val staged = File(LogFileProvider.exportStagingDir(appContext).apply { mkdirs() }, "out.zip")
            .apply { writeText("zip-bytes") }
        val uri = LogFileProvider.uriForZip(appContext, "out.zip", "Export.zip")
        provider.openFile(uri, "r").use { fd ->
            assertEquals(staged.length(), fd.statSize)
        }
    }

    @Test fun writeOperationsAreNoOps() {
        val uri = LogFileProvider.uriForFile(appContext, "s", "f.csv")
        assertNull(provider.insert(uri, null))
        assertEquals(0, provider.delete(uri, null, null))
        assertEquals(0, provider.update(uri, null, null, null))
    }
}
