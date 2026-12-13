package com.citius

import java.util.Locale
import kotlin.math.abs
import kotlin.math.ceil

enum class FactTopic { TIME, BRAKE, THROTTLE, GEAR, GRIP, CONSISTENCY, CONDITIONS, SETUP, FEEDBACK, POWER }

/**
 * One typed fact with a stable ID. [v] is preformatted in display units
 * (mph, psi, ft, g, F) so neither the model nor the validator ever converts.
 */
data class CoachFact(
    val id: String,
    val topic: FactTopic,
    /** Machine-readable fact type for rule matching (e.g. "decel_shift"). */
    val kind: String,
    val about: String,
    val v: String,
    val run: Int? = null,
    val refRun: Int? = null,
    val sector: Int? = null,
    val confidence: Double = 1.0
)

/** Per-run measurements the cross-run comparison needs. */
data class RunFacts(
    val run: Int,
    val totalSeconds: Double?,
    val gripLateralG: Double?,
    val gripCombinedG: Double?,
    /** Mean longitudinal acceleration (m/s2) at full pedal in the 20-40 mph band. */
    val straightAccelMps2: Double?,
    val intakeAirC: Double?,
    val ambientC: Double?,
    val balanceFeedback: Map<String, String>,
    val gripFeedback: String?,
    val annotations: List<String>,
    val setup: Map<String, Double>
)

enum class Attribution { DRIVER, CAR, ENVIRONMENT, UNKNOWN }

data class RunComparison(
    val run: Int,
    val previous: Int,
    val timeDeltaSeconds: Double?,
    val attribution: Attribution,
    val note: String
)

enum class ExperimentVerdict { HELPED, HURT, INCONCLUSIVE }

data class ExperimentResult(
    val changeRun: Int,
    val adjustableId: String,
    val verdict: ExperimentVerdict,
    /** Difference-in-differences effect in seconds (negative = faster in affected sectors). */
    val effectSeconds: Double?,
    val note: String
)

data class CoachFactSet(
    val facts: List<CoachFact>,
    val runs: List<RunFacts>,
    val comparisons: List<RunComparison>,
    val bestRun: Int?,
    val missing: List<String>,
    val gearModel: GearModel?
) {
    fun fact(id: String) = facts.firstOrNull { it.id == id }
    fun factsFor(run: Int?, sector: Int?) = facts.filter {
        (run == null || it.run == run) && (sector == null || it.sector == sector)
    }
}

/**
 * Cross-run fact engine. Compares every run against the session-best run in
 * each sector, summarizes grip/power/conditions trends, attributes changes,
 * and evaluates setup experiments. Everything is computed from stored
 * samples; when channels are missing the fact is missing, never estimated.
 */
object CoachFacts {

    fun build(
        report: SectorReport,
        laps: List<TelemetryLap>,
        setupEntries: List<SetupLog.Entry> = emptyList(),
        profile: CarProfile? = null
    ): CoachFactSet {
        val gearModel = profile?.let { GearModel.fromProfile(it) }
            ?: GearModel.learn(laps.flatMap { it.samples })
        val ordered = report.laps.mapIndexed { i, result ->
            val lap = laps.firstOrNull { it.id == result.lapId }
            val run = runNumber(result.label, i)
            Triple(run, result, lap)
        }.sortedBy { it.first }
        val runs = ordered.map { (run, result, lap) -> runFacts(run, result, lap, setupEntries) }
        val best = runs.filter { it.totalSeconds != null }
            .minByOrNull { it.totalSeconds!! }?.run

        val facts = mutableListOf<CoachFact>()
        var next = 1
        fun emit(topic: FactTopic, kind: String, about: String, v: String, run: Int? = null,
                 refRun: Int? = null, sector: Int? = null, confidence: Double = 1.0) {
            facts += CoachFact("F${next++}", topic, kind, about, v, run, refRun, sector, confidence)
        }

        if (best != null) {
            // Run-level time facts.
            for (r in runs) {
                if (r.run == best || r.totalSeconds == null) continue
                val bestTotal = runs.first { it.run == best }.totalSeconds!!
                emit(FactTopic.TIME, "total_time", "run ${r.run} total time vs run $best (best)",
                    signed(r.totalSeconds - bestTotal, "s"), run = r.run, refRun = best)
            }
            // Per-sector comparisons against the best run in that sector.
            val sectorCount = report.sectors.size
            val bestResult = ordered.firstOrNull { it.first == best }?.second
            if (bestResult != null) for (s in 0 until sectorCount) {
                val bestMetrics = ordered.mapNotNull { (run, result, _) ->
                    result.sectors.getOrNull(s)?.timeSeconds?.let { run to it }
                }
                if (bestMetrics.size < 2) continue
                val (bestSectorRun, bestSectorTime) = bestMetrics.minByOrNull { it.second }!!
                for ((run, result, _) in ordered) {
                    if (run == bestSectorRun) continue
                    val m = result.sectors.getOrNull(s) ?: continue
                    val ref = ordered.firstOrNull { it.first == bestSectorRun }?.second
                        ?.sectors?.getOrNull(s) ?: continue
                    val t = m.timeSeconds ?: continue
                    val delta = t - bestSectorTime
                    if (abs(delta) < 0.05) continue
                    emit(FactTopic.TIME, "sector_time", "run $run sector ${s + 1} time vs run $bestSectorRun",
                        signed(delta, "s"), run, bestSectorRun, s + 1)
                    compareInputs(emit = { topic, kind, about, v ->
                        emit(topic, kind, about, v, run, bestSectorRun, s + 1)
                    }, run, bestSectorRun, s + 1, m, ref)
                }
            }
        }

        // Grip envelope trends: recent half of runs vs the earlier half.
        val gripRuns = runs.filter { it.gripLateralG != null }
        if (gripRuns.size >= 4) {
            val half = gripRuns.size / 2
            val early = gripRuns.take(half).map { it.gripLateralG!! }.average()
            val late = gripRuns.drop(gripRuns.size - half).map { it.gripLateralG!! }.average()
            val change = (late - early) / early * 100
            if (abs(change) >= 2.0) {
                emit(FactTopic.GRIP, "grip_trend",
                    "peak lateral grip, runs ${gripRuns.drop(gripRuns.size - half).first().run}-" +
                        "${gripRuns.last().run} vs runs ${gripRuns.first().run}-${gripRuns[half - 1].run}",
                    String.format(Locale.US, "%+.0f%%", change), confidence = 0.8)
            }
        }

        // Conditions drift.
        val temps = runs.filter { it.intakeAirC != null }
        if (temps.size >= 2) {
            val delta = temps.last().intakeAirC!! - temps.first().intakeAirC!!
            if (abs(delta) >= 3.0) {
                emit(FactTopic.CONDITIONS, "conditions_temp",
                    "intake air temperature run ${temps.last().run} vs run ${temps.first().run}",
                    signed(DisplayUnits.tempF(delta) - 32 * 0.0, "\u00B0F", deltaF = true, celsiusDelta = delta),
                    confidence = 0.9)
            }
        }

        // Balance feedback count.
        val recent = runs.takeLast(2)
        val recentUndersteer = recent.count { it.balanceFeedback.values.any { v -> v == "understeer" } }
        if (recentUndersteer > 0) {
            emit(FactTopic.FEEDBACK, "feedback_count", "recent runs with understeer feedback",
                "$recentUndersteer of the last ${recent.size}", confidence = 1.0)
        }
        val recentOversteer = recent.count { it.balanceFeedback.values.any { v -> v == "oversteer" } }
        if (recentOversteer > 0) {
            emit(FactTopic.FEEDBACK, "feedback_count", "recent runs with oversteer feedback",
                "$recentOversteer of the last ${recent.size}", confidence = 1.0)
        }

        // Gear facts at sector exits where rpm is low.
        if (gearModel != null && profile?.powerbandFloorRpm != null) {
            for ((run, result, lap) in ordered) {
                if (lap == null) continue
                for ((si, sector) in report.sectors.withIndex()) {
                    val m = result.sectors.getOrNull(si) ?: continue
                    val exitSpeed = m.exitSpeedMps ?: continue
                    val exitSample = exitSample(lap, m, sector) ?: continue
                    val rpm = exitSample.rpm ?: continue
                    if (rpm >= profile.powerbandFloorRpm) continue
                    val gear = gearModel.gearAt(rpm, exitSpeed) ?: continue
                    if (gear <= 1) continue
                    emit(FactTopic.GEAR, "gear_exit_rpm", "run $run sector ${si + 1} exit: gear and rpm",
                        "${gear}${ordinal(gear)} at ${formatRpm(rpm)} rpm", run, sector = si + 1,
                        confidence = gearModel.confidence)
                    val lowerRpm = gearModel.rpmInGear(gear - 1, exitSpeed)
                    if (lowerRpm != null && profile.redlineRpm != null && lowerRpm < profile.redlineRpm) {
                        emit(FactTopic.GEAR, "gear_lower_rpm", "rpm in ${gear - 1}${ordinal(gear - 1)} gear at the same speed",
                            "${formatRpm(lowerRpm)} rpm", run, sector = si + 1,
                            confidence = gearModel.confidence)
                    }
                }
            }
        }

        // Consistency: sector time spread across runs.
        for ((si, _) in report.sectors.withIndex()) {
            val times = ordered.mapNotNull { it.second.sectors.getOrNull(si)?.timeSeconds }
            if (times.size < 3) continue
            val mean = times.average()
            val stdev = kotlin.math.sqrt(times.map { (it - mean) * (it - mean) }.average())
            if (stdev >= 0.15) {
                emit(FactTopic.CONSISTENCY, "consistency", "sector ${si + 1} time spread across runs",
                    String.format(Locale.US, "%.2f s", stdev), sector = si + 1, confidence = 0.9)
            }
        }

        val missing = mutableListOf<String>()
        if (laps.flatMap { it.samples }.none { it.pedalPercent != null })
            missing += "No accelerator pedal data: throttle timing is judged from GPS acceleration."
        if (laps.flatMap { it.samples }.none { it.rpm != null })
            missing += "No RPM data: connect OBD with RPM to enable shifting advice."

        return CoachFactSet(facts, runs, comparisons(runs), best, missing, gearModel)
    }

    /** Attributes the change between consecutive runs. */
    fun comparisons(runs: List<RunFacts>): List<RunComparison> {
        val out = mutableListOf<RunComparison>()
        for (i in 1 until runs.size) {
            val prev = runs[i - 1]
            val run = runs[i]
            val delta = if (run.totalSeconds != null && prev.totalSeconds != null)
                run.totalSeconds - prev.totalSeconds else null
            out += RunComparison(run.run, prev.run, delta,
                attribute(prev, run), attributionNote(prev, run))
        }
        return out
    }

    private fun attribute(prev: RunFacts, run: RunFacts): Attribution {
        if (run.annotations.isNotEmpty()) return Attribution.ENVIRONMENT
        // Temperature up + power down: environment.
        val tempDelta = if (run.intakeAirC != null && prev.intakeAirC != null)
            run.intakeAirC - prev.intakeAirC else 0.0
        val accelDrop = if (run.straightAccelMps2 != null && prev.straightAccelMps2 != null &&
            prev.straightAccelMps2 > 0.5)
            (prev.straightAccelMps2 - run.straightAccelMps2) / prev.straightAccelMps2 else 0.0
        if (tempDelta >= 5.0 && accelDrop >= 0.03) return Attribution.ENVIRONMENT
        // Grip moved without a temperature explanation: car/tires.
        if (run.gripLateralG != null && prev.gripLateralG != null) {
            val gripChange = (run.gripLateralG - prev.gripLateralG) / prev.gripLateralG
            if (abs(gripChange) >= 0.02) {
                if (run.setup != prev.setup) return Attribution.CAR
                return if (gripChange < 0) Attribution.CAR else Attribution.UNKNOWN
            }
        }
        // Setup changed but grip did not: still a car-side experiment in progress.
        if (run.setup != prev.setup) return Attribution.CAR
        if (run.totalSeconds != null && prev.totalSeconds != null) return Attribution.DRIVER
        return Attribution.UNKNOWN
    }

    private fun attributionNote(prev: RunFacts, run: RunFacts): String {
        val notes = mutableListOf<String>()
        if (run.annotations.isNotEmpty()) notes += "annotations: ${run.annotations.joinToString()}"
        if (run.setup != prev.setup) {
            val changed = run.setup.keys.union(prev.setup.keys)
                .filter { run.setup[it] != prev.setup[it] }
            if (changed.isNotEmpty()) notes += "setup changed: ${changed.joinToString()}"
        }
        if (run.intakeAirC != null && prev.intakeAirC != null) {
            val d = run.intakeAirC - prev.intakeAirC
            if (abs(d) >= 3.0) notes += String.format(Locale.US, "intake air %+.1f C", d)
        }
        return notes.joinToString("; ")
    }

    /**
     * Difference-in-differences for a setup change made before [changeRun]:
     * the time change in [affectedSectors] minus the change in
     * [unaffectedSectors], before vs after. Inconclusive with fewer than two
     * runs on either side or an effect below 0.05 s.
     */
    fun evaluateExperiment(
        report: SectorReport,
        changeRun: Int,
        adjustableId: String,
        affectedSectors: Set<Int>,
        unaffectedSectors: Set<Int>
    ): ExperimentResult {
        val ordered = report.laps.mapIndexed { i, r -> runNumber(r.label, i) to r }.sortedBy { it.first }
        val before = ordered.filter { it.first < changeRun }
        val after = ordered.filter { it.first >= changeRun }
        if (before.size < 2 || after.size < 2) {
            return ExperimentResult(changeRun, adjustableId, ExperimentVerdict.INCONCLUSIVE, null,
                "fewer than 2 runs on one side of the change")
        }
        fun meanDelta(laps: List<Pair<Int, LapSectorResult>>, sectors: Set<Int>): Double? {
            val times = sectors.mapNotNull { s ->
                laps.mapNotNull { it.second.sectors.getOrNull(s - 1)?.timeSeconds }.average()
                    .takeIf { laps.count { l -> l.second.sectors.getOrNull(s - 1)?.timeSeconds != null } >= 2 }
            }
            return if (times.isEmpty()) null else times.sum()
        }
        val affectedBefore = meanDelta(before, affectedSectors)
        val affectedAfter = meanDelta(after, affectedSectors)
        val neutralBefore = meanDelta(before, unaffectedSectors)
        val neutralAfter = meanDelta(after, unaffectedSectors)
        if (affectedBefore == null || affectedAfter == null || neutralBefore == null || neutralAfter == null) {
            return ExperimentResult(changeRun, adjustableId, ExperimentVerdict.INCONCLUSIVE, null,
                "not enough sector coverage")
        }
        val effect = (affectedAfter - affectedBefore) - (neutralAfter - neutralBefore)
        return when {
            effect <= -0.05 -> ExperimentResult(changeRun, adjustableId, ExperimentVerdict.HELPED, effect,
                String.format(Locale.US, "affected sectors improved %.2f s beyond the learning curve", -effect))
            effect >= 0.05 -> ExperimentResult(changeRun, adjustableId, ExperimentVerdict.HURT, effect,
                String.format(Locale.US, "affected sectors lost %.2f s beyond the learning curve", effect))
            else -> ExperimentResult(changeRun, adjustableId, ExperimentVerdict.INCONCLUSIVE, effect,
                "effect too small to call")
        }
    }

    private fun runFacts(run: Int, result: LapSectorResult, lap: TelemetryLap?,
                         setupEntries: List<SetupLog.Entry>): RunFacts {
        val samples = lap?.samples ?: emptyList()
        val latValues = samples.mapNotNull { it.lateralG?.let(::abs) }.filter { it >= 0.4 }.sorted()
        val combined = samples.filter { it.lateralG != null && it.longitudinalG != null }
            .map { kotlin.math.hypot(it.lateralG!!, it.longitudinalG!!) }
            .filter { it >= 0.4 }.sorted()
        val straight = run {
            var total = 0.0
            var weight = 0.0
            for (i in 1 until samples.size) {
                val a = samples[i - 1]
                val b = samples[i]
                val speed = b.speedMps ?: continue
                val lat = b.lateralG ?: continue
                val long = b.longitudinalG ?: continue
                if (speed in 8.9..17.9 && abs(lat) < 0.15 && long > 0.05 &&
                    b.pedalPercent?.let { it < 90 } != true) {
                    val dt = b.timeSeconds - a.timeSeconds
                    if (dt in 0.001..1.0) {
                        total += long * 9.80665 * dt
                        weight += dt
                    }
                }
            }
            if (weight >= 0.5) total / weight else null
        }
        return RunFacts(
            run = run,
            totalSeconds = result.durationSeconds,
            gripLateralG = percentile(latValues, 0.95),
            gripCombinedG = percentile(combined, 0.95),
            straightAccelMps2 = straight,
            intakeAirC = lap?.conditions?.channel(*LapConditions.INTAKE_AIR)?.let { (it.start + it.end) / 2 },
            ambientC = lap?.conditions?.channel(*LapConditions.AMBIENT_AIR)?.let { (it.start + it.end) / 2 },
            balanceFeedback = SetupLog.feedback(setupEntries, run)
                .filter { it.id.startsWith("balance_") }
                .associate { it.id.removePrefix("balance_") to it.value },
            gripFeedback = SetupLog.feedback(setupEntries, run)
                .firstOrNull { it.id == "grip_feel" }?.value,
            annotations = SetupLog.annotations(setupEntries, run).map { it.id },
            setup = SetupLog.effectiveSetup(setupEntries, run)
        )
    }

    /** Input comparisons for one sector of one run vs the reference run. */
    private fun compareInputs(
        emit: (FactTopic, String, String, String) -> Unit,
        run: Int, refRun: Int, sector: Int,
        m: SectorMetrics, ref: SectorMetrics
    ) {
        if (m.decelPointM != null && ref.decelPointM != null) {
            val shift = m.decelPointM - ref.decelPointM
            if (abs(shift) >= 5.0) {
                val earlier = shift < 0
                emit(FactTopic.BRAKE, if (earlier) "decel_earlier" else "decel_later",
                    "run $run sector $sector: started slowing " +
                        (if (earlier) "earlier" else "later") + " than run $refRun by",
                    String.format(Locale.US, "%.0f ft", DisplayUnits.distanceFeet(abs(shift))))
            }
        }
        if (m.entrySpeedMps != null && ref.entrySpeedMps != null) {
            val delta = DisplayUnits.speedMph(m.entrySpeedMps) - DisplayUnits.speedMph(ref.entrySpeedMps)
            if (abs(delta) >= 1.0) {
                emit(FactTopic.BRAKE, "entry_speed", "run $run sector $sector entry speed vs run $refRun",
                    signedMph(delta))
            }
        }
        if (m.peakDecelG != null && ref.peakDecelG != null) {
            val delta = m.peakDecelG - ref.peakDecelG
            if (abs(delta) >= 0.05) {
                emit(FactTopic.BRAKE, "peak_decel", "run $run sector $sector peak braking vs run $refRun",
                    String.format(Locale.US, "%+.2f g", delta))
            }
        }
        if (m.apexSpeedMps != null && ref.apexSpeedMps != null) {
            val delta = DisplayUnits.speedMph(m.apexSpeedMps) - DisplayUnits.speedMph(ref.apexSpeedMps)
            if (abs(delta) >= 1.5) {
                emit(FactTopic.TIME, "apex_speed", "run $run sector $sector apex speed vs run $refRun",
                    signedMph(delta))
            }
        }
        if (m.coastingSeconds != null) {
            if (m.coastingSeconds >= 0.3) {
                emit(FactTopic.THROTTLE, "coasting",
                    "run $run sector $sector coasting between slowing and accelerating",
                    String.format(Locale.US, "%.1f s", m.coastingSeconds))
            }
            if (ref.coastingSeconds != null) {
                emit(FactTopic.THROTTLE, "coasting",
                    "run $refRun sector $sector coasting between slowing and accelerating",
                    String.format(Locale.US, "%.1f s", ref.coastingSeconds))
            }
        }
        if (m.gasPickupM != null && ref.gasPickupM != null && m.apexDistanceM != null) {
            val rel = m.gasPickupM - m.apexDistanceM
            val refRel = ref.gasPickupM - (ref.apexDistanceM ?: m.apexDistanceM)
            val shift = rel - refRel
            if (abs(shift) >= 5.0) {
                emit(FactTopic.THROTTLE, if (shift > 0) "pickup_later" else "pickup_earlier",
                    "run $run sector $sector: back on the gas " +
                        (if (shift > 0) "later" else "earlier") + " than run $refRun by",
                    String.format(Locale.US, "%.0f ft", DisplayUnits.distanceFeet(abs(shift))))
            }
        }
        if (m.drivenDistanceM != null && ref.drivenDistanceM != null && ref.drivenDistanceM > 20) {
            val delta = (m.drivenDistanceM - ref.drivenDistanceM) / ref.drivenDistanceM * 100
            if (delta >= 3.0) {
                emit(FactTopic.TIME, "driven_distance", "run $run sector $sector driven distance vs run $refRun",
                    String.format(Locale.US, "+%.0f%%", delta), )
            }
        }
    }

    /** The interpolated sample closest to the sector exit, for gear/rpm reading. */
    private fun exitSample(lap: TelemetryLap, m: SectorMetrics, sector: SectorDefinition): TelemetryPoint? {
        val endDistance = m.drivenDistanceM ?: return null
        // Sector end is at the lap position where the sector's exit speed was
        // measured; approximate by scanning for the first sample past the
        // apex with the exit speed. With distances relative to each lap's own
        // origin, use the sector end distance fraction instead.
        val samples = lap.samples
        if (samples.isEmpty()) return null
        // The exit speed is unique enough to locate the exit region.
        val target = m.exitSpeedMps ?: return null
        val apexD = m.apexDistanceM ?: return null
        return samples.filter { it.distanceMeters >= apexD && it.speedMps != null }
            .minByOrNull { abs(it.speedMps!! - target) }
    }

    private fun runNumber(label: String, index: Int): Int =
        Regex("""(\d+)\s*(\(.*\))?$""").find(label.trim())?.groupValues?.get(1)?.toIntOrNull() ?: index + 1

    internal fun percentile(sorted: List<Double>, p: Double): Double? {
        if (sorted.isEmpty()) return null
        val i = (ceil(sorted.size * p).toInt() - 1).coerceIn(0, sorted.size - 1)
        return sorted[i]
    }

    private fun signed(value: Double, unit: String, deltaF: Boolean = false, celsiusDelta: Double = 0.0): String {
        if (deltaF) {
            val f = celsiusDelta * 9.0 / 5.0
            return String.format(Locale.US, "%+.0f \u00B0F", f)
        }
        return String.format(Locale.US, "%+.2f %s", value, unit)
    }

    private fun signedMph(delta: Double) = String.format(Locale.US, "%+.1f mph", delta)
    private fun formatRpm(rpm: Double) = String.format(Locale.US, "%,d", rpm.toInt())
    private fun ordinal(gear: Int) = when (gear) {
        1 -> "st"; 2 -> "nd"; 3 -> "rd"; else -> "th"
    }
}
