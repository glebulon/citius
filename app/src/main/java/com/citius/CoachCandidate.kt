package com.citius

enum class CandidateCategory { DRIVING, SHIFTING, SETUP, FOCUS }

/**
 * One coaching tip the rules engine detected, citing the fact IDs it stands
 * on. The model can only pick, order, and phrase these — never invent them.
 * [gainSeconds] is the deterministic ranking signal (sector time at stake).
 */
data class CoachCandidate(
    val id: String,
    val cat: CandidateCategory,
    /** Rule kind, e.g. "brake_later"; selects the template. */
    val kind: String,
    val tip: String,
    val where: String? = null,
    val sector: Int? = null,
    val run: Int? = null,
    val refRun: Int? = null,
    val conf: String = "medium",
    val facts: List<String> = emptyList(),
    /** SETUP only: adjustable id, exact change, and the evidence summary. */
    val adj: String? = null,
    val change: String? = null,
    val changeDirection: Int = 0,
    val why: String? = null,
    /** BETWEEN_EVENTS adjustables defer advice to after the event. */
    val deferred: Boolean = false,
    val gainSeconds: Double = 0.0
) {
    /** The structured change line always rendered under a setup card. */
    val structuredChange: String? get() = change
}

object Coach {
    private val confRank = mapOf("high" to 3, "medium" to 2, "low" to 1)

    /**
     * Orders candidates by confidence then estimated gain, assigns stable
     * IDs (C1..Cn), and caps the list at [max].
     */
    fun rank(candidates: List<CoachCandidate>, max: Int = 12): List<CoachCandidate> =
        candidates.sortedWith(
            compareByDescending<CoachCandidate> { confRank[it.conf] ?: 0 }
                .thenByDescending { it.gainSeconds }
        ).take(max).mapIndexed { i, c -> c.copy(id = "C${i + 1}") }
}
