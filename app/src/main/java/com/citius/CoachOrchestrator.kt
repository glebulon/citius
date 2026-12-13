package com.citius

import java.security.MessageDigest
import kotlinx.serialization.Serializable

/**
 * Report generation orchestration: build the pack, prompt the model, validate,
 * retry once on errors, and fall back to template text per failed card.
 * Fully JVM-testable with a fake CoachModel.
 */
object CoachOrchestrator {

    @Serializable
    data class ReportCard(
        val candidateId: String, val cat: String, val title: String, val body: String,
        val fallback: Boolean = false, val adj: String? = null, val change: String? = null
    )

    @Serializable
    data class Report(
        val version: Int = 1,
        val promptVersion: String,
        val tier: String,
        val generatedMs: Long,
        val runsIncluded: Int,
        val signature: String,
        val summary: String,
        val cards: List<ReportCard>,
        /** The model's last raw reply, when a model ran — kept for debugging/copying. */
        val modelRaw: String? = null
    )

    data class Input(
        val facts: CoachFactSet,
        val candidates: List<CoachCandidate>,
        val profile: CarProfile?,
        val setupEntries: List<SetupLog.Entry>,
        val tier: Tier,
        val sessionType: String
    )

    /** Stable signature of everything that shapes the report; the cache key. */
    fun signature(input: Input): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val material = buildString {
            append(input.facts.runs.map { it.run }.joinToString(","))
            input.facts.facts.forEach { f ->
                append('|').append(f.kind).append(f.about).append(f.v)
            }
            input.candidates.forEach { c ->
                append('#').append(c.id).append(c.tip).append(c.change).append(c.facts.joinToString(","))
            }
            append('@').append(input.tier).append(';').append(CoachPrompts.REPORT_VERSION)
        }
        digest.update(material.toByteArray(Charsets.UTF_8))
        return digest.digest().joinToString("") { "%02x".format(it) }.take(16)
    }

    fun buildPack(input: Input): CoachPack {
        val settings = TierSelector.settings(input.tier)
        return CoachPack.build(
            facts = input.facts,
            candidates = input.candidates,
            profile = input.profile,
            sessionType = input.sessionType,
            setupEntries = input.setupEntries,
            tokenBudget = settings.packTokenBudget
        )
    }

    private fun packJson(pack: CoachPack): String =
        CarStore.json.encodeToString(CoachPack.serializer(), pack)

    /**
     * The exact system+user prompt a report generation would send to the
     * model, reproducible without the model — for copying into a frontier
     * model to compare output quality.
     */
    fun promptText(input: Input): String {
        val settings = TierSelector.settings(input.tier)
        val pack = buildPack(input)
        val qwen = input.tier == Tier.C
        return "=== SYSTEM ===\n" + CoachPrompts.reportSystem(settings.maxCards) +
            "\n\n=== USER ===\n" + CoachPrompts.reportUser(packJson(pack), qwen)
    }

    /** Renders a candidate's template with placeholders expanded against the pack. */
    private fun templateCard(c: CoachCandidate, pack: CoachPack): ReportCard {
        val r = CoachTemplates.render(c)
        return ReportCard(c.id, c.cat.name, CoachValidator.expand(r.title, pack),
            CoachValidator.expand(r.body, pack), fallback = true, adj = c.adj, change = c.change)
    }

    /**
     * Generates a report. The model gets one retry with the validation errors;
     * any card that still fails uses its template text. Model absence or a
     * fatal failure yields the full template report.
     */
    suspend fun generate(input: Input, model: CoachModel?): Report {
        val settings = TierSelector.settings(input.tier)
        val maxCards = settings.maxCards
        val pack = buildPack(input)
        val sig = signature(input)
        val fallbackSummary = TemplateCoachModel(maxCards).summary(input.facts, input.candidates)

        fun report(cards: List<ReportCard>, summary: String, modelRaw: String? = null) = Report(
            promptVersion = CoachPrompts.REPORT_VERSION,
            tier = input.tier.name,
            generatedMs = System.currentTimeMillis(),
            runsIncluded = input.facts.runs.size,
            signature = sig,
            summary = summary,
            cards = cards.take(maxCards),
            modelRaw = modelRaw
        )

        fun allTemplateReport(): Report {
            val cards = input.candidates.take(maxCards).map { templateCard(it, pack) }
            return report(cards, fallbackSummary)
        }

        fun finish(validated: CoachValidator.Result, modelRaw: String? = null): Report {
            val cards = mutableListOf<ReportCard>()
            for (card in validated.cards) {
                val source = input.candidates.firstOrNull { it.id == card.candidateId } ?: continue
                if (card.valid) {
                    cards += ReportCard(card.candidateId, source.cat.name, card.title, card.body,
                        adj = source.adj, change = source.change)
                } else {
                    cards += templateCard(source, pack)
                }
            }
            // Fill remaining slots with the highest-ranked unused candidates.
            val used = cards.map { it.candidateId }.toSet()
            cards += input.candidates.filter { it.id !in used }
                .take((maxCards - cards.size).coerceAtLeast(0))
                .map { templateCard(it, pack) }
            val summary = if (validated.summaryErrors.isEmpty() && validated.summary.isNotBlank())
                validated.summary else fallbackSummary
            return report(cards, summary, modelRaw)
        }

        if (model == null || model.availability.isNotEmpty() || !input.tier.hasModel) {
            return allTemplateReport()
        }

        val json = packJson(pack)
        val system = CoachPrompts.reportSystem(maxCards)
        val qwen = input.tier == Tier.C
        val temperature = 0.4
        return try {
            var raw = model.generate(system, CoachPrompts.reportUser(json, qwen),
                temperature, settings.maxOutputTokensReport)
            var validated = CoachValidator.validate(raw, pack, maxCards)
            if (!validated.hasUsableOutput || validated.allErrors.isNotEmpty()) {
                val retry = CoachPrompts.retryMessage(validated.allErrors) +
                    "\n\nThe data again:\n" + json
                raw = model.generate(system, retry, temperature, settings.maxOutputTokensReport)
                validated = CoachValidator.validate(raw, pack, maxCards)
            }
            if (!validated.hasUsableOutput) allTemplateReport() else finish(validated, raw)
        } catch (e: Exception) {
            allTemplateReport()
        }
    }
}
