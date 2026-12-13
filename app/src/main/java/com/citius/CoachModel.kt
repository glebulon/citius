package com.citius

/**
 * One blocking text generation. Implementations: LiteRtCoachModel (on-device
 * LiteRT-LM), TemplateCoachModel (no model needed), fakes in tests.
 */
interface CoachModel {
    /** Empty when usable; otherwise the reason generation is unavailable. */
    val availability: String

    /**
     * One generation. [system] goes to the conversation's system instruction;
     * [user] is the user message. Returns the raw reply text. Cancellation
     * abandons the generation; the implementation serializes all calls on a
     * single owner thread.
     */
    suspend fun generate(system: String, user: String, temperature: Double, maxOutputTokens: Int): String

    fun close()
}

/**
 * Tier D and the fallback path: no model at all. Produces valid coach JSON
 * straight from the candidate templates, so the rendering pipeline is
 * identical whether or not a model phrased the cards.
 */
class TemplateCoachModel(private val maxCards: Int) : CoachModel {
    override val availability get() = ""

    override suspend fun generate(system: String, user: String, temperature: Double,
                                  maxOutputTokens: Int): String =
        throw UnsupportedOperationException("TemplateCoachModel uses render(), not generate()")

    /**
     * Assembles the report JSON from template text with the same {F#}
     * placeholders the model would write.
     */
    fun render(candidates: List<CoachCandidate>, summary: String): String {
        val cards = candidates.take(maxCards).joinToString(",") { c ->
            val r = CoachTemplates.render(c)
            """{"c":"${c.id}","title":${jsonString(r.title)},"body":${jsonString(r.body)}}"""
        }
        return """{"summary":${jsonString(summary)},"cards":[$cards]}"""
    }

    /** Plain-language fallback summary when no model writes one. */
    fun summary(facts: CoachFactSet, candidates: List<CoachCandidate>): String {
        val best = facts.bestRun
        val parts = mutableListOf<String>()
        if (best != null) parts += "Run $best is your best so far."
        if (candidates.isNotEmpty()) {
            val top = candidates.first()
            parts += "Biggest gain: ${top.tip}" + (top.where?.let { " in $it" } ?: "") + "."
        }
        return parts.joinToString(" ").ifEmpty { "Session analysis is ready." }
    }

    override fun close() {}

    companion object {
        internal fun jsonString(text: String): String = buildString {
            append('"')
            for (ch in text) when (ch) {
                '"' -> append("\\\"")
                '\\' -> append("\\\\")
                '\n' -> append("\\n")
                else -> append(ch)
            }
            append('"')
        }
    }
}
