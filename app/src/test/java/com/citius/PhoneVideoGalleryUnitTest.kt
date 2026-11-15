package com.citius

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import java.io.File
import java.io.FileNotFoundException
import java.io.FileOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContentResolver

@RunWith(RobolectricTestRunner::class)
class PhoneVideoGalleryUnitTest {
    @get:Rule val temp = TemporaryFolder()
    private val context = RuntimeEnvironment.getApplication()

    private fun sessionFile(): File = File(temp.newFolder("session"), "video.mp4")

    private fun write(recording: PhoneVideoGallery.Recording, bytes: ByteArray) {
        // Deliberately not closed: it would close the shared FileDescriptor under the PFD.
        FileOutputStream(recording.descriptor.fileDescriptor).apply { write(bytes); flush() }
    }

    /** A stand-in for the system MediaStore, routed by content authority. */
    private class FakeMediaStore : ContentProvider() {
        val files = HashMap<String, File>()

        companion object {
            fun register(context: Context): FakeMediaStore = FakeMediaStore().apply {
                attachInfo(context, android.content.pm.ProviderInfo().apply {
                    authority = MediaStore.AUTHORITY
                    exported = true
                })
                ShadowContentResolver.registerProviderInternal(MediaStore.AUTHORITY, this)
            }
        }
        override fun onCreate() = true
        override fun insert(uri: Uri, values: ContentValues?): Uri {
            val child = Uri.withAppendedPath(uri, "${files.size + 1}")
            files[child.toString()] = File.createTempFile("citius-video", ".mp4")
            return child
        }
        override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor =
            ParcelFileDescriptor.open(files.getValue(uri.toString()),
                ParcelFileDescriptor.MODE_READ_WRITE)
        override fun update(uri: Uri, values: ContentValues?, s: String?, a: Array<out String>?) = 1
        override fun delete(uri: Uri, s: String?, a: Array<out String>?) = files.remove(uri.toString()).let { 1 }
        override fun query(u: Uri, p: Array<out String>?, s: String?, a: Array<out String>?, o: String?): Cursor? = null
        override fun getType(uri: Uri) = "video/mp4"
    }

    @Test fun createRejectsNonVideoAndDuplicateNames() {
        assertThrows(IllegalArgumentException::class.java) {
            PhoneVideoGallery.create(context, File(temp.root, "data.csv"))
        }
        val existing = sessionFile().apply { writeText("already here") }
        assertThrows(IllegalStateException::class.java) {
            PhoneVideoGallery.create(context, existing)
        }
    }

    @Test fun sdk29CreatesPublishesAndReopensThroughMediaStore() {
        val store = FakeMediaStore.register(context)

        val session = sessionFile()
        val recording = PhoneVideoGallery.create(context, session)
        assertEquals("media", recording.uri.authority)
        write(recording, "mp4-payload".toByteArray())
        recording.finish()

        val reference = SessionStore.readVideoReference(SessionStore.videoReferenceFile(session))!!
        assertEquals(recording.uri.toString(), reference.uri)
        assertEquals("mp4-payload".length.toLong(), reference.sizeBytes)

        // The stored link reopens for sharing through the provider.
        PhoneVideoGallery.openReference(context, reference).use {
            assertEquals(reference.sizeBytes, it.statSize)
        }
        assertThrows(IllegalStateException::class.java) { recording.finish() }
        recording.discard() // Finalized: a no-op.
    }

    @Test fun discardRemovesThePendingMediaStoreEntry() {
        val store = FakeMediaStore.register(context)
        val recording = PhoneVideoGallery.create(context, sessionFile())
        val uri = recording.uri.toString()
        assertTrue(store.files.containsKey(uri))
        recording.discard()
        assertTrue(store.files.isEmpty())
        recording.discard() // Idempotent.
    }

    @Test @Config(sdk = [28]) fun legacyRecorderRenamesThePartialFileInsideDcim() {
        val session = sessionFile()
        val recording = PhoneVideoGallery.create(context, session)
        assertEquals("file", recording.uri.scheme)
        write(recording, "legacy-video".toByteArray())
        recording.finish()

        val completed = File(recording.uri.path!!)
        assertTrue(completed.isFile)
        assertEquals(File(Environment.getExternalStoragePublicDirectory(
            Environment.DIRECTORY_DCIM), "Citius"), completed.parentFile)

        // Uri.fromFile yields "file://C%3A..." on Windows; Android devices emit
        // "file:///" so verify the stored link text rather than parsing it back.
        val stored = SessionStore.videoReferenceFile(session).readText()
        assertTrue(stored.contains("uri=${recording.uri}"))
        assertTrue(stored.contains("size_bytes=12"))

        // fromFile emits a host-shaped URI; the link parser needs a POSIX file:/// form.
        val linkUri = "file:///" + completed.absolutePath.replace('\\', '/')
        val reference = SessionStore.VideoReference("video.mp4", linkUri, 12)
        PhoneVideoGallery.openReference(context, reference).use {
            assertEquals(12L, it.statSize)
        }
    }

    @Test fun openReferenceRejectsLinksOutsideTheGallery() {
        val session = sessionFile()

        val foreign = SessionStore.VideoReference("x.mp4", "content://someone.else/video/1", 10)
        assertThrows(SecurityException::class.java) {
            PhoneVideoGallery.openReference(context, foreign)
        }

        val stray = File(temp.root, "stray.mp4").apply { writeText("x") }
        val outside = SessionStore.VideoReference("stray.mp4", Uri.fromFile(stray).toString(), 1)
        assertThrows(SecurityException::class.java) {
            PhoneVideoGallery.openReference(context, outside)
        }

        val missingMedia = SessionStore.VideoReference("gone.mp4",
            "content://${MediaStore.AUTHORITY}/external/video/media/99", 10)
        assertThrows(FileNotFoundException::class.java) {
            PhoneVideoGallery.openReference(context, missingMedia)
        }
    }
}
