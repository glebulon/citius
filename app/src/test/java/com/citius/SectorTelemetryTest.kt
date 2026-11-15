package com.citius

import java.io.File
import java.io.StringReader
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SectorTelemetryTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun recordedSessionReadsItsOwnUnifiedCsvWithoutImportOrAutocrossMetadata() {
        val dir = temp.newFolder("20261106-163245")
        val header = SessionLog.UNIFIED_CSV_HEADER
        val rows = (0..8).map { i ->
            val values = mapOf<String, Any?>(
                "elapsed_ns" to (1_000_000_000L + i * 500_000_000L),
                "source" to "gps", "gps_utc" to String.format(java.util.Locale.US, "1200%06.3f", i * 0.5),
                "latitude" to (42 + Math.toDegrees(i * 5 / 6371008.8)), "longitude" to -71,
                "speed_kmh" to 36
            )
            Csv.row(header.split(",").map { values[it] })
        }
        File(dir, "${dir.name}.csv").writeText(header + "\n" + rows.joinToString("\n"))
        // Internal table files must not be mistaken for the unified session CSV.
        File(dir, "gps.csv").writeText("internal table")
        val lap = SectorTelemetry.readSession(dir).single()
        assertEquals(9, lap.samples.size)
        assertEquals(0.0, lap.samples.first().timeSeconds, 1e-8)
        assertEquals(4.0, lap.samples.last().timeSeconds, 1e-8)
        assertEquals(40.0, lap.samples.last().distanceMeters, 0.001)
        assertTrue(lap.label.contains("recorded segment"))
        assertTrue(lap.warnings.any { it.contains("no timed lap boundaries") })
        assertTrue(lap.samples.all { it.pedalPercent == null && it.lateralG == null })
        assertEquals(4.0, SectorAnalysis.analyze(listOf(lap)).bestLapSeconds!!, 1e-8)
    }

    @Test fun recordedSessionWithNoGpsDoesNotInventTelemetry() {
        val dir = temp.newFolder("empty-gps")
        File(dir, "${dir.name}.csv").writeText(SessionLog.UNIFIED_CSV_HEADER + "\n")
        val lap = SectorTelemetry.readSession(dir).single()
        assertFalse(lap.complete)
        assertTrue(lap.samples.isEmpty())
    }

    private fun raceChrono(rows: List<List<Any?>>, speedUnit: String = "m/s") = listOf(
        "RaceChrono test export",
        "Session title,SYNTHETIC TEST",
        "timestamp,fragment_id,lap_number,elapsed_time,distance_traveled,latitude,longitude,speed,lateral_acc,longitudinal_acc,accelerator_pos,speed",
        "unix time,,,s,m,deg,deg,$speedUnit,G,G,%,m/s",
        ",,,,,,,200: gps,calc,calc,100: obd,100: obd"
    ).joinToString("\n") + "\n" + rows.joinToString("\n") { Csv.row(it) }

    @Test fun metadataDuplicateColumnsDuplicateTimesAndUntimedRowsAreHandled() {
        val rows = listOf(
            listOf(100, 0, null, 9, 90, 42, -71, 0, 0, 0, 0, 99),
            listOf(101, 0, 3, 10, 100, 42, -71, 10, 0.5, -0.2, 0, 99),
            listOf(101, 0, 3, 10, 100, 42, -71, 11, null, null, 20, 99),
            listOf(102, 0, 3, 10.5, 105, 42.00005, -71, 12, 0.6, 0, 30, 99),
            listOf(103, 0, 3, 11, 110, 42.0001, -71, 13, 0.7, 0.1, 40, 99),
            listOf(104, 0, null, 11.5, 115, 42.00015, -71, 0, 0, 0, 0, 99)
        )
        val lap = SectorTelemetry.readRaceChrono(StringReader(raceChrono(rows)), "file", "file.csv").single()
        assertEquals(3, lap.samples.size)
        assertEquals(0.0, lap.samples.first().timeSeconds, 1e-9)
        assertEquals(0.0, lap.samples.first().distanceMeters, 1e-9)
        assertEquals(1.0, lap.samples.last().timeSeconds, 1e-9)
        assertEquals(11.0, lap.samples.first().speedMps!!, 1e-9)
        assertEquals(0.5, lap.samples.first().lateralG!!, 1e-9)
        assertEquals(20.0, lap.samples.first().pedalPercent!!, 1e-9)
        assertTrue(lap.warnings.any { it.contains("duplicate") })
        assertTrue(lap.warnings.any { it.contains("SYNTHETIC") })
    }

    @Test fun unitsAreValidatedInsteadOfAssumed() {
        val rows = listOf(listOf(100, 0, 1, 0, 0, 42, -71, 30, 0, 0, 0, 99))
        try {
            SectorTelemetry.readRaceChrono(StringReader(raceChrono(rows, "km/h")), "x", "x")
            fail("Unsupported unit must not be silently treated as m/s")
        } catch (expected: IllegalArgumentException) {
            assertTrue(expected.message!!.contains("unit"))
        }
    }

    @Test fun separateNumberedLapsAndFragmentsStaySeparate() {
        val rows = (1..2).flatMap { lap -> (0..3).map { i ->
            listOf(100 + lap * 10 + i, 0, lap, lap * 10 + i, lap * 100 + i * 10,
                42 + i * 0.0001, -71, 10, 0, 0, null, 99)
        } }
        val laps = SectorTelemetry.readRaceChrono(StringReader(raceChrono(rows)), "x", "x")
        assertEquals(2, laps.size)
        assertNotEquals(laps[0].id, laps[1].id)
        assertTrue(laps.all { it.samples.first().distanceMeters == 0.0 && it.samples.first().timeSeconds == 0.0 })
    }

    @Test fun nativeRunUsesGpsClockAndInterpolatedCrossingsNotPrePostRollOrArrivalBursts() {
        val dir = temp.newFolder("autox")
        val record = RunRecord(1, "run-001", 0, 43200.25, 43203.75, 3.5, "completed")
        File(dir, "runs.csv").writeText(RunRecord.HEADER + "\n" + record.csvRow() + "\n" +
            RunRecord(2, "run-002", 0, null, null, null, "aborted").csvRow() + "\n")
        val header = SessionLog.UNIFIED_CSV_HEADER
        val rows = (0..8).map { i ->
            val values = mapOf<String, Any?>(
                "elapsed_ns" to (1_000_000_000L + i * 10_000_000L),
                "source" to "gps", "gps_utc" to String.format(java.util.Locale.US, "1200%06.3f", i * 0.5),
                "latitude" to (42 + Math.toDegrees(i * 5 / 6371008.8)), "longitude" to -71,
                "speed_kmh" to 36, "accel_lateral_g" to 0, "accel_longitudinal_g" to 0
            )
            Csv.row(header.split(",").map { values[it] })
        }
        File(dir, "run-001.csv").writeText(header + "\n" + rows.joinToString("\n"))
        val lap = SectorTelemetry.readSession(dir).single()
        assertTrue(lap.complete)
        assertEquals(0.0, lap.samples.first().timeSeconds, 1e-8)
        assertEquals(3.5, lap.samples.last().timeSeconds, 1e-8)
        assertEquals(35.0, lap.samples.last().distanceMeters, 0.001)
        assertTrue(lap.samples.all { it.pedalPercent == null })
        assertEquals(3.5, SectorAnalysis.analyze(listOf(lap)).bestLapSeconds!!, 1e-8)
    }

    @Test fun nativeRunWithoutBoundaryCoverageIsExcluded() {
        val dir = temp.newFolder("partial")
        File(dir, "runs.csv").writeText(RunRecord.HEADER + "\n" +
            RunRecord(1, "run-001", 0, 43200.0, 43210.0, 10.0, "completed").csvRow())
        File(dir, "run-001.csv").writeText(SessionLog.UNIFIED_CSV_HEADER + "\n")
        val lap = SectorTelemetry.readAutocross(dir).single()
        assertFalse(lap.complete)
        assertTrue(lap.samples.isEmpty())
    }

    @Test fun nativeCsvPairsTheHighestPriorityPedalChannelWithGpsFixes() {
        val dir = temp.newFolder("pedals")
        val header = SessionLog.UNIFIED_CSV_HEADER
        fun row(values: Map<String, Any?>) = Csv.row(header.split(",").map { values[it] })
        fun gps(ns: Long, utc: String, lat: Double) = row(mapOf(
            "elapsed_ns" to ns, "source" to "gps", "gps_utc" to utc,
            "latitude" to lat, "longitude" to -71, "speed_kmh" to 36))
        fun pedal(ns: Long, channel: String, value: Any?, unit: String = "%") = row(mapOf(
            "elapsed_ns" to ns, "source" to "obd", "obd_channel" to channel,
            "obd_value" to value, "obd_unit" to unit))
        val rows = listOf(
            // A lower-priority channel is dropped once a better one appears.
            pedal(900_000_000L, "Accel pedal D", 30),
            pedal(920_000_000L, "Throttle position", 55), // Not a pedal channel.
            pedal(930_000_000L, "Relative accel pedal", 66, "rpm"), // Wrong unit.
            pedal(940_000_000L, "Relative accel pedal", 140), // Out of range.
            pedal(950_000_000L, "Relative accel pedal", 40),
            pedal(1_000_000_000L, "Relative accel pedal", 60),
            gps(1_000_000_000L, "120000.000", 42.0),
            gps(1_050_000_000L, "120000.250", 42.00003),
            pedal(1_100_000_000L, "Relative accel pedal", 80),
            gps(1_500_000_000L, "120000.500", 42.00006)
        )
        File(dir, "${dir.name}.csv").writeText(header + "\n" + rows.joinToString("\n"))

        val lap = SectorTelemetry.readSession(dir).single()
        assertEquals(3, lap.samples.size)
        assertEquals(60.0, lap.samples[0].pedalPercent!!, 1e-9) // Exact timestamp match.
        assertEquals(70.0, lap.samples[1].pedalPercent!!, 1e-9) // Interpolated inside 500 ms.
        assertNull(lap.samples[2].pedalPercent) // No following sample: not extrapolated.
    }
}
