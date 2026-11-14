package com.citius

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SessionLogTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun timingBoundariesTravelWithTheUnifiedCsv() {
        val log = SessionLog.start(tmp.root, emptyMap(), PhoneStamp(1000, 1_000_000_000))
        log.lapTiming("start", 1, 77576.843505, 2_000_000_000)
        log.lapTiming("finish", 1, 77743.566440, 3_000_000_000, 166.722935)
        log.close()
        val rows = mutableListOf<List<String>>()
        Csv.forEachRecord(log.csvFile.reader()) { rows += it }
        val header = rows.first()
        assertEquals(3, rows.size)
        assertEquals("lap", rows[1][header.indexOf("source")])
        assertEquals("213256.843505", rows[1][header.indexOf("gps_utc")])
        assertEquals("1", rows[1][header.indexOf("lap")])
        assertTrue(rows[2][header.indexOf("detail")].contains("166.722935"))
        assertEquals(header.size, rows[2].size)
    }

    @Test fun cameraFailuresPreserveExceptionTypeCauseAndStack() {
        val log = SessionLog.start(tmp.root, emptyMap(), PhoneStamp(1000, 1000000000))
        val failure = IllegalStateException("stop failed", java.net.ProtocolException("Unexpected end group"))
        log.camera("stopCapture", PhoneStamp(1000, 1000000000), PhoneStamp(1010, 1010000000), failure)
        log.close()
        val rows = mutableListOf<List<String>>()
        Csv.forEachRecord(File(log.dir, "camera.csv").reader()) { rows += it }
        val detail = rows[1].last()
        assertTrue(detail.contains("java.lang.IllegalStateException: stop failed"))
        assertTrue(detail.contains("Caused by: java.net.ProtocolException: Unexpected end group"))
        assertTrue(detail.contains("SessionLogTest.cameraFailuresPreserveExceptionTypeCauseAndStack"))
    }

    @Test fun clockDiagnosticMetadataIsIncludedInTheSharedSessionCsv() {
        val first = CameraClockDiagnostic.measure(PhoneStamp(1000, 1000000000), PhoneStamp(1020, 1020000000), 1015, null)
        val value = CameraClockDiagnostic.measure(PhoneStamp(1200, 1200000000), PhoneStamp(1220, 1220000000), 1215, first)
        val log = SessionLog.start(tmp.root, emptyMap(), PhoneStamp(1000, 1000000000))
        log.cameraDiagnostic(value, "diagnostic")
        log.close()
        val rows = mutableListOf<List<String>>()
        Csv.forEachRecord(log.csvFile.reader()) { rows += it }
        assertEquals(rows.first().size, rows.last().size)
        val row = rows.first().zip(rows.last()).toMap()
        assertEquals("camera_sync", row["source"])
        assertEquals("1215", row["camera_media_time"])
        assertEquals("10.500", row["clock_uncertainty_ms"])
        assertTrue(row["detail"]!!.contains("camera_minus_phone_ms=5.000000"))
        assertTrue(row["detail"]!!.contains("sync_status=measured"))
    }

    @Test fun logsClockWritePayloadAndBothMonotonicBrackets() {
        val log = SessionLog.start(tmp.root, emptyMap(), PhoneStamp(1794000772000L, 1000000000L))
        val request = CameraClockRequest.fromPhone(1794000772089L, -18000000)
        log.camera("setLocalTime", PhoneStamp(request.phoneUtcMs, 1089000000L),
            PhoneStamp(1794000772200L, 1200000000L), null, request.logDetail("before_recording"))
        log.close()
        val text = log.csvFile.readText()
        assertTrue(text.contains("utc_seconds=1794000772"))
        assertTrue(text.contains("before_elapsed_ns=1089000000; after_elapsed_ns=1200000000"))
        assertTrue(text.contains("frame_sync_verified=false"))
        assertTrue(text.contains("time_zone_seconds=-18000"))
    }

    @Test
    fun csvQuotesOnlyWhenNeeded() {
        assertEquals("a,1,,\"b,c\",\"say \"\"hi\"\"\"", Csv.row(listOf("a", 1, null, "b,c", "say \"hi\"")))
    }

    @Test
    fun writesTablesOnSharedMonotonicClock() {
        val log = SessionLog.start(tmp.root, mapOf("app" to "test"), PhoneStamp(1_000_000L, 5_000_000_000L))
        log.nmea(5_250_000_000L, "\$GPRMC,1,A*00")
        log.lapIndex = 3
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
        assertEquals("6000000000,1001000,123519.10,42.5,-71.25,36.0,,,,,3", lines("gps.csv")[1])
        val field = rpm.fields.first()
        assertEquals(Csv.row(listOf(7_000_000_000L, 1_002_000L, "0C", field.label, 1726.0, field.unit, "42.0")),
            lines("obd.csv")[1])
        assertEquals("startCapture,8000000000,1003000,8002500000,1003002,2.500,ok,", lines("camera.csv")[1])
        val eventLines = lines("events.log")
        assertEquals("# elapsed_s iso_utc source message", eventLines[0])
        assertTrue(eventLines[1].endsWith(" gps: connected"))

        // Verify unified CSV and FIT files are also written for the session
        assertTrue(log.csvFile.isFile)
        val unified = log.csvFile.readLines()
        assertEquals(SessionLog.UNIFIED_CSV_HEADER, unified[0])
        assertEquals(4, unified.size) // header + gps + obd + camera; log lines stay out of the CSV
        assertTrue(unified[1].contains(",gps,123519.10,42.5,-71.25,,36.0,"))
        assertTrue(unified[1].endsWith(",3")) // trailing lap column
        assertTrue(unified[2].contains(",obd,,,,,,,,,0C,${field.label},1726.0,${field.unit},42.0,,,"))
        assertTrue(unified[3].contains(",camera,,,,,,,,,,,,,,startCapture,ok,"))

    }

    @Test
    fun clockRowsProduceExpectedColumns() {
        val log = SessionLog.start(tmp.root, mapOf("app" to "test"), PhoneStamp(1_000_000L, 5_000_000_000L))
        log.fix(GpsFix(42.5, -71.25, 36.0, "123519.10", 6_000_000_000L))
        log.camera("startCapture", PhoneStamp(1_003_000L, 8_000_000_000L), PhoneStamp(1_003_002L, 8_002_500_000L), null)
        log.cameraClock(PhoneStamp(1_004_000L, 9_000_000_000L), PhoneStamp(1_004_010L, 9_010_000_000L),
            42_000_000L, "start")
        log.gnssClock(9_500_000_000L, 1_793_000_000_000L, 25.5)
        log.close()

        val clockLines = File(log.dir, "clock.csv").readLines()
        assertEquals("kind,before_elapsed_ns,after_elapsed_ns,value,rtt_ms,uncertainty_ms,detail", clockLines[0])
        assertEquals("camera,9000000000,9010000000,42000000,10.000,,start", clockLines[1])
        assertEquals("gnss,9500000000,,1793000000000,,25.500,", clockLines[2])

        val unified = log.csvFile.readLines()
        val headerColumns = unified[0].split(",").size
        assertTrue(unified[0].endsWith(",camera_media_time,probe_rtt_ms,gnss_utc_ms,clock_uncertainty_ms,lap"))
        // Every row carries exactly as many fields as the header.
        for (line in unified.drop(1)) {
            assertEquals("row field count: $line", headerColumns,
                CsvForTest.fieldCount(line))
        }
        assertTrue(unified[1].contains(",gps,123519.10,42.5,-71.25,,36.0,"))
        assertTrue(unified[2].contains(",camera,,,,,,,,,,,,,,startCapture,ok,"))
        val clockRow = unified[3]
        assertTrue(clockRow.contains("9005000000"))
        assertTrue(clockRow.contains(",camera_clock,"))
        assertTrue(clockRow.endsWith(",,,,start,,,,,42000000,10.000,,,"))
        val gnssRow = unified[4]
        assertTrue(gnssRow.contains(",gnss_clock,"))
        assertTrue(gnssRow.endsWith(",,,,,,,,,,1793000000000,25.500,"))
    }

    private object CsvForTest {
        /** Counts fields of one RFC 4180 record on a single line. */
        fun fieldCount(line: String): Int {
            var count = 1
            var inQuotes = false
            var i = 0
            while (i < line.length) {
                val ch = line[i]
                if (inQuotes) {
                    if (ch == '"') {
                        if (i + 1 < line.length && line[i + 1] == '"') i++ else inQuotes = false
                    }
                } else if (ch == '"') inQuotes = true
                else if (ch == ',') count++
                i++
            }
            return count
        }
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

        assertEquals("run-001.csv", log.csvFile.name)
        assertTrue(log.csvFile.isFile)
        assertTrue(File(sessionDir, "run-001.txt").readText().contains("run=run-001"))
        assertEquals(
            listOf("elapsed_ns,phone_utc_ms,sentence", "5250000000,1000250,\"\$GPRMC,1,A*00\""),
            File(sessionDir, "run-001-nmea.csv").readLines())
        assertEquals("6000000000,1001000,123519.10,42.5,-71.25,36.0,,,,,",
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
