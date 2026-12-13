package com.citius

import kotlinx.serialization.Serializable

/**
 * The data handed to the model, keys short and values pre-formatted in
 * display units so the model never converts and the validator compares the
 * same numbers the driver reads. Format versioned by [CoachPack.v].
 */
@Serializable
data class CoachPack(
    val v: Int,
    val units: String,
    val car: Car? = null,
    val session: Session,
    val setup_now: List<SetupItem> = emptyList(),
    val changes: List<String> = emptyList(),
    val feedback: List<String> = emptyList(),
    val facts: List<Fact> = emptyList(),
    val cands: List<Candidate> = emptyList(),
    val missing: List<String> = emptyList()
) {
    @Serializable
    data class Car(val name: String, val drive: String, val trans: String, val tires: String)

    @Serializable
    data class Session(val type: String, val runs: Int, val best: String?, val conditions: String? = null)

    @Serializable
    data class SetupItem(val id: String, val part: String, val now: String,
                         val range: String? = null, val step: String? = null)

    @Serializable
    data class Fact(val id: String, val about: String, val v: String)

    @Serializable
    data class Candidate(val id: String, val cat: String, val where: String? = null,
                         val adj: String? = null, val tip: String? = null,
                         val change: String? = null, val why: String? = null,
                         val conf: String, val facts: List<String> = emptyList())

    companion object {
        /** Rough token estimate: 4 characters per token. */
        fun estimateTokens(text: String) = (text.length + 3) / 4

        /**
         * Builds the pack: top candidates and the facts they cite, plus
         * run-level context facts, trimmed until the token estimate fits
         * [tokenBudget].
         */
        fun build(
            facts: CoachFactSet,
            candidates: List<CoachCandidate>,
            profile: CarProfile?,
            sessionType: String,
            setupEntries: List<SetupLog.Entry>,
            tokenBudget: Int = 2000
        ): CoachPack {
            val best = facts.bestRun
            val runs = facts.runs.size

            fun packFor(cands: List<CoachCandidate>, includeContext: Boolean): CoachPack {
                val cited = cands.flatMap { it.facts }.toSet()
                val contextFacts = facts.facts.filter {
                    includeContext && it.kind == "total_time" ||
                        it.kind == "grip_trend" || it.kind == "feedback_count" ||
                        it.kind == "conditions_temp"
                }.map { it.id }
                val keep = (cited + contextFacts).toSet()
                return CoachPack(
                    v = 1,
                    units = "mph, psi, ft, g, \u00B0F",
                    car = profile?.takeIf { it.name.isNotBlank() }?.let {
                        Car(it.name, it.drivetrain.name,
                            it.transmission.name.lowercase(),
                            it.tireCategory.name.lowercase().replace("tw200", "200TW street"))
                    },
                    session = Session(sessionType, runs, best?.let { "run $it" }),
                    setup_now = profile?.enabledAdjustables?.mapNotNull { adj ->
                        val latest = facts.runs.maxByOrNull { it.run }?.setup?.get(adj.id) ?: adj.value
                        latest?.let { value ->
                            SetupItem(adj.id, adj.displayName,
                                formatNow(adj, value),
                                if (adj.min != null && adj.max != null)
                                    "${trimNum(adj.min)}-${trimNum(adj.max)} ${adj.unit}" else null,
                                "${trimNum(adj.step)} ${adj.unit}")
                        }
                    } ?: emptyList(),
                    changes = setupEntries.filter { it.kind == SetupLog.Kind.SETUP && it.run > 0 }
                        .map { "before run ${it.run}: ${it.id} -> ${it.value} ${it.unit}".trim() },
                    feedback = setupEntries.filter { it.kind == SetupLog.Kind.FEEDBACK }
                        .map { "run ${it.run}: ${it.value} ${it.id.removePrefix("balance_").replace('_', ' ')}" +
                            if (it.note.isNotBlank()) " (${it.note})" else "" },
                    facts = facts.facts.filter { it.id in keep }
                        .map { Fact(it.id, it.about, it.v) },
                    cands = cands.map {
                        Candidate(it.id, it.cat.name, it.where, it.adj, it.tip, it.change,
                            it.why, it.conf, it.facts)
                    },
                    missing = facts.missing
                )
            }

            val json = CarStore.json
            var includeContext = true
            var cands = candidates
            while (true) {
                val pack = packFor(cands, includeContext)
                if (estimateTokens(json.encodeToString(serializer(), pack)) <= tokenBudget ||
                    cands.isEmpty() && !includeContext) return pack
                if (includeContext) includeContext = false
                else cands = cands.dropLast(1)
                if (cands.isEmpty() && !includeContext) return packFor(emptyList(), false)
            }
        }

        private fun formatNow(adj: Adjustable, value: Double): String =
            if (adj.unit == "pos") "position ${trimNum(value)}" else "${trimNum(value)} ${adj.unit}"

        private fun trimNum(value: Double): String =
            if (value % 1.0 == 0.0) value.toInt().toString()
            else String.format(java.util.Locale.US, "%.1f", value)
    }
}

/** The model's reply. */
@Serializable
data class CoachOutput(val summary: String = "", val cards: List<OutputCard> = emptyList()) {
    @Serializable
    data class OutputCard(val c: String, val title: String = "", val body: String = "")
}
