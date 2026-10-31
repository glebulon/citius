package com.citius

import kotlin.math.abs
import kotlin.math.max
import org.junit.Assert.*
import org.junit.Test

class SectorAnalysisTest {
    private fun lap(id: String, firstScale: Double = 1.0, secondScale: Double = 1.0,
                    pedal: Boolean = true): TelemetryLap {
        val samples = (0..600).map { i ->
            val t = i / 10.0
            val time = if (t <= 30) t * firstScale else 30 * firstScale + (t - 30) * secondScale
            val speed = 20 - 10 * max(0.0, 1 - abs(t - 15) / 5) -
                10 * max(0.0, 1 - abs(t - 45) / 5)
            val phase = t % 30
            TelemetryPoint(time, t * 10,
                GeoPoint(42 + Math.toDegrees(t * 10 / 6371008.8), -71.0),
                speed / (if (t <= 30) firstScale else secondScale),
                if (phase in 13.0..17.0 || phase in 43.0..47.0) 0.6 else 0.1,
                when { phase in 12.0..<15.0 -> -0.3; phase in 15.0..20.0 -> 0.2; else -> 0.0 },
                if (pedal) (if (phase < 16) 0.0 else 80.0) else null)
        }
        return TelemetryLap(id, id, samples)
    }

    @Test fun fixedGatesGiveDifferentWinnersAndTheoreticalBest() {
        val report = SectorAnalysis.analyze(listOf(lap("reference"), lap("A", 0.9, 1.1), lap("B", 1.1, 0.8)))
        assertEquals("reference", report.referenceLapId)
        assertEquals(5, report.sectors.size)
        assertEquals(listOf("ACCELERATION", "SWEEPER", "ACCELERATION", "SWEEPER", "ACCELERATION"),
            report.sectors.map { it.sectorType })
        assertEquals(600.0, report.sectors.last().endDistanceM, 1e-6)
        assertEquals(listOf("A", "A", "B", "B", "B"), report.bests.map { it.lapId })
        assertEquals(53.78, report.theoreticalBestSeconds!!, 0.05)
        assertEquals(57.0, report.bestLapSeconds!!, 1e-6)
        report.laps.forEach { result ->
            assertEquals(result.durationSeconds!!, result.sectors.sumOf { it.timeSeconds!! }, 1e-8)
        }
        // Adding a lap does not move any boundary from the initial lap.
        assertEquals(SectorAnalysis.analyze(listOf(lap("reference"))).sectors, report.sectors)
    }

    @Test fun eventsUseObservedSignalsAndDoNotFabricatePedal() {
        val result = SectorAnalysis.analyze(listOf(lap("reference", pedal = false))).laps.single().sectors[1]
        assertNotNull(result.decelPointM)
        assertTrue(result.decelPointM!! in 117.0..123.0)
        assertNotNull(result.accelerationOnsetM)
        assertNull(result.gasPickupM)
        assertNull(result.fullThrottleM)
        assertEquals(0.6, result.peakLateralG!!, 1e-8)
        assertEquals(0.3, result.peakDecelG!!, 1e-8)
        val withPedal = SectorAnalysis.analyze(listOf(lap("pedal"))).laps.single().sectors[1]
        assertTrue(withPedal.gasPickupM!! in 157.0..162.0)
        assertTrue(withPedal.fullThrottleM!! >= withPedal.gasPickupM!!)
    }

    @Test fun alreadyOpenPedalIsNotNewGasPickup() {
        val original = lap("open")
        val open = original.copy(samples = original.samples.map { it.copy(pedalPercent = 80.0) })
        val result = SectorAnalysis.analyze(listOf(open))
        assertTrue(result.laps.single().sectors.all { it.gasPickupM == null && it.fullThrottleM == null })
    }

    @Test fun alreadyDeceleratingAtSearchBoundaryIsNotANewBrakePoint() {
        val original = lap("already braking")
        val sustained = original.copy(samples = original.samples.map { it.copy(longitudinalG = -0.3) })
        val report = SectorAnalysis.analyze(listOf(sustained))
        assertTrue(report.laps.single().sectors.all { it.decelPointM == null })
    }

    @Test fun badLapsCannotWinOrBecomeTheReference() {
        val good = lap("good")
        val aborted = lap("aborted", 0.5, 0.5).copy(complete = false)
        val gap = lap("gap").let { l -> l.copy(samples = l.samples.filterNot { it.timeSeconds in 20.0..22.0 }) }
        val wrongCourse = lap("elsewhere").let { l ->
            l.copy(samples = l.samples.map { it.copy(position = GeoPoint(it.position.latitude, -70.0)) })
        }
        val report = SectorAnalysis.analyze(listOf(aborted, gap, good, wrongCourse))
        assertEquals("good", report.referenceLapId)
        assertTrue(report.bests.all { it.lapId == "good" })
        assertTrue(report.laps.filter { it.lapId != "good" }.all { it.durationSeconds == null && it.warnings.isNotEmpty() })
    }

    @Test fun shortAndStationaryInputsDoNotCrash() {
        val samples = listOf(TelemetryPoint(0.0, 0.0, GeoPoint(42.0, -71.0)))
        assertNull(SectorAnalysis.analyze(listOf(TelemetryLap("short", "short", samples))).theoreticalBestSeconds)
        assertNull(SectorAnalysis.analyze(emptyList()).referenceLapId)
        val stopped = lap("stopped").copy(samples = lap("x").samples.map { it.copy(distanceMeters = 0.0) })
        assertNull(SectorAnalysis.analyze(listOf(stopped)).referenceLapId)
    }

    @Test fun positionOnlyStraightLapDerivesSpeedWithoutPedalOrFalseCorners() {
        val source = lap("position")
        val positions = source.copy(samples = source.samples.map {
            it.copy(speedMps = null, lateralG = null, longitudinalG = null, pedalPercent = null)
        })
        val report = SectorAnalysis.analyze(listOf(positions))
        assertEquals(1, report.sectors.size)
        val metric = report.laps.single().sectors.single()
        assertEquals(10.0, metric.entrySpeedMps!!, 1e-6)
        assertNull(metric.gasPickupM)
        assertNull(metric.decelPointM)
    }
}
