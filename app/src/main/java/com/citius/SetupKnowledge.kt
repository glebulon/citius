package com.citius

import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Setup advice rules (plan section 7). Every candidate is one change, within
 * the adjustable's range, citing the evidence facts. The model cannot add
 * physics; it chooses among these table-backed candidates.
 */
object SetupKnowledge {

    private fun number(v: String): Double? =
        Regex("""^([+-]?[\d,]+(?:\.\d+)?)""").find(v.trim())
            ?.groupValues?.get(1)?.replace(",", "")?.toDoubleOrNull()

    fun evaluate(
        facts: CoachFactSet,
        entries: List<SetupLog.Entry>,
        profile: CarProfile,
        report: SectorReport
    ): List<CoachCandidate> {
        val out = mutableListOf<CoachCandidate>()
        val latest = facts.runs.maxByOrNull { it.run }?.run ?: return emptyList()
        val latestRun = facts.runs.firstOrNull { it.run == latest } ?: return emptyList()

        fun adjustable(id: String) = profile.adjustable(id)?.takeIf { it.enabled }
        fun tirePressure(axle: Axle) = adjustable("tire_pressure_" + axle.name.lowercase())

        // --- Hot pressure vs target window ---------------------------------
        for (axle in listOf(Axle.FRONT, Axle.REAR)) {
            val adj = tirePressure(axle) ?: continue
            val window = (if (axle == Axle.FRONT) profile.hotPressureFront else profile.hotPressureRear)
                ?: continue
            val hot = facts.runs.mapNotNull { r ->
                SetupLog.hotPressures(entries, r.run)
                    .firstOrNull { it.id == adj.id }?.number?.let { r.run to it }
            }.maxByOrNull { it.first } ?: continue
            val coldPsi = latestRun.setup[adj.id] ?: adj.value ?: continue
            val diff = hot.second - window.mid
            if (abs(diff) >= 1.0) {
                val steps = (diff / adj.step).roundToInt()
                if (steps != 0) {
                    val target = adj.clamped(coldPsi - steps * adj.step)
                    if (target != coldPsi) {
                        val direction = if (steps > 0) "down" else "up"
                        out += setup(adj, target, coldPsi,
                            tip = "hot pressure ${DisplayUnits.pressure(hot.second)} " +
                                (if (steps > 0) "above" else "below") +
                                " the ${DisplayUnits.pressure(window.min, 0)}-" +
                                DisplayUnits.pressure(window.max, 0) + " window",
                            why = "measured hot pressure vs target window",
                            conf = "high",
                            gainSeconds = 0.15)
                    }
                }
            }
        }

        // --- Grip envelope falls without logged hot pressure ---------------
        val gripFact = facts.facts.firstOrNull { it.kind == "grip_trend" }
        val gripDrop = gripFact?.let { number(it.v) }?.takeIf { it <= -4.0 }
        if (gripDrop != null) {
            val anyHot = entries.any { it.kind == SetupLog.Kind.HOT_PRESSURE }
            if (!anyHot) {
                val adj = tirePressure(Axle.FRONT) ?: tirePressure(Axle.REAR)
                if (adj != null) {
                    out += CoachCandidate("", CandidateCategory.SETUP, "check_hot_pressure",
                        tip = "check hot pressures; likely above target - bleed toward target",
                        conf = "low", adj = adj.id,
                        facts = listOf(gripFact!!.id),
                        why = "grip envelope fell ${gripFact!!.v} with no hot pressure logged",
                        gainSeconds = 0.1)
                }
            }
        }

        // --- Balance feedback: swaybar direction ---------------------------
        val recent = facts.runs.takeLast(2)
        val understeerCount = recent.count {
            it.balanceFeedback.any { (phase, v) -> v == "understeer" && phase != "entry" }
        }
        val oversteerCount = recent.count {
            it.balanceFeedback.any { (phase, v) -> v == "oversteer" && phase != "entry" }
        }
        val feedbackFact = facts.facts.firstOrNull { it.kind == "feedback_count" }
        if (understeerCount >= 2 || (understeerCount >= 1 && gripDrop != null)) {
            // Soften the front bar one step, or stiffen the rear; prefer the
            // one moved least in the right direction so far.
            swaybarCandidate(profile, facts, entries, softerFront = true)?.let {
                out += it.copy(facts = it.facts + listOfNotNull(feedbackFact?.id, gripFact?.id),
                    why = "mid-corner/exit understeer on $understeerCount of the last ${recent.size} runs")
            }
        } else if (oversteerCount >= 2) {
            swaybarCandidate(profile, facts, entries, softerFront = false)?.let {
                out += it.copy(facts = it.facts + listOfNotNull(feedbackFact?.id),
                    why = "mid-corner/exit oversteer on $oversteerCount of the last ${recent.size} runs")
            }
        }

        // --- Entry instability: brake bias forward -------------------------
        val entryOversteer = recent.count { it.balanceFeedback["entry"] == "oversteer" }
        if (entryOversteer >= 1) {
            adjustable("brake_bias")?.let { adj ->
                val current = latestRun.setup[adj.id] ?: adj.value
                if (current != null && adj.canMove(1)) {
                    out += setup(adj, current + adj.step, current,
                        tip = "entry instability; move brake bias forward, and first work on brake release",
                        why = "entry oversteer reported", conf = "low", gainSeconds = 0.05)
                }
            }
        }

        // --- Revert a change that hurt -------------------------------------
        val lastChange = entries.filter { it.kind == SetupLog.Kind.SETUP && it.run > 0 }
            .maxByOrNull { it.run }
        if (lastChange != null) {
            val adj = profile.adjustable(lastChange.id)
            if (adj != null) {
                val slow = slowSectors(report)
                val fast = (1..report.sectors.size).toSet() - slow
                if (slow.isNotEmpty() && fast.isNotEmpty()) {
                    val result = CoachFacts.evaluateExperiment(report, lastChange.run, adj.id, slow, fast)
                    if (result.verdict == ExperimentVerdict.HURT) {
                        val baseline = entries.filter {
                            it.kind == SetupLog.Kind.SETUP && it.id == adj.id && it.run < lastChange.run
                        }.maxByOrNull { it.run }?.number
                        val current = lastChange.number
                        if (baseline != null && current != null && baseline != current) {
                            out += CoachCandidate("", CandidateCategory.SETUP, "revert_change",
                                tip = "revert the ${adj.displayName} change; affected sectors got worse",
                                conf = "medium", adj = adj.id,
                                change = "${adj.displayName} back to " + formatChange(adj, current, baseline),
                                why = result.note, gainSeconds = abs(result.effectSeconds ?: 0.1))
                        }
                    }
                }
            }
        }
        return out
    }

    /** Slow corners for swaybar experiments: apex speed in the bottom half. */
    internal fun slowSectors(report: SectorReport): Set<Int> {
        val apexBySector = report.sectors.mapIndexed { i, _ ->
            val speeds = report.laps.mapNotNull { it.sectors.getOrNull(i)?.apexSpeedMps }
            (i + 1) to (if (speeds.isEmpty()) null else speeds.average())
        }.filter { it.second != null }
        if (apexBySector.size < 2) return emptySet()
        val median = apexBySector.map { it.second!! }.sorted()[apexBySector.size / 2]
        return apexBySector.filter { it.second!! <= median }.map { it.first }.toSet()
    }

    /**
     * The swaybar change for a balance direction: soften front / stiffen rear
     * for understeer, the opposite for oversteer. Prefers the adjustable that
     * has been moved least in the right direction; null when neither bar is
     * enabled or both are at the end of their range.
     */
    private fun swaybarCandidate(profile: CarProfile, facts: CoachFactSet,
                                 entries: List<SetupLog.Entry>, softerFront: Boolean): CoachCandidate? {
        val latest = facts.runs.maxByOrNull { it.run }?.run ?: return null
        val setup = facts.runs.firstOrNull { it.run == latest }?.setup ?: emptyMap()
        val front = profile.adjustable("swaybar_front")?.takeIf { it.enabled }
        val rear = profile.adjustable("swaybar_rear")?.takeIf { it.enabled }

        data class Option(val adj: Adjustable, val target: Double, val current: Double, val moved: Int)
        val options = mutableListOf<Option>()
        if (front != null) {
            val dir = if (softerFront) -1 else 1
            val current = setup[front.id] ?: front.value
            if (current != null && front.canMove(dir)) {
                options += Option(front, current + dir * front.step, current, 0)
            }
        }
        if (rear != null) {
            val dir = if (softerFront) 1 else -1
            val current = setup[rear.id] ?: rear.value
            if (current != null && rear.canMove(dir)) {
                options += Option(rear, current + dir * rear.step, current, 0)
            }
        }
        val best = options.firstOrNull() ?: return null
        val directionWord = when {
            best.adj.axle == Axle.FRONT && best.target < best.current -> "softer"
            best.adj.axle == Axle.FRONT -> "stiffer"
            best.target > best.current -> "stiffer"
            else -> "softer"
        }
        return setup(best.adj, best.target, best.current,
            tip = "${best.adj.displayName} one step $directionWord",
            why = "", conf = "medium", gainSeconds = 0.1)
    }

    private fun setup(adj: Adjustable, target: Double, current: Double, tip: String,
                      why: String, conf: String, gainSeconds: Double): CoachCandidate {
        return CoachCandidate("", CandidateCategory.SETUP, "setup_change",
            tip = tip, conf = conf, adj = adj.id,
            change = "${adj.displayName}: " + formatChange(adj, current, target),
            changeDirection = if (target < current) -1 else 1,
            why = why, deferred = adj.kind.timing == SetupTiming.BETWEEN_EVENTS,
            gainSeconds = gainSeconds)
    }

    /** "position 3 -> 2" for positions, "30 psi -> 26 psi" otherwise. */
    private fun formatChange(adj: Adjustable, current: Double, target: Double): String {
        fun number(value: Double) = if (value % 1.0 == 0.0) value.toInt().toString()
            else String.format(Locale.US, "%.1f", value)
        return if (adj.unit == "pos") "position ${number(current)} -> ${number(target)}"
            else "${number(current)} ${adj.unit} -> ${number(target)} ${adj.unit}"
    }
}
