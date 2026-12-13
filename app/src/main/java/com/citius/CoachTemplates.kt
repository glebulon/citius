package com.citius

/**
 * Template phrasing for every candidate kind, using the same `{F#}`
 * placeholders the model uses. Used on tier D, when the model is unavailable
 * or busy, and for any card that fails validation. They also serve as the
 * "expected meaning" in golden tests.
 */
object CoachTemplates {

    data class Rendered(val title: String, val body: String)

    fun render(candidate: CoachCandidate): Rendered {
        val facts = { i: Int -> candidate.facts.getOrNull(i)?.let { "{$it}" } ?: "" }
        val run = candidate.run?.let { "run $it" } ?: "your last run"
        val ref = candidate.refRun?.let { "run $it" } ?: "your best run"
        val where = candidate.where ?: ""
        return when (candidate.kind) {
            "brake_later" -> Rendered("Brake later in $where",
                "In $run you started slowing ${facts(1)} earlier than $ref. " +
                    "Use your $ref braking point and squeeze quickly to full braking.")
            "brake_later_harder" -> Rendered("Brake later and harder in $where",
                "In $run you started slowing ${facts(1)} earlier than $ref and braked less firmly. " +
                    "Brake at your $ref point and commit to full braking quickly.")
            "brake_harder" -> Rendered("Brake harder in $where",
                "Your peak braking in $run was short of $ref. Squeeze to full braking faster; " +
                    "the slowdown takes less time and you carry more speed in.")
            "coasting" -> Rendered("Cut the coast in $where",
                "You coasted ${facts(0)} between slowing and accelerating" +
                    (if (candidate.facts.size > 1) ", versus ${facts(1)} in $ref" else "") +
                    ". Roll onto the throttle as you come off the brake.")
            "throttle_earlier" -> Rendered("Back on the gas earlier in $where",
                "In $run you were back on the gas ${facts(1)} later than $ref. " +
                    "Start rolling into the throttle as soon as the car is stable.")
            "carry_speed" -> Rendered("Carry more speed in $where",
                "Your apex speed in $run was ${facts(1)} below $ref. " +
                    "Trust the grip: brake a touch less and keep the momentum.")
            "tighter_line" -> Rendered("Tighten the line in $where",
                "You drove a longer line than $ref in $where. A tighter path is free time.")
            "downshift" -> Rendered("Use a lower gear out of $where",
                "You exit ${facts(0)}. A lower gear keeps the engine in its power band; " +
                    "downshift before turn-in and hold it to the next braking zone.")
            "focus_area" -> Rendered("Focus on $where",
                "$where is your most inconsistent sector. Repeating the same line there " +
                    "is the biggest available gain.")
            "setup_change" -> Rendered("Try a setup change",
                (candidate.why?.let { "$it. " } ?: "") +
                    (candidate.change?.let { "Try $it." } ?: candidate.tip) +
                    " The next runs will show if it helped.")
            "check_hot_pressure" -> Rendered("Check hot tire pressures",
                "Grip is falling but no hot pressures are logged. " +
                    "Check them right after the next run and bleed toward your target window.")
            "revert_change" -> Rendered("Revert the last change",
                (candidate.change ?: candidate.tip) + ". " + (candidate.why ?: ""))
            else -> Rendered(candidate.tip.replaceFirstChar { it.uppercase() },
                candidate.why?.let { "$it. ${candidate.tip}." } ?: candidate.tip)
        }
    }
}
