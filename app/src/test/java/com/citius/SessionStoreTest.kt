package com.citius

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SessionStoreTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun unfinishedPhoneVideoIsExcludedFromSharing() {
        val dir = session("20261114-010000", mapOf(
            "20261114-010000.csv" to "telemetry",
            "run-001.mp4.part" to "still writing",
            "run-002.mp4" to "finalized"))
        val info = SessionStore.info(dir)
        assertEquals(listOf("run-002.mp4"), info.videos.map { it.name })
        assertEquals(setOf("20261114-010000.csv", "run-002.mp4"), info.shareable.map { it.name }.toSet())
    }

    @Test fun dcimReferencesAreCountedWithoutTreatingPendingOrBrokenLinksAsVideos() {
        val dir = session("20261114-010000", mapOf(
            "20261114-010000.csv" to "telemetry",
            "run-001.mp4.uri" to "uri=content://media/external_primary/video/media/123\nsize_bytes=9000\n",
            "run-002.mp4.uri.part" to "uri=content://media/external_primary/video/media/124\nsize_bytes=0\n",
            "run-003.mp4.uri" to "broken metadata",
            "run-004.mp4" to "legacy"
        ))
        val info = SessionStore.info(dir)
        assertEquals(2, info.videoCount)
        assertEquals(9006L, info.videoBytes)
        assertEquals("run-001.mp4", info.galleryVideos.single().name)
        assertEquals("content://media/external_primary/video/media/123", info.galleryVideos.single().uri)
        assertEquals(listOf("run-004.mp4"), info.videos.map { it.name })
    }

    private fun session(name: String, files: Map<String, String>): File {
        val dir = File(tmp.root, name)
        dir.mkdirs()
        files.forEach { (fileName, content) -> File(dir, fileName).writeText(content) }
        return dir
    }

    @Test
    fun listsSessionsNewestFirstWithSizes() {
        session("20261020-090000", mapOf("20261020-090000.fit" to "aa", "20261020-090000.csv" to "bbb"))
        session("20261028-143052", mapOf("20261028-143052.fit" to "cccc"))
        File(tmp.root, "stray-file.csv").writeText("not a session")

        val sessions = SessionStore.list(tmp.root)
        assertEquals(listOf("20261028-143052", "20261020-090000"), sessions.map { it.name })
        assertEquals(4L, sessions[0].sizeBytes)
        assertEquals(5L, sessions[1].sizeBytes)
        assertEquals(1, sessions[0].fileCount)
        assertTrue(sessions.all { it.hasData })
    }

    @Test
    fun sizeExcludesPhoneVideos() {
        session("20261028-143052", mapOf("20261028-143052.csv" to "aa", "run-001.mp4" to "vvvvvv"))
        val info = SessionStore.list(tmp.root).single()
        assertEquals(2L, info.sizeBytes)
        assertEquals(6L, info.videoBytes)
    }

    @Test
    fun incompleteSessionsHaveNoShareableFiles() {
        session("20261028-143052", mapOf("session.txt" to "start_utc=…"))
        val info = SessionStore.list(tmp.root).single()
        assertFalse(info.hasData)
        assertTrue(info.shareable.isEmpty())
        assertNull(info.fit)
        assertNull(info.csv)
    }

    @Test
    fun shareableContainsFitAndCsv() {
        val dir = session(
            "20261028-143052",
            mapOf(
                "20261028-143052.fit" to "f",
                "20261028-143052.csv" to "c",
                "gps.csv" to "internal table, not shared"
            )
        )
        val info = SessionStore.list(tmp.root).single()
        assertEquals(listOf("${dir.name}.fit", "${dir.name}.csv"), info.shareable.map { it.name })
    }

    @Test
    fun deletesSessionInsideRoot() {
        val dir = session("20261028-143052", mapOf("20261028-143052.fit" to "f", "session.txt" to "s"))
        assertTrue(SessionStore.delete(tmp.root, dir))
        assertFalse(dir.exists())
        assertTrue(SessionStore.list(tmp.root).isEmpty())
    }

    @Test
    fun refusesToDeleteOutsideRoot() {
        val dir = session("20261028-143052", mapOf("session.txt" to "s"))
        val nested = File(dir, "nested")
        nested.mkdirs()
        File(nested, "keep.txt").writeText("keep")
        assertFalse(SessionStore.delete(tmp.root, nested))
        assertTrue(nested.exists())
        assertFalse(SessionStore.delete(tmp.root, tmp.root))
        assertTrue(tmp.root.exists())
        assertTrue(dir.exists())
    }

    @Test
    fun formatsSizes() {
        assertEquals("512 B", SessionStore.formatSize(512))
        assertEquals("42 KB", SessionStore.formatSize(42_400))
        assertEquals("3.5 MB", SessionStore.formatSize(3_500_000))
    }

    @Test
    fun trackKeySuppliesTitleWhenNoRenameExists() {
        val dir = session("autox-20261108-163350", mapOf(
            "course.txt" to "format=autocross-session\ntrack=test\n",
            "runs.csv" to RunRecord.HEADER + "\n"
        ))
        val info = SessionStore.info(dir)
        assertEquals("test", info.title)
        assertEquals("test (autox-20261108-163350)", info.displayName)
    }

    @Test
    fun renameStillWinsOverTrackKey() {
        val dir = session("autox-20261108-163350", mapOf(
            "course.txt" to "format=autocross-session\ntrack=test\nname=Morning runs\n",
            "runs.csv" to RunRecord.HEADER + "\n"
        ))
        assertEquals("Morning runs", SessionStore.info(dir).title)
    }
}
