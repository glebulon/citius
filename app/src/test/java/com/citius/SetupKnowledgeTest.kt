package com.citius

import org.junit.Assert.*
import org.junit.Test

class SetupKnowledgeTest {
    private fun profile(
        frontBar: Boolean = true, rearBar: Boolean = true,
        frontBarPos: Double = 3.0, rearBarPos: Double = 3.0,
        hotFront: PressureWindow? = PressureWindow(34.0, 38.0),
        hotRear: PressureWindow? = PressureWindow(32.0, 36.0)
    ) = CarProfile(name = "Miata",
        hotPressureFront = hotFront, hotPressureRear = hotRear,
        adjustables = Adjustable.templates().map {
            when (it.id) {
                "swaybar_front" -> it.copy(enabled = frontBar, baseline = frontBarPos)
                "swaybar_rear" -> it.copy(enabled = rearBar, baseline = rearBarPos)
                "tire_pressure_front" -> it.copy(baseline = 30.0)
                "tire_pressure_rear" -> it.copy(baseline = 28.0)
                else -> it
            }
        })

    private fun runFact(run: Int, setup: Map<String, Double> = emptyMap(),
                        balance: Map<String, String> = emptyMap(), grip: Double = 0.9) = RunFacts(
        run = run, totalSeconds = 60.0, gripLateralG = grip, gripCombinedG = 1.0,
        straightAccelMps2 = 3.0, intakeAirC = 30.0, ambientC = 25.0,
        balanceFeedback = balance, gripFeedback = null, annotations = emptyList(), setup = setup)

    private fun factSet(runs: List<RunFacts>, facts: List<CoachFact> = emptyList()) =
        CoachFactSet(facts, runs, emptyList(), 1, emptyList(), null)

    private fun emptyReport() = SectorReport(null, emptyList(), emptyList(), emptyList(),
        null, null, emptyList(), emptyList())

    @Test fun hotPressureAboveWindowLowersColdByRoundedSteps() {
        val p = profile()
        val baseline = SetupLog.baseline(p).toMutableList()
        // Run 3 hot front pressure 40 psi; window mid 36; step 0.5 -> lower cold by 4 psi.
        baseline += SetupLog.Entry(3, SetupLog.Kind.HOT_PRESSURE, "tire_pressure_front", "40", "psi")
        val entries = baseline.toList()
        val setup = SetupLog.effectiveSetup(entries, 3)
        val facts = factSet(listOf(runFact(1, setup), runFact(2, setup), runFact(3, setup)))
        val candidates = SetupKnowledge.evaluate(facts, entries, p, emptyReport())
        val pressure = candidates.singleOrNull { it.adj == "tire_pressure_front" }
        assertNotNull(pressure)
        // cold 30 - 4 steps*1.0? step is 0.5: diff = 40-36 = 4 psi -> 8 half-psi steps = 4 psi.
        assertTrue(pressure!!.change!!.contains("30 psi -> 26.0 psi") || pressure.change!!.contains("30 psi -> 26 psi"))
    }

    @Test fun noPressureCandidateWhenAdjustableDisabled() {
        val p = profile().copy(adjustables = Adjustable.templates().map {
            if (it.kind == AdjustableKind.TIRE_PRESSURE) it.copy(enabled = false) else it
        })
        val entries = listOf(SetupLog.Entry(2, SetupLog.Kind.HOT_PRESSURE, "tire_pressure_front", "42", "psi"))
        val facts = factSet(listOf(runFact(1), runFact(2)))
        assertTrue(SetupKnowledge.evaluate(facts, entries, p, emptyReport()).none {
            it.adj == "tire_pressure_front" && it.kind == "setup_change" })
    }

    @Test fun understeerOnTwoRunsSuggestsSofterFrontBar() {
        val p = profile()
        val entries = SetupLog.baseline(p) + listOf(
            SetupLog.Entry(2, SetupLog.Kind.FEEDBACK, "balance_mid", "understeer"),
            SetupLog.Entry(3, SetupLog.Kind.FEEDBACK, "balance_mid", "understeer")
        )
        val setup = SetupLog.effectiveSetup(entries, 3)
        val facts = factSet(listOf(runFact(1, setup), runFact(2, setup, mapOf("mid" to "understeer")),
            runFact(3, setup, mapOf("mid" to "understeer"))))
        val candidates = SetupKnowledge.evaluate(facts, entries, p, emptyReport())
        val bar = candidates.singleOrNull { it.adj == "swaybar_front" }
        assertNotNull(bar)
        assertTrue(bar!!.change!!.contains("3 -> 2") || bar.change!!.contains("position 3"))
    }

    @Test fun oversteerSuggestsStifferFrontOrSofterRear() {
        val p = profile()
        val entries = SetupLog.baseline(p) + listOf(
            SetupLog.Entry(2, SetupLog.Kind.FEEDBACK, "balance_mid", "oversteer"),
            SetupLog.Entry(3, SetupLog.Kind.FEEDBACK, "balance_exit", "oversteer")
        )
        val setup = SetupLog.effectiveSetup(entries, 3)
        val facts = factSet(listOf(runFact(1, setup), runFact(2, setup, mapOf("mid" to "oversteer")),
            runFact(3, setup, mapOf("exit" to "oversteer"))))
        val candidates = SetupKnowledge.evaluate(facts, entries, p, emptyReport())
        // Front bar stiffened (3 -> 4) is the first option.
        val bar = candidates.singleOrNull { it.adj == "swaybar_front" }
        assertNotNull(bar)
        assertTrue(bar!!.change!!.contains("3 -> 4"))
    }

    @Test fun swaybarAtRangeEndFallsBackToOtherAxle() {
        val p = profile(frontBarPos = 1.0) // front already softest
        val entries = SetupLog.baseline(p) + listOf(
            SetupLog.Entry(2, SetupLog.Kind.FEEDBACK, "balance_mid", "understeer"),
            SetupLog.Entry(3, SetupLog.Kind.FEEDBACK, "balance_mid", "understeer")
        )
        val setup = SetupLog.effectiveSetup(entries, 3)
        val facts = factSet(listOf(runFact(1, setup), runFact(2, setup, mapOf("mid" to "understeer")),
            runFact(3, setup, mapOf("mid" to "understeer"))))
        val candidates = SetupKnowledge.evaluate(facts, entries, p, emptyReport())
        assertTrue(candidates.none { it.adj == "swaybar_front" })
        // Rear bar stiffened instead (3 -> 4).
        assertTrue(candidates.any { it.adj == "swaybar_rear" && it.change!!.contains("3 -> 4") })
    }

    @Test fun noSetupCandidateWhenBarsDisabled() {
        val p = profile(frontBar = false, rearBar = false)
        val entries = listOf(
            SetupLog.Entry(2, SetupLog.Kind.FEEDBACK, "balance_mid", "understeer"),
            SetupLog.Entry(3, SetupLog.Kind.FEEDBACK, "balance_mid", "understeer")
        )
        val facts = factSet(listOf(runFact(1), runFact(2, balance = mapOf("mid" to "understeer")),
            runFact(3, balance = mapOf("mid" to "understeer"))))
        assertTrue(SetupKnowledge.evaluate(facts, entries, p, emptyReport())
            .none { it.adj?.startsWith("swaybar") == true })
    }

    @Test fun oneChangePerCandidateAndNeverPastRange() {
        val p = profile(frontBarPos = 1.0, rearBarPos = 5.0) // both at understeer-correction limits
        val entries = SetupLog.baseline(p) + listOf(
            SetupLog.Entry(2, SetupLog.Kind.FEEDBACK, "balance_mid", "understeer"),
            SetupLog.Entry(3, SetupLog.Kind.FEEDBACK, "balance_mid", "understeer")
        )
        val setup = SetupLog.effectiveSetup(entries, 3)
        val facts = factSet(listOf(runFact(1, setup), runFact(2, setup, mapOf("mid" to "understeer")),
            runFact(3, setup, mapOf("mid" to "understeer"))))
        val candidates = SetupKnowledge.evaluate(facts, entries, p, emptyReport())
        // Neither bar can move further in the understeer direction: no candidate.
        assertTrue(candidates.none { it.adj?.startsWith("swaybar") == true })
    }
}
