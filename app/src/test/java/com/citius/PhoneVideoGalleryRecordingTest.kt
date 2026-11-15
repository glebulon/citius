package com.citius

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.mockito.kotlin.any
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock

/** Plain-JVM tests for [PhoneVideoGallery.Recording]; create/openReference need real Uris
 *  and are covered separately under Robolectric. */
class PhoneVideoGalleryRecordingTest {
    @get:Rule val temp = TemporaryFolder()

    private val uri = mock<Uri> {
        on { toString() } doReturn "content://media/external/video/media/1"
    }

    private fun sessionFile(): File = File(temp.newFolder("session"), "video.mp4")

    private fun gallery(resolver: ContentResolver, session: File, size: Long = 128,
                        partial: File? = null, completed: File? = null) =
        mock<Context> {
            on { contentResolver } doReturn resolver
        }.let { context ->
            PhoneVideoGallery.Recording(context, session, uri,
                mock { on { statSize } doReturn size }, partial, completed)
        }

    @Test fun finishPublishesTheRecordingAndWritesTheSessionLink() {
        // SDK_INT is 0 on the JVM, so finish() takes the legacy rename path here;
        // the MediaStore IS_PENDING update is exercised by the Robolectric test.
        val partial = File(temp.root, ".video.mp4.part").apply { writeText("video") }
        val completed = File(temp.root, "video.mp4")
        val session = sessionFile()
        val recording = gallery(mock(), session, partial = partial, completed = completed)

        recording.remember()
        recording.finish()

        assertTrue(completed.isFile)
        val reference = SessionStore.videoReferenceFile(session)
        assertTrue(reference.isFile)
        assertEquals(uri.toString(),
            SessionStore.readVideoReference(reference)?.uri)
        assertThrows(IllegalStateException::class.java) { recording.finish() }
        recording.discard() // Finalized: a no-op.
    }

    @Test fun finishRejectsAnEmptyRecording() {
        val session = sessionFile()
        val recording = gallery(mock(), session, size = 0)
        assertThrows(IllegalStateException::class.java) { recording.finish() }
    }

    @Test fun discardDeletesThePendingMediaStoreEntry() {
        val resolver = mock<ContentResolver> {
            on { delete(any(), any(), any()) } doReturn 1
        }
        val session = sessionFile()
        val recording = gallery(resolver, session)
        recording.remember()
        val pending = File(SessionStore.videoReferenceFile(session).path + ".part")
        assertTrue(pending.isFile)

        recording.discard()
        assertFalse(pending.exists())
        recording.discard() // Idempotent.
    }

    @Test fun discardDeletesTheLegacyPartialFileInsteadOfCallingTheResolver() {
        val partial = File(temp.root, ".video.mp4.part").apply { writeText("x") }
        val session = sessionFile()
        val recording = gallery(mock(), session, partial = partial,
            completed = File(temp.root, "video.mp4"))

        recording.discard()
        assertFalse(partial.exists())
    }
}
