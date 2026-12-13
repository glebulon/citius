package com.citius

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class CoachChatTest {

    private fun factSet() = CoachFactSet(
        facts = listOf(
            CoachFact("F1", FactTopic.TIME, "total_time", "run 3 total time vs run 1 (best)", "+0.80 s"),
            CoachFact("F2", FactTopic.BRAKE, "decel_shift", "run 3 sector 2: started slowing earlier than run 1 by", "20 ft",
                run = 3, refRun = 1, sector = 2),
            CoachFact("F3", FactTopic.THROTTLE, "coasting", "run 3 sector 4 coasting between slowing and accelerating", "0.5 s",
                run = 3, sector = 4),
            CoachFact("F4", FactTopic.GRIP, "grip_trend", "peak lateral grip trend across runs", "-0.05 g"),
            CoachFact("F5", FactTopic.GEAR, "exit_gear", "run 3 sector 2 exit: gear and rpm", "3rd at 2,900 rpm",
                run = 3, sector = 2)
        ),
        runs = listOf(
            RunFacts(1, 55.0, 1.05, 1.10, 4.5, 30.0, 28.0, emptyMap(), null, emptyList(), emptyMap()),
            RunFacts(2, 55.4, 1.02, 1.08, 4.4, 31.0, 28.0, emptyMap(), null, emptyList(), emptyMap()),
            RunFacts(3, 55.8, 1.00, 1.05, 4.3, 33.0, 28.0, emptyMap(), null, emptyList(), emptyMap())
        ),
        comparisons = emptyList(), bestRun = 1, missing = emptyList(), gearModel = null
    )

    private fun input(tier: Tier = Tier.B) = CoachOrchestrator.Input(
        facts = factSet(), candidates = emptyList(), profile = null,
        setupEntries = emptyList(), tier = tier, sessionType = "autocross")

    private class FakeModel(vararg val replies: String) : CoachModel {
        var calls = 0
        val prompts = mutableListOf<String>()
        override val availability = ""
        override suspend fun generate(system: String, user: String, temperature: Double,
                                      maxOutputTokens: Int): String {
            prompts += user
            return replies.getOrElse(calls++) { replies.last() }
        }
        override fun close() {}
    }

    @Test fun `braking questions retrieve brake facts`() {
        val facts = CoachChat.retrieve("where should I brake later?", factSet())
        assertTrue(facts.any { it.id == "F2" })
    }

    @Test fun `gear questions retrieve gear facts`() {
        val facts = CoachChat.retrieve("should I downshift before sector 2?", factSet())
        assertTrue(facts.any { it.id == "F5" })
    }

    @Test fun `grip questions retrieve grip facts`() {
        val facts = CoachChat.retrieve("why is my grip falling?", factSet())
        assertTrue(facts.any { it.id == "F4" })
    }

    @Test fun `generic questions still retrieve something`() {
        val facts = CoachChat.retrieve("how am I doing?", factSet())
        assertTrue(facts.isNotEmpty())
    }

    @Test fun `retrieval is capped`() {
        val facts = CoachChat.retrieve("braking", factSet(), maxFacts = 2)
        assertTrue(facts.size <= 2)
    }

    @Test fun `valid answer passes`() {
        val facts = CoachChat.retrieve("brake", factSet())
        val errors = CoachChat.validateAnswer("In run 3 you started slowing {F2} earlier than run 1.", facts)
        assertTrue(errors.joinToString(";"), errors.isEmpty())
    }

    @Test fun `hallucinated number is rejected`() {
        val facts = CoachChat.retrieve("brake", factSet())
        val errors = CoachChat.validateAnswer("Brake 17 ft later.", facts)
        assertTrue(errors.any { it.contains("17") })
    }

    @Test fun `unknown placeholder is rejected`() {
        val facts = CoachChat.retrieve("brake", factSet())
        val errors = CoachChat.validateAnswer("Your grip dropped {F99}.", facts)
        assertTrue(errors.any { it.contains("F99") })
    }

    @Test fun `brake pressure claims are rejected`() {
        val facts = CoachChat.retrieve("brake", factSet())
        val errors = CoachChat.validateAnswer("Your brake pressure was low.", facts)
        assertTrue(errors.any { it.contains("brake pressure") })
    }

    @Test fun `cant-tell passes validation`() {
        val errors = CoachChat.validateAnswer(CoachPrompts.CANT_TELL, factSet().facts)
        assertTrue(errors.isEmpty())
    }

    @Test fun `overlong answers are rejected`() {
        val facts = CoachChat.retrieve("brake", factSet())
        val long = (1..110).joinToString(" ") { "word" }
        assertTrue(CoachChat.validateAnswer(long, facts).any { it.contains("80 words") })
    }

    @Test fun `model answer passes through with expansion`() = runBlocking {
        val model = FakeModel("In run 3 you started slowing {F2} earlier than run 1.")
        val answer = CoachChat.answer("where should I brake?", input(), "summary", model)
        assertTrue(answer.model)
        assertTrue(answer.text.contains("20 ft"))
        assertFalse(answer.text.contains("{F2}"))
    }

    @Test fun `invalid model answer retries then refuses`() = runBlocking {
        val model = FakeModel("brake 13 ft later")
        val answer = CoachChat.answer("where should I brake?", input(), "summary", model)
        assertEquals(2, model.calls)
        assertEquals(CoachPrompts.CANT_TELL, answer.text)
        assertFalse(answer.model)
    }

    @Test fun `no model answers with raw data lines`() = runBlocking {
        val answer = CoachChat.answer("where should I brake?", input(), "summary", null)
        assertFalse(answer.model)
        assertTrue(answer.text.contains("20 ft"))
        assertTrue(answer.text.contains("relevant data"))
    }

    @Test fun `tier D uses data lines even with a model`() = runBlocking {
        val answer = CoachChat.answer("where should I brake?", input(Tier.D), "summary", FakeModel("x"))
        assertFalse(answer.model)
    }

    @Test fun `no relevant facts means plain refusal`() = runBlocking {
        val empty = input().copy(facts = factSet().copy(facts = emptyList()))
        val answer = CoachChat.answer("anything?", empty, "summary", FakeModel("x"))
        assertEquals(CoachPrompts.CANT_TELL, answer.text)
    }

    @Test fun `retrieval respects fact topics not strings`() {
        // "pressure" is a setup keyword; it must not pull in brake facts.
        val topics = CoachChat.topicsFor("what tire pressure should I run?")
        assertTrue(FactTopic.SETUP in topics)
        assertTrue(FactTopic.BRAKE !in topics)
    }
}
