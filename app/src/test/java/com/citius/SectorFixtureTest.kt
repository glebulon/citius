package com.citius

import java.io.File
import java.util.Locale
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Optional local integration test; the supplied driving log lives outside the Android project. */
class SectorFixtureTest {
    @Test fun suppliedLogAndClearlyMarkedSyntheticComparison() {
        val root = listOf(File("../../testfiles-fit"), File("../testfiles-fit"))
            .firstOrNull { File(it, "old-runs/session_20240915_143043_porsche_lap3_v3.csv").isFile }
        assumeTrue("Local source fixture not present", root != null)
        val source = File(root!!, "old-runs/session_20240915_143043_porsche_lap3_v3.csv")
        val demo = File(root, "SYNTHETIC-sector-comparison.csv")
        assumeTrue("Run tools/synthesize_sector_laps.py for the local comparison fixture", demo.isFile)
        val sourceLaps = source.bufferedReader().use { SectorTelemetry.readRaceChrono(it, "source", source.name) }
        val demoLaps = demo.bufferedReader().use { SectorTelemetry.readRaceChrono(it, "demo", demo.name) }
        assertEquals(1, sourceLaps.size)
        assertEquals(3, demoLaps.size)
        assertEquals(62.10437, sourceLaps.single().samples.last().timeSeconds, 1e-7)
        assertTrue(sourceLaps.single().warnings.any { it.contains("duplicate") })
        assertTrue(demoLaps.all { lap -> lap.warnings.any { it.contains("SYNTHETIC") } })
        assertTrue(demoLaps.drop(1).all { lap -> lap.samples.all { it.pedalPercent == null } })
        val report = SectorAnalysis.analyze(demoLaps)
        assertEquals(14, report.sectors.size)
        assertEquals(listOf("ACCELERATION", "SWEEPER", "ACCELERATION", "SLALOM", "ACCELERATION",
            "SLALOM", "SLALOM", "ACCELERATION", "SLALOM", "ACCELERATION", "SLALOM",
            "ACCELERATION", "SWEEPER", "ACCELERATION"), report.sectors.map { it.sectorType })
        assertEquals(3, report.laps.count { it.durationSeconds != null })
        assertTrue("Launch speed must not replace a corner apex",
            report.laps.first().sectors.any { it.apexSpeedMps != null && it.apexSpeedMps!! > 5.0 })
        listOf(62.10437, 60.8622826, 63.3464574).forEachIndexed { i, duration ->
            assertEquals(duration, report.laps[i].durationSeconds!!, 1e-6)
            assertEquals(duration, report.laps[i].sectors.sumOf { it.timeSeconds!! }, 1e-6)
        }
        assertEquals(report.bests.sumOf { it.timeSeconds }, report.theoreticalBestSeconds!!, 1e-9)
        assertTrue(report.theoreticalBestSeconds!! < report.bestLapSeconds!!)
        assertTrue(report.bests.map { it.lapId }.distinct().size > 1)
        assertTrue(report.insights.isNotEmpty())
        assertTrue(report.insights.any { "peak combined G" in it })
        assertTrue(report.insights.any { "braking onsets averaged" in it })
        assertTrue(report.insights.any { "cornering time" in it })
        assertTrue(report.insights.count { it.startsWith("Sector ") } >= 3)
        assertTrue(report.insights.any { "km/h" in it || "pp later" in it || "g lower" in it })
        assertTrue(report.laps.first().sectors.all { it.turnTimeSeconds != null })
        assertTrue(report.laps.drop(1).all { it.sectors.any { m -> m.turnTimeSeconds != null } })
        val target = File("build/reports/sector-comparison.csv")
        target.parentFile.mkdirs()
        target.bufferedWriter().use { out ->
            out.appendLine("# SYNTHETIC DEMO, not real multi-lap performance")
            out.appendLine("# Best lap seconds: ${String.format(Locale.US, "%.8f", report.bestLapSeconds)}")
            out.appendLine("# Theoretical best seconds: ${String.format(Locale.US, "%.8f", report.theoreticalBestSeconds)}")
            report.insights.forEachIndexed { index, insight ->
                out.appendLine("# Insight ${index + 1}: $insight")
            }
            out.appendLine("lap,sector,reference_start_m,reference_end_m,sector_type,turn_count,time_s,sector_best,entry_mps,apex_mps,decel_point_m,gas_pickup_m,acceleration_onset_m,peak_lateral_g,peak_decel_g,peak_combined_g,decel_events,decel_progress,accel_events,accel_progress,gas_events,gas_progress,turn_events,turn_time_s,max_turn_s")
            report.laps.forEach { lap ->
                lap.sectors.forEach { metric ->
                    val definition = report.sectors[metric.sectorIndex]
                    out.appendLine(Csv.row(listOf(lap.label, definition.label, definition.startDistanceM,
                        definition.endDistanceM, definition.sectorType, definition.turnCount, metric.timeSeconds,
                        report.bests.any { it.sectorIndex == metric.sectorIndex && it.lapId == lap.lapId },
                        metric.entrySpeedMps, metric.apexSpeedMps, metric.decelPointM, metric.gasPickupM,
                        metric.accelerationOnsetM, metric.peakLateralG, metric.peakDecelG,
                        metric.peakCombinedG,
                        metric.decelEventCount, metric.meanDecelProgress,
                        metric.accelEventCount, metric.meanAccelerationProgress,
                        metric.gasEventCount, metric.meanGasProgress,
                        metric.turnEventCount, metric.turnTimeSeconds,
                        metric.maxTurnTimeSeconds)))
                }
            }
        }
        println("Sector comparison evidence: ${target.canonicalPath}")
    }
}
