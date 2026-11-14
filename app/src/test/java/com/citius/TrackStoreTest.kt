package com.citius

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class TrackStoreTest {
    @get:Rule val tmp = TemporaryFolder()

    private val course = Course(
        TimingLine(GeoPoint(42.0, -71.0), 90.0, 10.0),
        TimingLine(GeoPoint(42.0005, -71.0), 90.0, 8.0),
        3.048
    )

    @Test fun savesNamedTracksWithoutOverwritingAnExistingCourse() {
        val first = TrackStore.save(tmp.root, "  Devens Lot  ", course)
        val second = TrackStore.save(tmp.root, "Devens Lot", course.copy(lapping = true))

        assertEquals("Devens Lot", first.name)
        assertEquals("Devens Lot-2", second.name)
        assertEquals(listOf(first, second), TrackStore.list(tmp.root))
    }

    @Test fun renamePreservesAllFileContentsAndRecordedSessionMetadata() {
        val original = TrackStore.save(tmp.root, "Old name", course)
        original.file.appendText("custom_metadata=keep me\n")
        val contents = original.file.readText()
        val session = AutocrossSession.create(tmp.root, mapOf("track" to original.name), course,
            PhoneStamp(1_000_000L, 0L))
        val metadata = File(session.dir, AutocrossSession.COURSE_FILE).readText()

        val renamed = TrackStore.rename(original, "  New name  ")

        assertFalse(original.file.exists())
        assertEquals("New name", renamed.name)
        assertEquals(contents, renamed.file.readText())
        assertEquals(listOf(renamed), TrackStore.list(tmp.root))
        assertEquals(metadata, File(session.dir, AutocrossSession.COURSE_FILE).readText())
    }

    @Test fun renameToAnExistingNameKeepsBothTracks() {
        val existing = TrackStore.save(tmp.root, "Devens", course)
        val original = TrackStore.save(tmp.root, "Other", course.copy(lapping = true))
        val renamed = TrackStore.rename(original, "Devens")

        assertEquals("Devens-2", renamed.name)
        assertEquals(listOf(existing, renamed), TrackStore.list(tmp.root))
        assertFalse(original.file.exists())
    }

    @Test fun keepingTheSameNameDoesNotDuplicateTheTrack() {
        val original = TrackStore.save(tmp.root, "Devens", course)
        assertEquals(original, TrackStore.rename(original, "Devens"))
        assertEquals(listOf(original), TrackStore.list(tmp.root))
    }

    @Test fun renameKeepsUnsafeFilenameCharactersInsideTheTracksFolder() {
        val original = TrackStore.save(tmp.root, "Devens", course)
        val renamed = TrackStore.rename(original, "../Other/track")
        assertEquals(TrackStore.dir(tmp.root).canonicalFile, renamed.file.parentFile!!.canonicalFile)
        assertEquals(listOf(renamed), TrackStore.list(tmp.root))
    }

    @Test fun blankRenameIsRejectedWithoutChangingTheTrack() {
        val original = TrackStore.save(tmp.root, "Devens", course)
        val result = runCatching { TrackStore.rename(original, "  ") }
        assertTrue(result.exceptionOrNull() is IllegalArgumentException)
        assertEquals(listOf(original), TrackStore.list(tmp.root))
    }
}
