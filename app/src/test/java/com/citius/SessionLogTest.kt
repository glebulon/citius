package com.citius

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SessionLogTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test
    fun csvQuotesOnlyWhenNeeded() {
        assertEquals("a,1,,\"b,c\",\"say \"\"hi\"\"\"", Csv.row(listOf("a", 1, null, "b,c", "say \"hi\"")))
    }

    @Test
    fun writesTablesOnSharedMonotonicClock() {
        val log = SessionLog.start(tmp.root, mapOf("app" to "test"), PhoneStamp(1_000_000L, 5_000_000_000L))
        log.nmea(5_250_000_000L, "\$GPRMC,1,A*00")
        log.fix(GpsFix(42.5, -71.25, 36.0, "123519.10", 6_000_000_000L))
        val rpm = ObdPids.all.first { it.pid == 0x0C }
        log.obd(ObdSample(rpm, ObdPids.decode(rpm, "41 0C 1A F8")!!, 7_000_000_000L, 42.0, null))
        log.camera("startCapture", PhoneStamp(1_003_000L, 8_000_000_000L), PhoneStamp(1_003_002L, 8_002_500_000L), null)
        log.event("gps", "connected", 7_500_000_000L)
        log.close()
        log.nmea(9_000_000_000L, "ignored after close")

        fun lines(name: String) = File(log.dir, name).readLines()
        assertTrue(File(log.dir, "session.txt").readText().contains("start_elapsed_ns=5000000000\napp=test"))
        assertEquals(listOf("elapsed_ns,phone_utc_ms,sentence", "5250000000,1000250,\"\$GPRMC,1,A*00\""),
            lines("nmea.csv"))
        assertEquals("6000000000,1001000,123519.10,42.5,-71.25,36.0,,,,", lines("gps.csv")[1])
        val field = rpm.fields.first()
        assertEquals(Csv.row(listOf(7_000_000_000L, 1_002_000L, "0C", field.label, 1726.0, field.unit, "42.0")),
            lines("obd.csv")[1])
        assertEquals("startCapture,8000000000,1003000,8002500000,1003002,2.500,ok,", lines("camera.csv")[1])
        assertEquals(listOf("elapsed_ns,phone_utc_ms,source,message", "7500000000,1002500,gps,connected"),
            lines("events.csv"))

        // Verify unified CSV and FIT files are also written for the session
        assertTrue(log.csvFile.isFile)
        val unified = log.csvFile.readLines()
        assertEquals(SessionLog.UNIFIED_CSV_HEADER, unified[0])
        assertEquals(4, unified.size) // header + gps + obd + camera
        assertTrue(unified[1].contains(",gps,123519.10,42.5,-71.25,,36.0,"))
        assertTrue(unified[2].contains(",obd,,,,,,,,,0C,${field.label},1726.0,${field.unit},42.0,,,"))
        assertTrue(unified[3].contains(",camera,,,,,,,,,,,,,,startCapture,ok,"))

        assertTrue(log.fitFile.isFile)
        assertTrue(log.fitFile.length() > 16)
    }

    @Test
    fun namedRunUsesPrefixedTablesInsideExistingDir() {
        val sessionDir = File(tmp.root, "autox-20260101-120000").apply { mkdirs() }
        val log = SessionLog.startRun(sessionDir, "run-001",
            mapOf("run" to "run-001"), PhoneStamp(1_000_000L, 5_000_000_000L))
        log.nmea(5_250_000_000L, "\$GPRMC,1,A*00")
        log.fix(GpsFix(42.5, -71.25, 36.0, "123519.10", 6_000_000_000L))
        log.event("autocross", "timing start (GPS)", 6_100_000_000L)
        log.close()

        assertEquals("run-001.fit", log.fitFile.name)
        assertEquals("run-001.csv", log.csvFile.name)
        assertTrue(log.fitFile.isFile)
        assertTrue(log.csvFile.isFile)
        assertTrue(File(sessionDir, "run-001.txt").readText().contains("run=run-001"))
        assertEquals(
            listOf("elapsed_ns,phone_utc_ms,sentence", "5250000000,1000250,\"\$GPRMC,1,A*00\""),
            File(sessionDir, "run-001-nmea.csv").readLines())
        assertEquals("6000000000,1001000,123519.10,42.5,-71.25,36.0,,,,",
            File(sessionDir, "run-001-gps.csv").readLines()[1])
        // Legacy unprefixed names stay untouched inside the shared folder.
        assertTrue(!File(sessionDir, "nmea.csv").exists())
        assertTrue(!File(sessionDir, "session.txt").exists())
    }

    @Test
    fun sessionFoldersDoNotCollide() {
        val stamp = PhoneStamp(1_000_000L, 0L)
        val first = SessionLog.start(tmp.root, emptyMap(), stamp)
        val second = SessionLog.start(tmp.root, emptyMap(), stamp)
        first.close()
        second.close()
        assertEquals(first.dir.name + "-2", second.dir.name)
    }
}
