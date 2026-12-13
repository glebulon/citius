package com.citius

import org.junit.Assert.*
import org.junit.Test

class CoachRulesTest {
    private var n = 0
    private fun fact(kind: String, about: String, v: String, run: Int? = null,
                     refRun: Int? = null, sector: Int? = null) =
        CoachFact("X${++n}", FactTopic.BRAKE, kind, about, v, run, refRun, sector)

    private fun runFact(run: Int, total: Double = 60.0) = RunFacts(
        run = run, totalSeconds = total, gripLateralG = 0.9, gripCombinedG = 1.0,
        straightAccelMps2 = 3.0, intakeAirC = 30.0, ambientC = 25.0,
        balanceFeedback = emptyMap(), gripFeedback = null, annotations = emptyList(),
        setup = emptyMap())

    private fun set(facts: List<CoachFact>, runs: List<RunFacts>, best: Int? = null) =
        CoachFactSet(facts, runs, emptyList(), best ?: runs.minByOrNull { it.totalSeconds ?: 1e9 }?.run,
            emptyList(), null)

    @Test fun brakeLaterCandidateCitesItsFacts() {
        val facts = listOf(
            fact("sector_time", "run 6 sector 3 time vs run 4", "+0.41 s", 6, 4, 3),
            fact("decel_earlier", "run 6 sector 3: started slowing earlier than run 4 by", "30 ft", 6, 4, 3),
            fact("entry_speed", "run 6 sector 3 entry speed vs run 4", "-1.1 mph", 6, 4, 3),
            fact("peak_decel", "run 6 sector 3 peak braking vs run 4", "-0.12 g", 6, 4, 3)
        )
        val candidates = CoachRules.evaluate(set(facts, listOf(runFact(4, 58.0), runFact(6, 60.0))))
        val brake = candidates.single { it.kind == "brake_later_harder" }
        assertEquals("sector 3", brake.where)
        assertEquals(6, brake.run)
        assertEquals(4, brake.refRun)
        assertEquals(4, brake.facts.size)
        assertEquals("high", brake.conf)
        assertTrue(brake.gainSeconds > 0.4)
    }

    @Test fun noBrakeCandidateWhenEntrySpeedDiffers() {
        // Entry speed 4 mph lower: the earlier braking is explained by arrival, not technique.
        val facts = listOf(
            fact("sector_time", "run 6 sector 3 time vs run 4", "+0.41 s", 6, 4, 3),
            fact("decel_earlier", "x", "30 ft", 6, 4, 3),
            fact("entry_speed", "x", "-4.0 mph", 6, 4, 3)
        )
        val candidates = CoachRules.evaluate(set(facts, listOf(runFact(4, 58.0), runFact(6, 60.0))))
        assertTrue(candidates.none { it.kind.startsWith("brake_later") })
    }

    @Test fun coastingCandidateNeedsPoint4Seconds() {
        val facts = listOf(
            fact("sector_time", "x", "+0.4 s", 6, 4, 5),
            fact("coasting", "run 6 sector 5 coasting", "0.6 s", 6, 4, 5),
            fact("coasting", "run 4 sector 5 coasting", "0.2 s", 6, 4, 5)
        )
        val candidates = CoachRules.evaluate(set(facts, listOf(runFact(4), runFact(6))))
        val coast = candidates.single { it.kind == "coasting" }
        assertEquals(2, coast.facts.size)

        val small = facts.map { if (it.v == "0.6 s") it.copy(v = "0.3 s") else it }
        val none = CoachRules.evaluate(set(small, listOf(runFact(4), runFact(6))))
        assertTrue(none.none { it.kind == "coasting" })
    }

    @Test fun downshiftCandidateNeedsBothGearFacts() {
        val facts = listOf(
            fact("sector_time", "x", "+0.4 s", 6, 4, 2),
            fact("gear_exit_rpm", "run 6 sector 2 exit: gear and rpm", "3rd at 2,900 rpm", 6, 4, 2),
            fact("gear_lower_rpm", "rpm in 2nd gear at the same speed", "4,800 rpm", 6, 4, 2)
        )
        val candidates = CoachRules.evaluate(set(facts, listOf(runFact(4), runFact(6))))
        assertTrue(candidates.any { it.kind == "downshift" && it.cat == CandidateCategory.SHIFTING })

        val noLower = facts.filter { it.kind != "gear_lower_rpm" }
        assertTrue(CoachRules.evaluate(set(noLower, listOf(runFact(4), runFact(6))))
            .none { it.kind == "downshift" })
    }

    @Test fun rankingOrdersByConfidenceThenGain() {
        val ranked = Coach.rank(listOf(
            CoachCandidate("", CandidateCategory.DRIVING, "a", "low gain", conf = "high", gainSeconds = 0.1),
            CoachCandidate("", CandidateCategory.DRIVING, "b", "big gain", conf = "medium", gainSeconds = 1.0),
            CoachCandidate("", CandidateCategory.DRIVING, "c", "small gain", conf = "high", gainSeconds = 0.5)
        ))
        assertEquals(listOf("c", "a", "b"), ranked.map { it.kind })
        assertEquals(listOf("C1", "C2", "C3"), ranked.map { it.id })
    }

    @Test fun templatesRenderEveryKind() {
        val kinds = listOf("brake_later", "brake_later_harder", "brake_harder", "coasting",
            "throttle_earlier", "carry_speed", "tighter_line", "downshift", "focus_area",
            "setup_change", "check_hot_pressure", "revert_change")
        for (kind in kinds) {
            val c = CoachCandidate("C1", CandidateCategory.DRIVING, kind, "tip",
                where = "sector 3", run = 6, refRun = 4,
                facts = listOf("F1", "F2"), change = "x: 3 -> 2", why = "evidence")
            val rendered = CoachTemplates.render(c)
            assertTrue("$kind title blank", rendered.title.isNotBlank())
            assertTrue("$kind body blank", rendered.body.isNotBlank())
        }
    }

    @Test fun coastingTemplateFillsPlaceholders() {
        val c = CoachCandidate("C1", CandidateCategory.DRIVING, "coasting", "tip",
            where = "sector 5", run = 6, refRun = 4, facts = listOf("F6", "F7"))
        val rendered = CoachTemplates.render(c)
        assertTrue(rendered.body.contains("{F6}"))
        assertTrue(rendered.body.contains("{F7}"))
        assertTrue(rendered.body.contains("run 4"))
    }
}
