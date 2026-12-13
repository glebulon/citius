package com.citius

import kotlinx.serialization.json.Json

/**
 * Validates model output against the pack. Every rule here exists because a
 * small model will eventually break it: invented numbers, invented parts,
 * sensor claims the car does not have. Rejected cards fall back to their
 * candidate's template text.
 */
object CoachValidator {
    private val lenient = Json { ignoreUnknownKeys = true; isLenient = true }

    /** Case-insensitive claims the data can never support. */
    private val banned = listOf("brake pressure", "steering angle", "guaranteed", "definitely")

    data class CardResult(
        val candidateId: String,
        val title: String,
        val body: String,
        val errors: List<String>
    ) {
        val valid get() = errors.isEmpty()
    }

    data class Result(
        val summary: String,
        val summaryErrors: List<String>,
        val cards: List<CardResult>,
        val fatalErrors: List<String>
    ) {
        val validCards get() = cards.filter { it.valid }
        val allErrors get() = fatalErrors + summaryErrors + cards.flatMap { c -> c.errors.map { "card ${c.candidateId}: $it" } }
        val hasUsableOutput get() = fatalErrors.isEmpty() && validCards.isNotEmpty()
    }

    /** Expands `{F#}` placeholders using the pack's fact values. */
    fun expand(text: String, pack: CoachPack): String =
        Regex("""\{F(\d+)\}""").replace(text) { m ->
            pack.facts.firstOrNull { it.id == "F${m.groupValues[1]}" }?.v ?: m.value
        }

    fun placeholderIds(text: String): List<String> =
        Regex("""\{(F\d+)\}""").findAll(text).map { it.groupValues[1] }.toList()

    fun validate(raw: String, pack: CoachPack, maxCards: Int): Result {
        // Trim everything outside the first { and last } before decoding.
        val start = raw.indexOf('{')
        val end = raw.lastIndexOf('}')
        if (start < 0 || end <= start) {
            return Result("", emptyList(), emptyList(), listOf("reply contains no JSON object"))
        }
        val output = try {
            lenient.decodeFromString(CoachOutput.serializer(), raw.substring(start, end + 1))
        } catch (e: Exception) {
            return Result("", emptyList(), emptyList(),
                listOf("reply is not valid coach JSON: ${e.message?.take(80)}"))
        }
        val fatal = mutableListOf<String>()
        if (output.cards.isEmpty()) fatal += "no cards"
        if (output.cards.size > maxCards) fatal += "${output.cards.size} cards exceeds maxCards $maxCards"

        val summaryErrors = mutableListOf<String>()
        val expandedSummary = expand(output.summary, pack)
        if (expandedSummary.length > 200) summaryErrors += "summary over 200 characters"
        summaryErrors += numberErrors(expandedSummary, pack, null, "summary")
        summaryErrors += bannedErrors(expandedSummary)

        val used = mutableSetOf<String>()
        val cards = output.cards.map { card ->
            val errors = mutableListOf<String>()
            val candidate = pack.cands.firstOrNull { it.id == card.c }
            if (candidate == null) errors += "no such candidate"
            if (!used.add(card.c)) errors += "candidate used more than once"
            val title = expand(card.title, pack)
            val body = expand(card.body, pack)
            if (title.length > 60) errors += "title over 60 characters"
            if (body.length > 320) errors += "body over 320 characters"
            if (body.isBlank()) errors += "empty body"
            // Placeholders must reference only facts listed on the candidate.
            if (candidate != null) {
                for (fid in placeholderIds(card.body) + placeholderIds(card.title)) {
                    if (fid !in candidate.facts) errors += "placeholder {$fid} is not in the candidate's facts"
                }
                errors += numberErrors(body, pack, candidate, "body")
                errors += numberErrors(title, pack, candidate, "title")
                // SETUP cards must not name any other adjustable.
                if (candidate.cat == "SETUP") {
                    val others = pack.setup_now.filter { it.id != candidate.adj }
                    for (other in others) {
                        if (body.contains(other.part, ignoreCase = true)) {
                            errors += "names another adjustable (${other.part})"
                        }
                    }
                }
            }
            errors += bannedErrors(body)
            errors += bannedErrors(title)
            CardResult(card.c, title, body, errors.distinct())
        }
        return Result(expandedSummary, summaryErrors.distinct(), cards, fatal)
    }

    /**
     * The number rule: after expansion, every number in [text] must appear
     * verbatim in the candidate's own text or its facts (about or v), or be
     * a run/lap/sector number present in the pack.
     */
    internal fun numberErrors(text: String, pack: CoachPack,
                              candidate: CoachPack.Candidate?, field: String): List<String> {
        val corpus = buildString {
            if (candidate != null) {
                append(' ').append(candidate.tip ?: "")
                append(' ').append(candidate.change ?: "")
                append(' ').append(candidate.why ?: "")
                append(' ').append(candidate.where ?: "")
                for (fid in candidate.facts) {
                    val f = pack.facts.firstOrNull { it.id == fid }
                    if (f != null) append(' ').append(f.about).append(' ').append(f.v)
                }
            } else {
                // Summary may use any fact.
                for (f in pack.facts) append(' ').append(f.about).append(' ').append(f.v)
            }
        }
        // Numbers allowed as run/lap/sector references.
        val refs = mutableSetOf<String>()
        for (f in pack.facts) {
            Regex("""(?:run|lap|sector)\s+(\d+)""").findAll(f.about).forEach { refs += it.groupValues[1] }
        }
        pack.session.best?.let {
            Regex("""(\d+)""").find(it)?.groupValues?.get(1)?.let { n -> refs += n }
        }
        val errors = mutableListOf<String>()
        // Ordinal gear words like "2nd" must appear as written.
        for (m in Regex("""\d+(?:st|nd|rd|th)\b""").findAll(text)) {
            if (!corpus.contains(m.value)) errors += "gear word \"${m.value}\" is not in its facts"
        }
        val stripped = Regex("""\d+(?:st|nd|rd|th)\b""").replace(text, " ")
        for (m in Regex("""\d[\d,]*(?:\.\d+)?""").findAll(stripped)) {
            val number = m.value
            if (number in refs) continue
            val boundary = Regex("""(?<![\d.,])""" + Regex.escape(number) + """(?![\d.,])""")
            if (boundary.containsMatchIn(corpus)) continue
            errors += "number $number is not in its facts"
        }
        return errors.map { "$field: $it" }.distinct()
    }

    private fun bannedErrors(text: String): List<String> =
        banned.filter { text.contains(it, ignoreCase = true) }.map { "banned claim \"$it\"" }
}
