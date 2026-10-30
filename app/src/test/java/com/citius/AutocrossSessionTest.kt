package com.citius

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AutocrossSessionTest {
    @get:Rule val tmp = TemporaryFolder()

    private val course = Course(
        TimingLine(GeoPoint(42.0, -71.0), 90.0, 10.0),
        TimingLine(GeoPoint(42.0005, -71.0), 90.0, 8.0),
        3.048
    )

    private fun create() = AutocrossSession.create(
        tmp.root, mapOf("app" to "test"), course, PhoneStamp(1_000_000L, 5_000_000_000L))

    @Test
    fun createsFlatFolderBeforeAnyRun() {
        val session = create()
        assertTrue(session.dir.isDirectory)
        assertTrue(session.dir.parentFile == tmp.root)
        assertTrue(session.dir.name.startsWith("autox-"))
        assertTrue(File(session.dir, "course.txt").isFile)
        // No run files yet, but the session exists on disk.
        assertTrue(AutocrossSession.load(session.dir).runRecords().isEmpty())
    }

    @Test
    fun sessionFoldersDoNotCollide() {
        val stamp = PhoneStamp(1_000_000L, 0L)
        val first = AutocrossSession.create(tmp.root, emptyMap(), course, stamp)
        val second = AutocrossSession.create(tmp.root, emptyMap(), course, stamp)
        assertEquals(first.dir.name + "-2", second.dir.name)
    }

    @Test
    fun courseMetadataRoundTrips() {
        val session = create()
        val loaded = AutocrossSession.loadCourse(session.dir)!!
        assertEquals(course, loaded)
    }

    @Test
    fun runStemsAreUniqueAndSequential() {
        val session = create()
        assertEquals("run-001", session.nextRunStem())
        session.commitRun("run-001", RunRecord(1, "run-001", 1L, 10.0, 55.5, 45.5, "completed"))
        assertEquals("run-002", session.nextRunStem())
        // A reloaded session continues the numbering.
        assertEquals("run-002", AutocrossSession.load(session.dir).nextRunStem())
    }

    @Test
    fun runsCsvRoundTripsCompletedAndAborted() {
        val session = create()
        session.commitRun("run-001", RunRecord(1, "run-001", 100L, 43010.5, 43055.75, 45.25, "completed"))
        session.commitRun("run-002", RunRecord(2, "run-002", 200L, 43100.25, null, null, "aborted"))
        val lines = File(session.dir, "runs.csv").readLines()
        assertEquals(RunRecord.HEADER, lines[0])
        assertEquals("1,run-001,100,43010.500,43055.750,45.250,completed", lines[1])
        assertEquals("2,run-002,200,43100.250,,,aborted", lines[2])

        val records = AutocrossSession.load(session.dir).runRecords()
        assertEquals(2, records.size)
        assertEquals(45.25, records[0].durationSeconds!!, 1e-9)
        assertEquals("completed", records[0].status)
        assertNull(records[1].durationSeconds)
        assertNull(records[1].timingFinishUtcSec)
        assertEquals("aborted", records[1].status)
    }

    @Test
    fun zeroRunSessionRecognizedAndSortedByTimestamp() {
        val session = create() // epoch 1_000_000 ms -> autox-19700101-...
        val manual = File(tmp.root, "20990101-000000").apply { mkdirs() }
        File(manual, "session.txt").writeText("start_elapsed_ns=0")

        val info = SessionStore.info(session.dir)
        assertTrue(info.isAutocross)
        assertTrue(info.runs != null) // header created at session create
        // Sorting strips the autox- prefix: the newer manual session ranks first.
        assertEquals("20990101-000000", SessionStore.list(tmp.root).first().name)
    }

    @Test
    fun nextRunStemSkipsOrphanedRunFiles() {
        val session = create()
        File(session.dir, "run-001.fit").writeText("orphan, never committed")
        assertEquals("run-002", session.nextRunStem())
    }

    @Test
    fun startRunRefusesExistingStem() {
        val session = create()
        File(session.dir, "run-001.fit").writeText("existing")
        try {
            SessionLog.startRun(session.dir, "run-001", emptyMap(), PhoneStamp(1_000_000L, 0L))
            org.junit.Assert.fail("Expected no-overwrite check")
        } catch (expected: IllegalStateException) {
        }
        // The orphan's bytes survive: no truncated or clobbered log.
        assertEquals("existing", File(session.dir, "run-001.fit").readText())
    }

    @Test
    fun raceRenderExportUsesRunStemAnchor() {
        val session = create()
        val log = SessionLog.startRun(session.dir, session.nextRunStem(), emptyMap(),
            PhoneStamp(1_000_000L, 5_000_000_000L))
        log.fix(GpsFix(42.0, -71.0, 36.0, "123519.10", 5_100_000_000L))
        log.close()

        val out = RaceRenderCsv.export(session.dir, "run-001")
        val text = out.readText()
        assertTrue(text.contains("# RaceRender Data"))
        // Time is anchored to run-001.txt's start_elapsed_ns: fix at +0.1 s.
        assertTrue(text.lines().any { it.startsWith("0.100,1,42.0,-71.0,") })
    }

    @Test
    fun shareableIncludesRunFilesAndRunsCsv() {
        val session = create()
        val log = SessionLog.startRun(session.dir, session.nextRunStem(), mapOf("run" to "run-001"),
            PhoneStamp(1_000_000L, 0L))
        log.fix(GpsFix(42.0, -71.0, 36.0, "123519.10", 1_000_000_000L))
        log.close()
        session.commitRun("run-001", RunRecord(1, "run-001", 0L, 10.0, 50.0, 40.0, "completed"))

        val info = SessionStore.info(session.dir)
        assertTrue(info.isAutocross)
        assertNull(info.fit)
        assertNull(info.csv)
        assertTrue(info.hasData)
        val names = info.shareable.map { it.name }
        assertTrue("run-001.fit" in names)
        assertTrue("run-001.csv" in names)
        assertTrue("runs.csv" in names)
        // Internal per-run tables are not shared.
        assertTrue(names.none { it == "run-001-gps.csv" })
    }
}
