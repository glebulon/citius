package com.citius

import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SessionExportTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test
    fun zipNameCarriesSessionAndOptionalSuffix() {
        assertEquals("autox-20261108-163350.zip", SessionExport.zipName("autox-20261108-163350"))
        assertEquals(
            "autox-20261108-163350-run-001.zip",
            SessionExport.zipName("autox-20261108-163350", "run-001")
        )
        assertEquals("session-1.zip", SessionExport.zipName("session-1", ""))
    }

    @Test(expected = IllegalArgumentException::class)
    fun zipNameRejectsPathSeparators() {
        SessionExport.zipName("a/b")
    }

    @Test
    fun zipWritesEveryFileUnderTheSessionFolder() {
        val dir = tmp.newFolder("autox-20261108-163350")
        val csv = File(dir, "run-001.csv").apply { writeText("a,b\n1,2\n") }
        val runs = File(dir, "runs.csv").apply { writeText("run,stem\n1,run-001\n") }
        val out = File(tmp.root, "out.zip")

        SessionExport.zip(dir.name, listOf(csv, runs), out)

        ZipFile(out).use { zip ->
            assertEquals(
                setOf("autox-20261108-163350/run-001.csv", "autox-20261108-163350/runs.csv"),
                zip.entries().toList().map { it.name }.toSet()
            )
            assertEquals("a,b\n1,2\n", zip.getInputStream(
                zip.getEntry("autox-20261108-163350/run-001.csv")).bufferedReader().readText())
        }
    }

    @Test
    fun zipSkipsMissingFilesAndKeepsFirstOfDuplicateNames() {
        val dir = tmp.newFolder("session-1")
        val real = File(dir, "clock.csv").apply { writeText("kind\n") }
        val ghost = File(dir, "gone.csv")
        val out = File(tmp.root, "out.zip")

        SessionExport.zip(dir.name, listOf(real, ghost, real), out)

        ZipFile(out).use { zip ->
            assertEquals(listOf("session-1/clock.csv"), zip.entries().toList().map { it.name })
        }
    }

    @Test
    fun packedFormatsAreStoredNotDeflated() {
        val dir = tmp.newFolder("session-2")
        val payload = ByteArray(4096) { it.toByte() }
        val video = File(dir, "clip.mp4").apply { writeBytes(payload) }
        val csv = File(dir, "data.csv").apply { writeText("x".repeat(4096)) }
        val out = File(tmp.root, "out.zip")

        SessionExport.zip(dir.name, listOf(video, csv), out)

        ZipFile(out).use { zip ->
            assertEquals(ZipEntry.STORED, zip.getEntry("session-2/clip.mp4").method)
            assertEquals(payload.size.toLong(), zip.getEntry("session-2/clip.mp4").compressedSize)
            assertTrue(zip.getInputStream(zip.getEntry("session-2/clip.mp4"))
                .readBytes().contentEquals(payload))
            assertEquals(ZipEntry.DEFLATED, zip.getEntry("session-2/data.csv").method)
        }
    }

    @Test
    fun excludedFromZipCoversVideosAndArchives() {
        assertTrue(SessionExport.excludedFromZip("run-001.mp4"))
        assertTrue(SessionExport.excludedFromZip("run-001.mp4.uri"))
        assertTrue(SessionExport.excludedFromZip("run-001.mp4.uri.part"))
        assertTrue(SessionExport.excludedFromZip("session-1.zip"))
        assertFalse(SessionExport.excludedFromZip("run-001.csv"))
        assertFalse(SessionExport.excludedFromZip("session.txt"))
    }

    @Test
    fun sessionLabelSlugsTitleOntoTimestamp() {
        assertEquals(
            "test-20261108-163350",
            SessionExport.sessionLabel("autox-20261108-163350", "Test")
        )
        assertEquals(
            "devens-lot-20261108-163350",
            SessionExport.sessionLabel("autox-20261108-163350", "Devens Lot!")
        )
        // Collision suffixes on the folder name survive into the label.
        assertEquals(
            "test-20261108-163350-2",
            SessionExport.sessionLabel("autox-20261108-163350-2", "test")
        )
    }

    @Test
    fun sessionLabelFallsBackToFolderName() {
        assertEquals("autox-20261108-163350", SessionExport.sessionLabel("autox-20261108-163350", null))
        assertEquals("session-20261108-140306", SessionExport.sessionLabel("session-20261108-140306", ""))
        assertEquals("session-20261108-140306", SessionExport.sessionLabel("session-20261108-140306", "!!!"))
    }
}

