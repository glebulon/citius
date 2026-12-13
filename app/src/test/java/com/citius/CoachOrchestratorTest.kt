package com.citius

import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

class CoachOrchestratorTest {
    private val root = Files.createTempDirectory("coachorch").toFile()

    @After fun cleanup() { root.deleteRecursively() }

    private fun factSet() = CoachFactSet(
        facts = listOf(
            CoachFact("F1", FactTopic.TIME, "total_time", "run 3 total time vs run 1 (best)", "+0.80 s"),
            CoachFact("F2", FactTopic.BRAKE, "decel_shift", "run 3 sector 2: started slowing earlier than run 1 by", "20 ft",
                run = 3, refRun = 1, sector = 2),
            CoachFact("F3", FactTopic.THROTTLE, "coasting", "run 3 sector 4 coasting between slowing and accelerating", "0.5 s",
                run = 3, sector = 4)
        ),
        runs = listOf(
            RunFacts(1, 55.0, 1.05, 1.10, 4.5, 30.0, 28.0, emptyMap(), null, emptyList(), emptyMap()),
            RunFacts(2, 55.4, 1.02, 1.08, 4.4, 31.0, 28.0, emptyMap(), null, emptyList(), emptyMap()),
            RunFacts(3, 55.8, 1.00, 1.05, 4.3, 33.0, 28.0, emptyMap(), null, emptyList(), emptyMap())
        ),
        comparisons = emptyList(),
        bestRun = 1,
        missing = emptyList(),
        gearModel = null
    )

    private fun candidates() = listOf(
        CoachCandidate("C1", CandidateCategory.DRIVING, "brake_later", "brake later",
            where = "sector 2", sector = 2, run = 3, refRun = 1, conf = "high",
            facts = listOf("F1", "F2"), gainSeconds = 0.4),
        CoachCandidate("C2", CandidateCategory.DRIVING, "coasting", "cut the coast",
            where = "sector 4", sector = 4, run = 3, refRun = 1, conf = "medium",
            facts = listOf("F3"), gainSeconds = 0.3)
    )

    private fun input(tier: Tier = Tier.B) = CoachOrchestrator.Input(
        facts = factSet(), candidates = candidates(), profile = null,
        setupEntries = emptyList(), tier = tier, sessionType = "autocross"
    )

    /** Fake model returning scripted replies in order; records the prompts. */
    private class FakeModel(vararg val replies: String) : CoachModel {
        val prompts = mutableListOf<String>()
        var calls = 0
        override val availability = ""
        override suspend fun generate(system: String, user: String, temperature: Double,
                                      maxOutputTokens: Int): String {
            prompts += user
            return replies.getOrElse(calls++) { replies.last() }
        }
        override fun close() {}
    }

    private fun goodReply() = """
        {"summary":"Run 1 is still your best.",
         "cards":[
          {"c":"C1","title":"Brake later in sector 2","body":"In run 3 you started slowing {F2} earlier than run 1. Use your run 1 braking point."},
          {"c":"C2","title":"Cut the coast in sector 4","body":"You coasted {F3} between slowing and accelerating. Roll onto the throttle earlier."}
         ]}
    """.trimIndent()

    @Test fun validModelOutputPassesThrough() = runBlocking {
        val report = CoachOrchestrator.generate(input(), FakeModel(goodReply()))
        assertEquals(2, report.cards.size)
        assertTrue(report.cards.none { it.fallback })
        assertTrue(report.cards[0].body.contains("20 ft"))
        assertEquals("Run 1 is still your best.", report.summary)
        assertEquals(Tier.B.name, report.tier)
        assertEquals(CoachPrompts.REPORT_VERSION, report.promptVersion)
    }

    @Test fun nullModelYieldsTemplateReport() = runBlocking {
        val report = CoachOrchestrator.generate(input(), null)
        assertEquals(2, report.cards.size)
        assertTrue(report.cards.all { it.fallback })
        assertTrue(report.cards[0].body.contains("20 ft"))
    }

    @Test fun tierDIgnoresModelEntirely() = runBlocking {
        val report = CoachOrchestrator.generate(input(Tier.D), FakeModel(goodReply()))
        assertTrue(report.cards.all { it.fallback })
    }

    @Test fun invalidCardFallsBackToTemplateButValidCardSurvives() = runBlocking {
        val bad = """
            {"summary":"Run 1 is still your best.",
             "cards":[
              {"c":"C1","title":"Brake later","body":"You braked 999 ft earlier."},
              {"c":"C2","title":"Cut the coast","body":"You coasted {F3} between slowing and accelerating."}
             ]}
        """.trimIndent()
        // First reply has a hallucinated number on C1; retry (if any) repeats it.
        val model = FakeModel(bad)
        val report = CoachOrchestrator.generate(input(), model)
        assertEquals(2, report.cards.size)
        val c1 = report.cards.first { it.candidateId == "C1" }
        val c2 = report.cards.first { it.candidateId == "C2" }
        assertTrue(c1.fallback)
        assertFalse(c2.fallback)
        assertFalse(c1.body.contains("999"))
    }

    @Test fun fatalOutputRetriesOnceThenFallsBack() = runBlocking {
        val model = FakeModel("I am a helpful assistant, here is prose with no json")
        val report = CoachOrchestrator.generate(input(), model)
        assertTrue(report.cards.all { it.fallback })
        assertEquals(2, model.calls)  // one retry, not a loop
    }

    @Test fun retryMessageIsSentWhenValidationFails() = runBlocking {
        val bad = """{"summary":"x","cards":[{"c":"C9","title":"t","body":"b"}]}"""
        val model = FakeModel(bad, goodReply())
        val report = CoachOrchestrator.generate(input(), model)
        assertEquals(2, model.calls)
        assertTrue(model.prompts[1].contains("not accepted"))
        assertTrue(report.cards.any { !it.fallback })
    }

    @Test fun modelExceptionYieldsTemplateReport() = runBlocking {
        val model = object : CoachModel {
            override val availability = ""
            override suspend fun generate(system: String, user: String, temperature: Double,
                                          maxOutputTokens: Int): String = throw RuntimeException("boom")
            override fun close() {}
        }
        val report = CoachOrchestrator.generate(input(), model)
        assertTrue(report.cards.all { it.fallback })
        assertEquals(2, report.cards.size)
    }

    @Test fun unavailableModelFallsBack() = runBlocking {
        val model = object : CoachModel {
            override val availability = "model file missing"
            override suspend fun generate(system: String, user: String, temperature: Double,
                                          maxOutputTokens: Int): String = error("unreachable")
            override fun close() {}
        }
        val report = CoachOrchestrator.generate(input(), model)
        assertTrue(report.cards.all { it.fallback })
    }

    @Test fun cacheFreshness() = runBlocking {
        val inp = input()
        val report = CoachOrchestrator.generate(inp, FakeModel(goodReply()))
        assertTrue(CoachStore.fresh(report, inp))
        // A new run invalidates the cache.
        val moreRuns = inp.copy(facts = inp.facts.copy(
            runs = inp.facts.runs + RunFacts(4, 56.0, null, null, null, null, null,
                emptyMap(), null, emptyList(), emptyMap())))
        assertFalse(CoachStore.fresh(report, moreRuns))
        // A tier change invalidates the cache.
        assertFalse(CoachStore.fresh(report, inp.copy(tier = Tier.C)))
    }

    @Test fun reportRoundTripsThroughStore() = runBlocking {
        val session = File(root, "session1").apply { mkdirs() }
        val report = CoachOrchestrator.generate(input(), FakeModel(goodReply()))
        CoachStore.writeReport(session, report)
        assertEquals(report, CoachStore.readReport(session))
    }

    @Test fun chatTurnsRoundTrip() {
        val session = File(root, "session2").apply { mkdirs() }
        CoachStore.appendChat(session, CoachStore.ChatTurn("q1", "a1", 1000))
        CoachStore.appendChat(session, CoachStore.ChatTurn("q2", "a2", 2000))
        val turns = CoachStore.readChat(session)
        assertEquals(2, turns.size)
        assertEquals("q2", turns[1].question)
        assertEquals(emptyList<CoachStore.ChatTurn>(), CoachStore.readChat(File(root, "nosuch")))
    }

    @Test fun tierCReportUsesFewerCards() = runBlocking {
        val three = candidates() + CoachCandidate("C3", CandidateCategory.DRIVING, "coasting",
            "another coast spot", where = "sector 5", sector = 5, run = 3, refRun = 1,
            conf = "low", facts = listOf("F3"), gainSeconds = 0.1)
        val inp = input(Tier.C).copy(candidates = three)
        val report = CoachOrchestrator.generate(inp, null)
        assertTrue(report.cards.size <= 3)
    }
}
