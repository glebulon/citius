package com.citius

/**
 * Follow-up chat. Retrieval is deterministic keyword matching over the typed
 * fact topics; the model only phrases what the facts already say. Answers go
 * through the same number/banned-claim validation as report cards, with one
 * retry and a refusal fallback.
 */
object CoachChat {

    data class Answer(
        val text: String,
        /** True when the model phrased it; false for fallback/refusal. */
        val model: Boolean,
        /** Fact ids the answer cites, for the "show data" affordance. */
        val facts: List<String> = emptyList()
    )

    private val topicKeywords = mapOf(
        FactTopic.BRAKE to listOf("brake", "braking", "slowing", "stopping"),
        FactTopic.THROTTLE to listOf("throttle", "gas", "accelerat", "coast"),
        FactTopic.GEAR to listOf("gear", "shift", "downshift", "upshift", "rpm"),
        FactTopic.GRIP to listOf("grip", "tire", "tyre", "sliding", "traction", "understeer", "oversteer"),
        FactTopic.TIME to listOf("time", "fast", "slow", "lap", "run", "gain", "lose", "losing", "quicker"),
        FactTopic.CONSISTENCY to listOf("consistent", "inconsistent", "repeat", "mistake", "varies"),
        FactTopic.CONDITIONS to listOf("hot", "cold", "temp", "weather", "heat"),
        FactTopic.SETUP to listOf("setup", "swaybar", "sway bar", "pressure", "psi", "damper", "shock",
            "camber", "toe", "bias", "adjust", "change"),
        FactTopic.POWER to listOf("power", "engine", "straight", "accel"),
        FactTopic.FEEDBACK to listOf("feel", "felt", "balance", "push", "loose")
    )

    /** Topics the question asks about; empty means the question is generic. */
    fun topicsFor(question: String): Set<FactTopic> {
        val q = question.lowercase()
        return topicKeywords.filter { (_, words) -> words.any { it in q } }.keys
    }

    /**
     * Retrieves relevant facts, preferring the question's topics and the
     * session's final runs, capped at a token budget of roughly
     * [maxFacts] entries.
     */
    fun retrieve(question: String, facts: CoachFactSet, maxFacts: Int = 24): List<CoachFact> {
        val topics = topicsFor(question)
        val scored = facts.facts.map { f ->
            var score = 0
            if (topics.isEmpty()) score += 1
            if (f.topic in topics) score += 4
            if (f.run == facts.runs.maxOfOrNull { it.run }) score += 1
            if (f.run == facts.bestRun) score += 1
            if (f.confidence >= 0.8) score += 1
            score to f
        }
        return scored.filter { it.first > 0 }
            .sortedWith(compareByDescending<Pair<Int, CoachFact>> { it.first }.thenBy { it.second.id })
            .take(maxFacts).map { it.second }
    }

    /** Deterministic fact lines for the prompt: "F3: about = value". */
    fun factLines(facts: List<CoachFact>): List<String> =
        facts.map { "${it.id}: ${it.about} = ${it.v}" }

    /**
     * Validates a chat answer. The number rule is the report rule with no
     * candidate scoping: any number must come from the retrieved facts.
     */
    fun validateAnswer(raw: String, facts: List<CoachFact>): List<String> {
        val errors = mutableListOf<String>()
        val text = raw.trim()
        if (text.isEmpty()) return listOf("empty answer")
        if (text == CoachPrompts.CANT_TELL) return emptyList()
        if (text.split(Regex("\\s+")).size > 100) errors += "answer over 80 words"
        val pack = CoachPack(v = 1, units = "mph, psi, ft, g, °F",
            session = CoachPack.Session("autocross", 0, null),
            facts = facts.map { CoachPack.Fact(it.id, it.about, it.v) })
        val expanded = CoachValidator.expand(text, pack)
        // Placeholders must reference retrieved facts.
        for (fid in CoachValidator.placeholderIds(text)) {
            if (facts.none { it.id == fid }) errors += "placeholder {$fid} was not in the prompt"
        }
        errors += CoachValidator.numberErrors(expanded, pack, null, "answer")
        errors += listOf("brake pressure", "steering angle").filter { expanded.contains(it, ignoreCase = true) }
            .map { "claims '$it' the car cannot measure" }
        return errors.distinct()
    }

    /**
     * Answers one question. Retrieval, prompt, validate, one retry, then the
     * refusal sentence. With no model, answers are the refusal plus the most
     * relevant facts in plain lines — honest about being rule-based.
     */
    suspend fun answer(
        question: String,
        input: CoachOrchestrator.Input,
        summary: String,
        model: CoachModel?
    ): Answer {
        val facts = retrieve(question, input.facts)
        if (facts.isEmpty()) {
            return Answer(CoachPrompts.CANT_TELL, model = false)
        }
        if (model == null || model.availability.isNotEmpty() || !input.tier.hasModel) {
            // Tier D / no model: show the closest relevant data, no phrasing.
            val lines = facts.take(4).joinToString("\n") { "${it.about}: ${it.v}" }
            return Answer("Rule-based tips can't answer in sentences, but here is the relevant data:\n$lines",
                model = false, facts = facts.take(4).map { it.id })
        }
        val qwen = input.tier == Tier.C
        val setupLines = input.profile?.enabledAdjustables?.map {
            "${it.id}: ${it.displayName}" } ?: emptyList()
        val candidateLines = input.candidates.take(8).map {
            "${it.id}: ${it.cat.name.lowercase()} ${it.where ?: ""} — ${it.tip}".trim()
        }
        val user = CoachPrompts.chatUser(summary, setupLines, factLines(facts),
            candidateLines, question, qwen)
        val settings = TierSelector.settings(input.tier)
        return try {
            var raw = model.generate(CoachPrompts.chatSystem, user, 0.3, settings.maxOutputTokensChat)
            var errors = validateAnswer(raw, facts)
            if (errors.isNotEmpty()) {
                val retry = "Your answer was not accepted:\n" + errors.take(4).joinToString("\n") { "- $it" } +
                    "\nAnswer again following all rules.\n\n" + user
                raw = model.generate(CoachPrompts.chatSystem, retry, 0.3, settings.maxOutputTokensChat)
                errors = validateAnswer(raw, facts)
            }
            val text = if (qwen) CoachPrompts.stripThinking(raw).trim() else raw.trim()
            if (errors.isEmpty()) {
                Answer(CoachValidator.expand(text,
                    CoachPack(v = 1, units = "", session = CoachPack.Session("", 0, null),
                        facts = facts.map { CoachPack.Fact(it.id, it.about, it.v) })),
                    model = true,
                    facts = CoachValidator.placeholderIds(text))
            } else {
                Answer(CoachPrompts.CANT_TELL, model = false)
            }
        } catch (e: Exception) {
            Answer(CoachPrompts.CANT_TELL, model = false)
        }
    }
}
