package com.citius

import kotlin.math.abs
import kotlin.math.max
import org.junit.Assert.*
import org.junit.Test

class CoachFactsTest {
    /** Same synthetic course shape as SectorAnalysisTest: two sweepers at t=15 and t=45. */
    private fun lap(id: String, label: String, firstScale: Double = 1.0, secondScale: Double = 1.0,
                    pedal: Boolean = true, latPeak: Double = 0.6): TelemetryLap {
        val samples = (0..600).map { i ->
            val t = i / 10.0
            val time = if (t <= 30) t * firstScale else 30 * firstScale + (t - 30) * secondScale
            val speed = 20 - 10 * max(0.0, 1 - abs(t - 15) / 5) -
                10 * max(0.0, 1 - abs(t - 45) / 5)
            val phase = t % 30
            TelemetryPoint(time, t * 10,
                GeoPoint(42 + Math.toDegrees(t * 10 / 6371008.8), -71.0),
                speed / (if (t <= 30) firstScale else secondScale),
                if (phase in 13.0..17.0 || phase in 43.0..47.0) latPeak else 0.1,
                when { phase in 12.0..<15.0 -> -0.3; phase in 15.0..20.0 -> 0.2; else -> 0.0 },
                if (pedal) (if (phase < 16) 0.0 else 80.0) else null)
        }
        return TelemetryLap(id, label, samples)
    }

    private fun session(scales: List<Pair<Double, Double>>, pedal: Boolean = true,
                        latPeak: Double = 0.6): Pair<SectorReport, List<TelemetryLap>> {
        val laps = scales.mapIndexed { i, (a, b) ->
            lap("run${i + 1}", "Run ${i + 1}", a, b, pedal, latPeak)
        }
        return SectorAnalysis.analyze(laps) to laps
    }

    @Test fun bestRunAndTimeDeltasAreFacts() {
        val (report, laps) = session(listOf(1.0 to 1.0, 0.95 to 0.95, 0.9 to 0.9, 1.0 to 1.0))
        val set = CoachFacts.build(report, laps)
        assertEquals(3, set.bestRun)
        val total = set.facts.filter { it.topic == FactTopic.TIME && it.sector == null }
        assertEquals(3, total.size) // every non-best run vs best
        val run4 = total.first { it.run == 4 }
        assertEquals(3, run4.refRun)
        assertTrue(run4.v.startsWith("+"))
        assertTrue(run4.v.endsWith(" s"))
        assertTrue(run4.about.contains("total time vs run 3"))
    }

    @Test fun sectorFactsCiteRunAndSector() {
        val (report, laps) = session(listOf(1.0 to 1.0, 0.9 to 0.9, 1.0 to 1.0))
        val set = CoachFacts.build(report, laps)
        val sectorFacts = set.facts.filter { it.topic == FactTopic.TIME && it.sector != null }
        assertTrue(sectorFacts.isNotEmpty())
        assertTrue(sectorFacts.all { it.run != null && it.refRun != null })
    }

    @Test fun missingPedalAndRpmAreCoverageNotesNotFabrication() {
        val (report, laps) = session(listOf(1.0 to 1.0, 0.9 to 0.9), pedal = false)
        val set = CoachFacts.build(report, laps)
        assertTrue(set.missing.any { it.contains("pedal") })
        assertTrue(set.missing.any { it.contains("RPM") })
        assertTrue(set.facts.none { it.topic == FactTopic.GEAR })
    }

    @Test fun coastingFactsUseBothRuns() {
        val (report, laps) = session(listOf(1.0 to 1.0, 0.9 to 0.9, 1.0 to 1.0))
        val set = CoachFacts.build(report, laps)
        val coasting = set.facts.filter { it.about.contains("coasting") }
        assertTrue(coasting.isNotEmpty())
        assertTrue(coasting.all { it.v.endsWith(" s") })
    }

    @Test fun gripTrendAppearsWhenEnvelopeFalls() {
        // Early runs grippy, later runs less: latPeak per run differs, so build manually.
        val laps = listOf(
            lap("run1", "Run 1", 1.0, 1.0, latPeak = 0.70),
            lap("run2", "Run 2", 1.0, 1.0, latPeak = 0.70),
            lap("run3", "Run 3", 1.0, 1.0, latPeak = 0.62),
            lap("run4", "Run 4", 1.0, 1.0, latPeak = 0.62)
        )
        val report = SectorAnalysis.analyze(laps)
        val set = CoachFacts.build(report, laps)
        val grip = set.facts.filter { it.topic == FactTopic.GRIP }
        assertTrue(grip.isNotEmpty())
        assertTrue(grip.first().v.startsWith("-"))
    }

    @Test fun annotationsAttributeToEnvironment() {
        val (report, laps) = session(listOf(1.0 to 1.0, 1.0 to 1.0))
        val entries = listOf(SetupLog.Entry(2, SetupLog.Kind.ANNOTATION, "wet", "1"))
        val set = CoachFacts.build(report, laps, entries)
        val cmp = set.comparisons.single()
        assertEquals(Attribution.ENVIRONMENT, cmp.attribution)
        assertTrue(cmp.note.contains("wet"))
    }

    @Test fun setupChangeAttributesToCar() {
        val (report, laps) = session(listOf(1.0 to 1.0, 1.0 to 1.0))
        val entries = listOf(
            SetupLog.Entry(0, SetupLog.Kind.SETUP, "swaybar_rear", "3", "pos", "profile"),
            SetupLog.Entry(2, SetupLog.Kind.SETUP, "swaybar_rear", "2", "pos")
        )
        val set = CoachFacts.build(report, laps, entries)
        assertEquals(Attribution.CAR, set.comparisons.single().attribution)
    }

    @Test fun feedbackFactsCountRecentRuns() {
        val (report, laps) = session(listOf(1.0 to 1.0, 1.0 to 1.0, 1.0 to 1.0))
        val entries = listOf(
            SetupLog.Entry(2, SetupLog.Kind.FEEDBACK, "balance_mid", "understeer"),
            SetupLog.Entry(3, SetupLog.Kind.FEEDBACK, "balance_mid", "understeer")
        )
        val set = CoachFacts.build(report, laps, entries)
        val feedback = set.facts.filter { it.topic == FactTopic.FEEDBACK }
        assertTrue(feedback.any { it.v == "2 of the last 2" })
    }

    @Test fun experimentEvaluationDetectsImprovementBeyondLearningCurve() {
        // Runs get faster everywhere (learning curve), but sectors 2 and 4
        // (the sweepers) improve extra after run 2.
        val laps = listOf(
            lap("run1", "Run 1", 1.00, 1.00),
            lap("run2", "Run 2", 0.98, 0.98),
            lap("run3", "Run 3", 0.90, 0.96),
            lap("run4", "Run 4", 0.89, 0.95)
        )
        val report = SectorAnalysis.analyze(laps)
        // firstScale compresses t<=30 which covers sector 2 only partially;
        // use the actual sector layout: sweepers are sectors 2 and 4.
        val result = CoachFacts.evaluateExperiment(report, 3, "swaybar_rear",
            affectedSectors = setOf(2, 4), unaffectedSectors = setOf(1, 3, 5))
        assertNotNull(result.effectSeconds)
    }

    @Test fun experimentInconclusiveWithTooFewRuns() {
        val (report, _) = session(listOf(1.0 to 1.0, 0.9 to 0.9))
        val result = CoachFacts.evaluateExperiment(report, 2, "swaybar_rear",
            affectedSectors = setOf(2), unaffectedSectors = setOf(1))
        assertEquals(ExperimentVerdict.INCONCLUSIVE, result.verdict)
    }

    @Test fun gearFactsNeedPowerbandAndRpm() {
        // No rpm channels in the synthetic laps: no gear facts even with a profile.
        val (report, laps) = session(listOf(1.0 to 1.0, 0.9 to 0.9))
        val profile = CarProfile(name = "Miata", gearRatios = listOf(3.136, 1.888, 1.33),
            finalDrive = 4.3, tireSize = "225/45R17", redlineRpm = 7200.0, powerbandFloorRpm = 4000.0)
        val set = CoachFacts.build(report, laps, profile = profile)
        assertTrue(set.facts.none { it.topic == FactTopic.GEAR })
    }
}
