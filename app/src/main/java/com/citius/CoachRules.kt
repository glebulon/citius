package com.citius

/**
 * Driving advice catalog. Each rule keys off typed facts from the fact
 * engine; if the required channels are absent the facts don't exist and the
 * rule simply produces nothing. Thresholds are documented in
 * docs/ai-race-coach-plan.md section 4.
 */
object CoachRules {

    /** Parses the leading signed number of a formatted fact value like "+0.41 s". */
    private fun number(v: String): Double? =
        Regex("""^([+-]?[\d,]+(?:\.\d+)?)""").find(v.trim())
            ?.groupValues?.get(1)?.replace(",", "")?.toDoubleOrNull()

    /**
     * Evaluates the driving rules for the latest run against the reference
     * runs. Setup candidates come from [SetupKnowledge]; ranking and IDs are
     * assigned by [Coach.rank].
     */
    fun evaluate(facts: CoachFactSet): List<CoachCandidate> {
        val latest = facts.runs.maxByOrNull { it.run }?.run ?: return emptyList()
        if (facts.bestRun == null || latest == facts.bestRun && facts.runs.size < 2) return emptyList()
        val out = mutableListOf<CoachCandidate>()
        val id = facts.facts.associateBy { it.id }

        fun fact(kind: String, run: Int, sector: Int) = facts.facts.firstOrNull {
            it.kind == kind && it.run == run && it.sector == sector
        }
        // Group sector-time facts of the latest run by sector.
        val sectors = facts.facts.filter {
            it.kind == "sector_time" && it.run == latest
        }.mapNotNull { it.sector }.distinct()

        for (sector in sectors) {
            val timeFact = fact("sector_time", latest, sector) ?: continue
            val refRun = timeFact.refRun ?: continue
            val stake = number(timeFact.v)?.let { kotlin.math.abs(it) } ?: 0.0
            val where = "sector $sector"

            val decelEarlier = fact("decel_earlier", latest, sector)
            val entrySpeed = fact("entry_speed", latest, sector)
            val peakDecel = fact("peak_decel", latest, sector)
            if (decelEarlier != null) {
                val entrySimilar = entrySpeed == null ||
                    (number(entrySpeed.v)?.let { kotlin.math.abs(it) } ?: 99.0) <= 2.0
                val brakingLess = peakDecel == null || (number(peakDecel.v) ?: 0.0) <= 0.0
                if (entrySimilar && brakingLess) {
                    val harder = peakDecel != null && (number(peakDecel.v) ?: 0.0) <= -0.10
                    out += CoachCandidate("", CandidateCategory.DRIVING,
                        if (harder) "brake_later_harder" else "brake_later",
                        tip = if (harder) "brake later and harder" else "brake later",
                        where = where, sector = sector, run = latest, refRun = refRun,
                        conf = if (harder) "high" else "medium",
                        facts = listOfNotNull(timeFact.id, decelEarlier.id, entrySpeed?.id, peakDecel?.id),
                        gainSeconds = stake)
                }
            } else if (peakDecel != null && (number(peakDecel.v) ?: 0.0) <= -0.10) {
                out += CoachCandidate("", CandidateCategory.DRIVING, "brake_harder",
                    tip = "brake harder and shorter", where = where, sector = sector,
                    run = latest, refRun = refRun, conf = "medium",
                    facts = listOfNotNull(timeFact.id, peakDecel.id),
                    gainSeconds = stake * 0.5)
            }

            val coasting = fact("coasting", latest, sector)
            if (coasting != null && (number(coasting.v) ?: 0.0) >= 0.4) {
                val refCoasting = facts.facts.firstOrNull {
                    it.kind == "coasting" && it.sector == sector && it.about.contains("run $refRun ")
                }
                out += CoachCandidate("", CandidateCategory.DRIVING, "coasting",
                    tip = "cut the coast: go from slowing straight to accelerating",
                    where = where, sector = sector, run = latest, refRun = refRun,
                    conf = "medium",
                    facts = listOfNotNull(coasting.id, refCoasting?.id),
                    gainSeconds = (number(coasting.v) ?: 0.0) * 0.5)
            }

            val pickupLater = fact("pickup_later", latest, sector)
            if (pickupLater != null) {
                out += CoachCandidate("", CandidateCategory.DRIVING, "throttle_earlier",
                    tip = "get back on the gas earlier", where = where, sector = sector,
                    run = latest, refRun = refRun, conf = "medium",
                    facts = listOfNotNull(timeFact.id, pickupLater.id),
                    gainSeconds = stake * 0.6)
            }

            val apex = fact("apex_speed", latest, sector)
            if (apex != null && (number(apex.v) ?: 0.0) <= -1.5) {
                out += CoachCandidate("", CandidateCategory.DRIVING, "carry_speed",
                    tip = "carry more minimum speed through the apex", where = where,
                    sector = sector, run = latest, refRun = refRun, conf = "medium",
                    facts = listOfNotNull(timeFact.id, apex.id),
                    gainSeconds = stake * 0.5)
            }

            val distance = fact("driven_distance", latest, sector)
            if (distance != null) {
                out += CoachCandidate("", CandidateCategory.DRIVING, "tighter_line",
                    tip = "tighten the line; the long way round costs distance",
                    where = where, sector = sector, run = latest, refRun = refRun, conf = "low",
                    facts = listOfNotNull(timeFact.id, distance.id),
                    gainSeconds = stake * 0.3)
            }

            // Shifting: exit rpm below the power band with a lower gear available.
            val exitGear = facts.facts.firstOrNull {
                it.kind == "gear_exit_rpm" && it.run == latest && it.sector == sector
            }
            if (exitGear != null) {
                val lower = facts.facts.firstOrNull {
                    it.kind == "gear_lower_rpm" && it.sector == sector && it.run == latest
                }
                if (lower != null) {
                    out += CoachCandidate("", CandidateCategory.SHIFTING, "downshift",
                        tip = "downshift before the corner and hold the lower gear",
                        where = "$where exit", sector = sector, run = latest, refRun = refRun,
                        conf = if (exitGear.confidence >= 0.9) "medium" else "low",
                        facts = listOfNotNull(exitGear.id, lower.id),
                        gainSeconds = stake * 0.5)
                }
            }
        }

        // Focus area: the sector with the highest time spread across runs.
        val consistency = facts.facts.filter { it.kind == "consistency" }
            .maxByOrNull { number(it.v) ?: 0.0 }
        if (consistency != null && (number(consistency.v) ?: 0.0) >= 0.3) {
            out += CoachCandidate("", CandidateCategory.FOCUS, "focus_area",
                tip = "most inconsistent sector: biggest gains from repetition",
                where = "sector ${consistency.sector}", sector = consistency.sector,
                conf = "low", facts = listOf(consistency.id),
                gainSeconds = number(consistency.v) ?: 0.0)
        }
        return out
    }
}
