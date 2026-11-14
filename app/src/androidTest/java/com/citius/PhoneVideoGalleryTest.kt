package com.citius

import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.provider.OpenableColumns
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.UUID
import org.junit.Assert.*
import org.junit.Test

@SdkSuppress(minSdkVersion = 29)
class PhoneVideoGalleryTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext

    private fun pending(uri: Uri): Int = context.contentResolver.query(uri,
        arrayOf(MediaStore.Video.Media.IS_PENDING), null, null, null)!!.use {
        assertTrue(it.moveToFirst())
        it.getInt(0)
    }

    @Test fun videoWritesDirectlyToDcimAndSharesThroughItsSessionLink() {
        val root = LogFileProvider.sessionsRoot(context).apply { mkdirs() }
        val folder = File(root, "gallery-test-${UUID.randomUUID()}").apply { mkdirs() }
        val logical = File(folder, "run-001.mp4")
        val output = PhoneVideoGallery.create(context, logical)
        val payload = instrumentation.context.assets.open("phone-video.mp4").use { it.readBytes() }
        try {
            assertEquals(1, pending(output.uri))
            assertEquals(0, SessionStore.info(folder).videoCount)
            // Stand in for MediaRecorder: write to its DCIM descriptor, never a session MP4.
            ParcelFileDescriptor.AutoCloseOutputStream(ParcelFileDescriptor.dup(output.descriptor.fileDescriptor))
                .use { it.write(payload) }
            assertFalse(logical.exists())
            assertFalse(File(logical.path + ".part").exists())
            output.finish()

            assertEquals(0, pending(output.uri))
            context.contentResolver.query(output.uri, arrayOf(MediaStore.Video.Media.RELATIVE_PATH),
                null, null, null)!!.use {
                assertTrue(it.moveToFirst())
                assertEquals("DCIM/Citius/", it.getString(0))
            }
            val info = SessionStore.info(folder)
            assertEquals(1, info.videoCount)
            assertEquals(payload.size.toLong(), info.videoBytes)
            assertTrue(info.videos.isEmpty())
            assertEquals(output.uri.toString(), info.galleryVideos.single().uri)
            assertFalse(logical.exists())
            assertTrue(SessionStore.videoReferenceFile(logical).length() < 1024)

            val shared = LogFileProvider.uriForFile(context, folder.name, logical.name)
            assertArrayEquals(payload, context.contentResolver.openInputStream(shared)!!.use { it.readBytes() })
            context.contentResolver.query(shared, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
                null, null, null)!!.use {
                assertTrue(it.moveToFirst())
                assertEquals(logical.name, it.getString(0))
                assertEquals(payload.size.toLong(), it.getLong(1))
            }
            val media = MediaMetadataRetriever()
            try {
                media.setDataSource(context, shared)
                assertTrue(media.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)!!.toLong() > 0)
            } finally {
                media.release()
            }
            assertThrows(IllegalStateException::class.java) { PhoneVideoGallery.create(context, logical) }
            assertTrue(SessionStore.delete(root, folder))
            assertArrayEquals(payload, context.contentResolver.openInputStream(output.uri)!!.use { it.readBytes() })
        } finally {
            output.descriptor.close()
            context.contentResolver.delete(output.uri, null, null)
            folder.deleteRecursively()
        }
    }

    @Test fun cancelledOrFailedRecordingRemovesPendingMediaAndSessionLink() {
        val folder = File(context.cacheDir, "gallery-test-${UUID.randomUUID()}").apply { mkdirs() }
        val logical = File(folder, "run-001.mp4")
        val output = PhoneVideoGallery.create(context, logical)
        try {
            assertEquals(1, pending(output.uri))
            assertEquals(0, SessionStore.info(folder).videoCount)
            output.discard()
            assertFalse(logical.exists())
            assertFalse(SessionStore.videoReferenceFile(logical).exists())
            assertFalse(File(SessionStore.videoReferenceFile(logical).path + ".part").exists())
            context.contentResolver.query(output.uri, arrayOf(MediaStore.Video.Media._ID), null, null, null)!!.use {
                assertEquals(0, it.count)
            }
        } finally {
            output.discard()
            folder.deleteRecursively()
        }
    }

    @Test fun videoLinksCannotExposePrivateAppFiles() {
        val privateFile = File(context.filesDir, "gallery-test-${UUID.randomUUID()}.mp4")
        try {
            privateFile.writeText("private data")
            val reference = SessionStore.VideoReference("run-001.mp4", Uri.fromFile(privateFile).toString(), privateFile.length())
            assertThrows(SecurityException::class.java) { PhoneVideoGallery.openReference(context, reference) }
        } finally {
            privateFile.delete()
        }
    }
}
