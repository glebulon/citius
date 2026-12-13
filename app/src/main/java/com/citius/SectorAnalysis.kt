package com.citius

import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import java.util.Locale

data class SectorDefinition(
    val index: Int,
    val label: String,
    val startDistanceM: Double,
    val endDistanceM: Double,
    val apexDistanceM: Double,
    val turnCount: Int,
    val sectorType: String
)

data class SectorMetrics(
    val sectorIndex: Int,
    val timeSeconds: Double? = null,
    val entrySpeedMps: Double? = null,
    val exitSpeedMps: Double? = null,
    val apexSpeedMps: Double? = null,
    val apexDistanceM: Double? = null,
    val decelPointM: Double? = null,
    val gasPickupM: Double? = null,
    val accelerationOnsetM: Double? = null,
    val fullThrottleM: Double? = null,
    val peakLateralG: Double? = null,
    val peakDecelG: Double? = null,
    val peakCombinedG: Double? = null,
    val decelEventCount: Int? = null,
    val meanDecelProgress: Double? = null,
    val gasEventCount: Int? = null,
    val meanGasProgress: Double? = null,
    val accelEventCount: Int? = null,
    val meanAccelerationProgress: Double? = null,
    val turnEventCount: Int? = null,
    val turnTimeSeconds: Double? = null,
    val maxTurnTimeSeconds: Double? = null,
    /** Time neither braking nor accelerating (|longG| < 0.05, pedal <= 10% when present). */
    val coastingSeconds: Double? = null,
    /** Distance actually driven inside the sector gates, in meters. */
    val drivenDistanceM: Double? = null
)

data class LapSectorResult(
    val lapId: String,
    val label: String,
    val durationSeconds: Double?,
    val sectors: List<SectorMetrics>,
    val warnings: List<String>
)

data class SectorBest(
    val sectorIndex: Int,
    val lapId: String,
    val lapLabel: String,
    val timeSeconds: Double
)

data class SectorReport(
    val referenceLapId: String?,
    val sectors: List<SectorDefinition>,
    val laps: List<LapSectorResult>,
    val bests: List<SectorBest>,
    val theoreticalBestSeconds: Double?,
    val bestLapSeconds: Double?,
    val warnings: List<String>,
    val insights: List<String>,
    /** Auto-detected boundaries as reusable track gates; empty when the track already defined them. */
    val generatedGates: List<TimingLine> = emptyList()
)

object SectorAnalysis {
    private const val STEP = 0.05
    private const val G = 9.80665
    private const val GATE_HALF_WIDTH = 15.0

    /** Detect once; compare using fixed spatial gates, never per-lap re-segmentation. */
    fun analyze(laps: List<TelemetryLap>, preferredReferenceId: String? = null,
                courseSectors: List<TimingLine>? = null): SectorReport {
        val warnings = mutableListOf(
            "Sectors are fixed GPS gates from the first usable complete lap (30 m wide). " +
                "Check course consistency; GPS noise and nearby course crossings can affect splits.",
            "Speed/G: 20 Hz interpolation, centered 0.30 s mean. Missing G is derived from GPS motion. " +
                "Decel onset (< -0.15 G) is a braking proxy, not measured brake input. " +
                "Gas pickup (>25%) and full pedal (>70%) require an accelerator channel; " +
                "acceleration onset (>0.05 G) is separate. Sector gates are placed at " +
                "braking and power-on transitions; uncapped sectors are acceleration, " +
                "turn, sweeper, slalom, or complex elements."
        )
        val prepared = laps.map { it to prepare(it) }
        val usable = { it: Pair<TelemetryLap, List<TelemetryPoint>?> -> it.first.complete && it.second != null }
        val reference = (preferredReferenceId?.let { id -> prepared.firstOrNull { usable(it) && it.first.id == id } }
            ?: prepared.firstOrNull(usable))
            ?: return SectorReport(null, emptyList(), prepared.map { (lap, _) ->
                LapSectorResult(lap.id, lap.label, null, emptyList(), lap.warnings + invalidReason(lap))
            }, emptyList(), null, null, warnings + "No usable complete lap. Need increasing timestamps, GPS position, and no gap over 1 s.", emptyList())
        val ref = reference.second!!
        // Stored track sectors win: boundaries between the course's own split gates,
        // deterministic for every session on this track.
        val storedGates = courseSectors?.takeIf { it.isNotEmpty() }
            ?.map { Gate(it.center, Math.toRadians(it.headingDeg)) }
        // matchGates prepends the lap start and appends the lap end; only the
        // interior gate crossings are sector boundaries here.
        val courseBounds = storedGates?.let { sg ->
            matchGates(ref, ref, sg)?.let { ts ->
                ts.subList(1, ts.size - 1).map { t -> distanceAtTime(ref, t) }
            }
        }
        if (storedGates != null && courseBounds == null)
            warnings += "Stored track sector gates do not match the reference lap; auto-detecting sectors instead."
        val plans: List<SectorPlan>
        val gates: List<Gate>
        if (storedGates != null && courseBounds != null) {
            val bounds = listOf(0.0) + courseBounds + ref.last().distanceMeters
            plans = bounds.zipWithNext().mapIndexed { i, (s, e) ->
                SectorPlan(s, e, emptyList(), "course ${i + 1}")
            }
            gates = storedGates
        } else {
            val turnZones = detectTurnZones(ref)
            if (turnZones.isEmpty()) warnings += "No qualifying cornering intervals found; using one whole-lap sector."
            val elements = if (turnZones.isEmpty()) emptyList() else groupElements(turnZones, ref)
            plans = if (turnZones.isEmpty()) {
                listOf(SectorPlan(0.0, ref.last().distanceMeters, emptyList(), "WHOLE LAP"))
            } else buildSectorPlans(ref, elements)
            gates = plans.dropLast(1).map { plan ->
                val p = atDistance(ref, plan.endDistanceM)
                val before = atDistance(ref, max(0.0, plan.endDistanceM - 5))
                val after = atDistance(ref, min(ref.last().distanceMeters, plan.endDistanceM + 5))
                Gate(p.position, heading(before.position, after.position))
            }
        }
        val boundaries = listOf(0.0) + plans.map { it.endDistanceM }
        val specs = plans.mapIndexed { i, plan ->
            val apex = plan.zones.minByOrNull { ref[it.centerIndex].speedMps ?: Double.MAX_VALUE }
            SectorSpec(
                SectorDefinition(i, "Sector ${i + 1} - ${plan.type}",
                    plan.startDistanceM, plan.endDistanceM,
                    apex?.let { ref[it.centerIndex].distanceMeters } ?: plan.startDistanceM,
                    plan.zones.size, plan.type),
                plan.zones.map { ref[it.centerIndex].position }
            )
        }
        val definitions = specs.map { it.definition }
        val results = prepared.map { (lap, points) ->
            val notes = lap.warnings.toMutableList()
            if (!lap.complete || points == null) {
                LapSectorResult(lap.id, lap.label, null, emptyList(), notes + invalidReason(lap))
            } else {
                val times = if (lap === reference.first) boundaries.map { atDistance(points, it).timeSeconds }
                    else matchGates(points, ref, gates)
                if (times == null) {
                    LapSectorResult(lap.id, lap.label, null, emptyList(),
                        notes + "Excluded: course endpoints/length or ordered sector gates do not match the reference.")
                } else {
                    if (points.none { it.pedalPercent != null }) notes += "Accelerator unavailable; gas pickup/full pedal stay absent."
                    LapSectorResult(lap.id, lap.label, times.last() - times.first(),
                        definitions.mapIndexed { i, sector ->
                            measure(points, sector, times[i], times[i + 1], specs[i].apexPositions)
                        }, notes)
                }
            }
        }
        val bests = definitions.mapNotNull { sector ->
            results.mapNotNull { lap ->
                lap.sectors.firstOrNull { it.sectorIndex == sector.index }?.timeSeconds?.let {
                    SectorBest(sector.index, lap.lapId, lap.label, it)
                }
            }.minByOrNull { it.timeSeconds }
        }
        return SectorReport(reference.first.id, definitions, results, bests,
            bests.takeIf { it.size == definitions.size }?.sumOf { it.timeSeconds },
            results.mapNotNull { it.durationSeconds }.minOrNull(), warnings,
            buildInsights(results, bests, definitions),
            if (storedGates == null) gates.map {
                // Internal gate headings are radians; TimingLine/course.txt carry degrees.
                TimingLine(it.center, (Math.toDegrees(it.heading) + 360.0) % 360.0, 30.0)
            }
            else emptyList())
    }

    private fun invalidReason(lap: TelemetryLap) =
        if (!lap.complete) "Incomplete/aborted lap excluded."
        else "Invalid lap: need at least 3 finite samples, increasing time/distance, length >20 m, duration <=1 h, and no GPS gap >1 s."

    private fun prepare(lap: TelemetryLap): List<TelemetryPoint>? {
        val raw = lap.samples
        if (raw.size < 3 || raw.any { !it.timeSeconds.isFinite() || !it.distanceMeters.isFinite() }) return null
        if (raw.zipWithNext().any { (a, b) ->
                b.timeSeconds <= a.timeSeconds || b.timeSeconds - a.timeSeconds > 1.0 ||
                    b.distanceMeters < a.distanceMeters
            }) return null
        val duration = raw.last().timeSeconds - raw.first().timeSeconds
        val length = raw.last().distanceMeters - raw.first().distanceMeters
        if (duration <= 0 || duration > 3600 || length <= 20) return null
        val originT = raw.first().timeSeconds
        val originD = raw.first().distanceMeters
        val normalized = raw.map { p ->
            p.copy(timeSeconds = p.timeSeconds - originT, distanceMeters = p.distanceMeters - originD,
                speedMps = p.speedMps?.takeIf { it.isFinite() && it in 0.0..120.0 },
                lateralG = p.lateralG?.takeIf { it.isFinite() },
                longitudinalG = p.longitudinalG?.takeIf { it.isFinite() },
                pedalPercent = p.pedalPercent?.takeIf { it.isFinite() && it in 0.0..100.0 },
                rpm = p.rpm?.takeIf { it.isFinite() && it in 0.0..20000.0 },
                throttlePercent = p.throttlePercent?.takeIf { it.isFinite() && it in 0.0..100.0 },
                obdSpeedMps = p.obdSpeedMps?.takeIf { it.isFinite() && it in 0.0..120.0 },
                gearRatio = p.gearRatio?.takeIf { it.isFinite() && it in 0.0..40.0 })
        }
        val grid = (0..(duration / STEP).toInt()).map { atTime(normalized, it * STEP) }.toMutableList()
        if (duration - grid.last().timeSeconds > 1e-8) grid += atTime(normalized, duration)
        val speeds = grid.mapIndexed { i, p ->
            p.speedMps ?: run {
                val a = grid[max(0, i - 5)]
                val b = grid[min(grid.lastIndex, i + 5)]
                ((b.distanceMeters - a.distanceMeters) / (b.timeSeconds - a.timeSeconds))
                    .takeIf { it.isFinite() && it in 0.0..120.0 }
            }
        }
        fun mean(i: Int, get: (Int) -> Double?): Double? {
            if (get(i) == null) return null
            val values = (max(0, i - 3)..min(grid.lastIndex, i + 3)).mapNotNull(get)
            return values.takeIf { it.isNotEmpty() }?.average()
        }
        val smoothSpeed = grid.indices.map { mean(it) { j -> speeds[j] } }
        val derived = grid.mapIndexed { i, p ->
            val a = max(0, i - 5)
            val b = min(grid.lastIndex, i + 5)
            val va = smoothSpeed[a]
            val vb = smoothSpeed[b]
            val longitudinal = if (va != null && vb != null)
                (vb - va) / (grid[b].timeSeconds - grid[a].timeSeconds) / G else null
            val lateral = if (a < i && b > i &&
                meters(grid[a].position, p.position) > 0.5 && meters(p.position, grid[b].position) > 0.5) {
                val h0 = heading(grid[a].position, p.position)
                val h1 = heading(p.position, grid[b].position)
                val turn = atan2(sin(h1 - h0), cos(h1 - h0))
                smoothSpeed[i]?.let { it * turn / ((grid[b].timeSeconds - grid[a].timeSeconds) / 2) / G }
            } else null
            p.copy(speedMps = smoothSpeed[i], lateralG = p.lateralG ?: lateral,
                longitudinalG = p.longitudinalG ?: longitudinal)
        }
        return derived.mapIndexed { i, p ->
            p.copy(lateralG = mean(i) { derived[it].lateralG },
                longitudinalG = mean(i) { derived[it].longitudinalG },
                pedalPercent = mean(i) { derived[it].pedalPercent },
                rpm = mean(i) { derived[it].rpm },
                throttlePercent = mean(i) { derived[it].throttlePercent })
        }
    }

    private fun detectApexes(points: List<TelemetryPoint>): List<Int> {
        val candidates = mutableListOf<Pair<Int, Double>>()
        for (i in 1 until points.lastIndex) {
            val v = points[i].speedMps ?: continue
            val before = points[i - 1].speedMps ?: continue
            val after = points[i + 1].speedMps ?: continue
            if (!(v <= before && v < after)) continue
            val left = (max(0, i - 80)..i).mapNotNull { points[it].speedMps }.maxOrNull() ?: v
            val right = (i..min(points.lastIndex, i + 80)).mapNotNull { points[it].speedMps }.maxOrNull() ?: v
            val prominence = min(left, right) - v
            val lateral = (max(0, i - 10)..min(points.lastIndex, i + 10))
                .mapNotNull { points[it].lateralG?.let(::abs) }.maxOrNull() ?: 0.0
            if (prominence >= 1.5 / 2.2369362921 && lateral >= 0.45) candidates += i to prominence
        }
        val selected = mutableListOf<Int>()
        for ((index, _) in candidates.sortedByDescending { it.second })
            if (selected.all { abs(points[it].distanceMeters - points[index].distanceMeters) >= 20 })
                selected += index
        return selected.sorted()
    }

    private data class TurnZone(
        val startIndex: Int,
        val endIndex: Int,
        val centerIndex: Int,
        val startDistanceM: Double,
        val endDistanceM: Double,
        val direction: Int
    )

    private data class SectorPlan(
        val startDistanceM: Double,
        val endDistanceM: Double,
        val zones: List<TurnZone>,
        val type: String
    )

    private data class SectorSpec(
        val definition: SectorDefinition,
        val apexPositions: List<GeoPoint>
    )

    /** Sustained |lateral| >= 0.45 G, merging gaps of at most 0.5 s. */
    private fun detectTurnZones(points: List<TelemetryPoint>): List<TurnZone> {
        val raw = mutableListOf<Pair<Int, Int>>()
        var start = -1
        for (i in points.indices) {
            val qualifying = points[i].lateralG?.let { abs(it) >= 0.45 } == true
            if (qualifying && start < 0) start = i
            if ((!qualifying || i == points.lastIndex) && start >= 0) {
                val end = if (qualifying) i else i - 1
                raw += start to end
                start = -1
            }
        }
        val merged = mutableListOf<Pair<Int, Int>>()
        for (zone in raw) {
            val last = merged.lastOrNull()
            if (last != null && points[zone.first].timeSeconds - points[last.second].timeSeconds <= 0.5) {
                merged[merged.lastIndex] = last.first to zone.second
            } else merged += zone
        }
        return merged.mapNotNull { (a, b) ->
            val duration = points[b].timeSeconds - points[a].timeSeconds
            if (duration < 0.3) return@mapNotNull null
            val center = (a..b).minByOrNull { points[it].speedMps ?: Double.MAX_VALUE } ?: a
            val direction = (a..b).mapNotNull { points[it].lateralG }.average().let { if (it >= 0) 1 else -1 }
            TurnZone(a, b, center, points[a].distanceMeters, points[b].distanceMeters, direction)
        }
    }

    private fun groupElements(zones: List<TurnZone>, points: List<TelemetryPoint>): List<List<TurnZone>> {
        val groups = mutableListOf(mutableListOf(zones.first()))
        for (zone in zones.drop(1)) {
            val last = groups.last().last()
            val gapS = points[zone.startIndex].timeSeconds - points[last.endIndex].timeSeconds
            val gapM = zone.startDistanceM - last.endDistanceM
            val rhythm = gapS <= 1.5 || gapM <= 35.0 ||
                (zone.direction != last.direction && gapS <= 2.5)
            if (rhythm && !hasStraightRecovery(points, last.endIndex, zone.startIndex))
                groups.last() += zone
            else groups += mutableListOf(zone)
        }
        return groups
    }

    private fun hasStraightRecovery(points: List<TelemetryPoint>, a: Int, b: Int): Boolean {
        var first: TelemetryPoint? = null
        for (i in a..b) {
            val p = points[i]
            val stable = abs(p.lateralG ?: 0.0) < 0.30 && (p.longitudinalG ?: 0.0) > 0.05
            if (!stable) first = null
            else {
                if (first == null) first = p
                if (p.timeSeconds - first.timeSeconds >= 0.3) return true
            }
        }
        return false
    }

    private fun onsets(points: List<TelemetryPoint>, from: Int, to: Int,
                       predicate: (TelemetryPoint) -> Boolean): List<Int> {
        val found = mutableListOf<Int>()
        var below = false
        var first = -1
        for (i in from.coerceAtLeast(0)..to.coerceAtMost(points.lastIndex)) {
            if (!predicate(points[i])) {
                below = true
                first = -1
            } else if (below) {
                if (first < 0) first = i
                if (points[i].timeSeconds - points[first].timeSeconds >= 0.15) {
                    found += first
                    below = false
                }
            }
        }
        return found
    }

    /** Boundaries are driver-input transitions; grouped elements are never split mid-transition. */
    private fun buildSectorPlans(points: List<TelemetryPoint>, elements: List<List<TurnZone>>): List<SectorPlan> {
        val plans = mutableListOf<SectorPlan>()
        var cursor = 0.0
        for (element in elements) {
            val first = element.first()
            val last = element.last()
            val brake = onsets(points, max(0, first.startIndex - 80), first.startIndex) {
                (it.longitudinalG ?: 0.0) < -0.15
            }.lastOrNull()?.let { points[it].distanceMeters } ?: first.startDistanceM
            val powerEnd = min(points.lastIndex, last.endIndex + 80)
            val pedalAvailable = (last.startIndex..powerEnd).any { points[it].pedalPercent != null }
            val power = if (pedalAvailable) {
                onsets(points, last.startIndex, powerEnd) {
                    it.pedalPercent != null && it.pedalPercent!! > 70.0
                }.firstOrNull() ?: onsets(points, last.startIndex, powerEnd) {
                    it.pedalPercent != null && it.pedalPercent!! > 25.0
                }.firstOrNull()
            } else {
                onsets(points, last.startIndex, powerEnd) {
                    (it.longitudinalG ?: 0.0) > 0.05
                }.firstOrNull()
            }?.let { points[it].distanceMeters } ?: last.endDistanceM
            val elementStart = max(cursor, brake)
            if (elementStart > cursor + 5)
                plans += SectorPlan(cursor, elementStart, emptyList(), "ACCELERATION")
            val elementEnd = max(elementStart + 1e-6, power)
            plans += SectorPlan(elementStart, min(elementEnd, points.last().distanceMeters),
                element, elementType(element, points))
            cursor = plans.last().endDistanceM
        }
        if (points.last().distanceMeters > cursor + 5)
            plans += SectorPlan(cursor, points.last().distanceMeters, emptyList(), "ACCELERATION")
        return plans
    }

    private fun directionChanges(zones: List<TurnZone>, points: List<TelemetryPoint>): Int {
        var changes = 0
        var previous = 0
        zones.forEach { zone ->
            for (i in zone.startIndex..zone.endIndex) {
                val sign = points[i].lateralG?.let { if (it >= 0) 1 else -1 } ?: continue
                if (previous != 0 && sign != previous) changes++
                previous = sign
            }
        }
        return changes
    }

    private fun elementType(zones: List<TurnZone>, points: List<TelemetryPoint>): String = when {
        zones.size > 1 && directionChanges(zones, points) >= 2 -> "SLALOM"
        zones.size > 1 -> "COMPLEX"
        zones.single().let {
            points[it.endIndex].timeSeconds - points[it.startIndex].timeSeconds >= 1.5
        } -> "SWEEPER"
        else -> "TURN"
    }

    private data class Gate(val center: GeoPoint, val heading: Double)

    private fun matchGates(points: List<TelemetryPoint>, ref: List<TelemetryPoint>, gates: List<Gate>): List<Double>? {
        val ratio = points.last().distanceMeters / ref.last().distanceMeters
        if (ratio !in 0.75..1.25 ||
            meters(points.first().position, ref.first().position) > GATE_HALF_WIDTH ||
            meters(points.last().position, ref.last().position) > GATE_HALF_WIDTH) return null
        val times = mutableListOf(0.0)
        var previous = 0.0
        for (gate in gates) {
            val hits = points.zipWithNext().mapNotNull { (a, b) ->
                val pa = xy(gate.center, a.position)
                val pb = xy(gate.center, b.position)
                val ax = pa.first * sin(gate.heading) + pa.second * cos(gate.heading)
                val bx = pb.first * sin(gate.heading) + pb.second * cos(gate.heading)
                if (ax >= 0 || bx < 0) return@mapNotNull null
                val w = -ax / (bx - ax)
                val x = pa.first + (pb.first - pa.first) * w
                val y = pa.second + (pb.second - pa.second) * w
                val across = x * cos(gate.heading) - y * sin(gate.heading)
                val t = a.timeSeconds + (b.timeSeconds - a.timeSeconds) * w
                t.takeIf { abs(across) <= GATE_HALF_WIDTH && t > previous + 0.05 }
            }
            // Do not guess between repeated crossings of a nearby return leg.
            if (hits.size != 1) return null
            previous = hits.single()
            times += previous
        }
        if (previous >= points.last().timeSeconds) return null
        times += points.last().timeSeconds
        return times
    }

    private fun measure(points: List<TelemetryPoint>, sector: SectorDefinition, start: Double, end: Double,
                        referenceApexes: List<GeoPoint>): SectorMetrics {
        val entry = atTime(points, start)
        val exit = atTime(points, end)
        val inside = listOf(entry) + points.filter { it.timeSeconds > start && it.timeSeconds < end } + exit
        // A slow launch at the start of sector 1 must not replace its corner apex.
        val apex = if (referenceApexes.isEmpty()) inside.filter { it.speedMps != null }.minByOrNull { it.speedMps!! }
            else detectApexes(points).map { points[it] }.filter {
                it.timeSeconds in start..end &&
                    referenceApexes.any { center -> meters(center, it.position) <= 30 }
            }.minByOrNull { it.speedMps ?: Double.MAX_VALUE }
        // Count observed transitions; include an onset before the gate if it is still active there.
        fun events(predicate: (TelemetryPoint) -> Boolean?, lookbackS: Double): List<TelemetryPoint>? {
            if (inside.any { predicate(it) == null }) return null
            val contextStart = max(0.0, start - lookbackS)
            val contextEnd = min(points.last().timeSeconds, end + 0.5)
            val context = listOf(atTime(points, contextStart)) +
                points.filter { it.timeSeconds > contextStart && it.timeSeconds < contextEnd } +
                atTime(points, contextEnd)
            val found = mutableListOf<TelemetryPoint>()
            var below = predicate(context.first()) == false
            var first: TelemetryPoint? = null
            for (p in context.drop(1)) {
                if (!predicate(p)!!) {
                    below = true
                    first = null
                } else if (below) {
                    if (first == null) first = p
                    if (p.timeSeconds - first.timeSeconds >= 0.15 - 1e-8) {
                        if (first!!.timeSeconds <= end &&
                            (first!!.timeSeconds >= start || predicate(entry) == true)) found += first!!
                        below = false
                    }
                }
            }
            return found
        }
        fun meanProgress(events: List<TelemetryPoint>?): Double? {
            if (events == null) return null
            if (events.isEmpty()) return null
            return events.mapNotNull { relativeProgress(it.distanceMeters, entry, exit) }.average()
        }
        val decelEvents = events({ it.longitudinalG?.let { g -> g < -0.15 } }, 4.0)
        val gasEvents = events({ it.pedalPercent?.let { pedal -> pedal > 25.0 } }, 3.5)
        val fullPedalEvents = events({ it.pedalPercent?.let { pedal -> pedal > 70.0 } }, 3.5)
        val accelEvents = events({ it.longitudinalG?.let { g -> g > 0.05 } }, 3.5)
        // Peak metrics need continuous channel coverage of this whole sector.
        val lat = if (inside.all { it.lateralG != null }) inside.maxOf { abs(it.lateralG!!) } else null
        val decelPeak = if (inside.all { it.longitudinalG != null })
            max(0.0, -inside.minOf { it.longitudinalG!! }) else null
        val combined = if (inside.all { it.lateralG != null && it.longitudinalG != null })
            inside.maxOf { hypot(it.lateralG!!, it.longitudinalG!!) } else null
        val turns = turnIntervals(inside)
        // Coasting: rolling with no meaningful longitudinal acceleration and
        // (when the pedal channel exists) no pedal. Judged from GPS motion
        // alone when the pedal is absent.
        val coasting = if (inside.any { it.longitudinalG == null }) null else {
            var total = 0.0
            for (i in 1 until inside.size) {
                val a = inside[i - 1]
                val b = inside[i]
                if (b.longitudinalG!! in -0.05..0.05 &&
                    b.pedalPercent?.let { it > 10.0 } != true &&
                    (b.speedMps ?: 0.0) > 2.0) {
                    total += b.timeSeconds - a.timeSeconds
                }
            }
            total
        }
        return SectorMetrics(sector.index, end - start, entry.speedMps, exit.speedMps,
            apex?.speedMps, apex?.distanceMeters, decelEvents?.firstOrNull()?.distanceMeters,
            gasEvents?.firstOrNull()?.distanceMeters,
            accelEvents?.firstOrNull()?.distanceMeters,
            fullPedalEvents?.firstOrNull()?.distanceMeters, lat, decelPeak, combined,
            decelEvents?.size, meanProgress(decelEvents),
            gasEvents?.size, meanProgress(gasEvents),
            accelEvents?.size, meanProgress(accelEvents),
            turns?.size, turns?.sumOf { it.second.timeSeconds - it.first.timeSeconds },
            turns?.maxOfOrNull { it.second.timeSeconds - it.first.timeSeconds },
            coasting, exit.distanceMeters - entry.distanceMeters)
    }

    internal fun interpolate(a: TelemetryPoint, b: TelemetryPoint, time: Double): TelemetryPoint {
        val w = if (b.timeSeconds == a.timeSeconds) 0.0 else
            ((time - a.timeSeconds) / (b.timeSeconds - a.timeSeconds)).coerceIn(0.0, 1.0)
        fun mix(x: Double, y: Double) = x + (y - x) * w
        fun channel(x: Double?, y: Double?): Double? = when {
            w <= 1e-9 -> x
            w >= 1 - 1e-9 -> y
            x == null || y == null -> null
            else -> mix(x, y)
        }
        return TelemetryPoint(time, mix(a.distanceMeters, b.distanceMeters),
            GeoPoint(mix(a.position.latitude, b.position.latitude), mix(a.position.longitude, b.position.longitude)),
            channel(a.speedMps, b.speedMps), channel(a.lateralG, b.lateralG),
            channel(a.longitudinalG, b.longitudinalG), channel(a.pedalPercent, b.pedalPercent),
            channel(a.rpm, b.rpm), channel(a.throttlePercent, b.throttlePercent),
            channel(a.obdSpeedMps, b.obdSpeedMps), channel(a.gearRatio, b.gearRatio))
    }

    private fun atTime(points: List<TelemetryPoint>, time: Double): TelemetryPoint {
        var lo = 0
        var hi = points.lastIndex
        while (lo < hi) {
            val mid = (lo + hi) / 2
            if (points[mid].timeSeconds < time) lo = mid + 1 else hi = mid
        }
        if (lo == 0) return points[0]
        return interpolate(points[lo - 1], points[lo], time)
    }

    /** Distance covered at time [t], linearly interpolated between fixes. */
    private fun distanceAtTime(points: List<TelemetryPoint>, t: Double): Double {
        val i = points.indexOfFirst { it.timeSeconds >= t }
        if (i <= 0) return points.firstOrNull()?.distanceMeters ?: 0.0
        val a = points[i - 1]
        val b = points[i]
        return if (b.timeSeconds == a.timeSeconds) b.distanceMeters
        else a.distanceMeters + (b.distanceMeters - a.distanceMeters) *
            (t - a.timeSeconds) / (b.timeSeconds - a.timeSeconds)
    }

    private fun atDistance(points: List<TelemetryPoint>, distance: Double): TelemetryPoint {
        var lo = 0
        var hi = points.lastIndex
        while (lo < hi) {
            val mid = (lo + hi) / 2
            if (points[mid].distanceMeters < distance) lo = mid + 1 else hi = mid
        }
        if (lo == 0) return points[0]
        val a = points[lo - 1]
        val b = points[lo]
        val w = if (b.distanceMeters > a.distanceMeters)
            (distance - a.distanceMeters) / (b.distanceMeters - a.distanceMeters) else 0.0
        return interpolate(a, b, a.timeSeconds + (b.timeSeconds - a.timeSeconds) * w)
    }

    internal fun xy(origin: GeoPoint, p: GeoPoint): Pair<Double, Double> =
        Math.toRadians(p.longitude - origin.longitude) * 6371008.8 * cos(Math.toRadians(origin.latitude)) to
            Math.toRadians(p.latitude - origin.latitude) * 6371008.8

    internal fun meters(a: GeoPoint, b: GeoPoint): Double {
        val (x, y) = xy(a, b)
        return hypot(x, y)
    }

    private fun heading(a: GeoPoint, b: GeoPoint): Double {
        val (x, y) = xy(a, b)
        return atan2(x, y)
    }

    private fun relativeProgress(distanceM: Double, entry: TelemetryPoint, exit: TelemetryPoint): Double? {
        val span = exit.distanceMeters - entry.distanceMeters
        return if (span > 0) ((distanceM - entry.distanceMeters) / span).coerceIn(-1.0, 1.0) else null
    }

    private fun turnIntervals(inside: List<TelemetryPoint>): List<Pair<TelemetryPoint, TelemetryPoint>>? {
        if (inside.any { it.lateralG == null }) return null
        val raw = mutableListOf<Pair<TelemetryPoint, TelemetryPoint>>()
        var start: TelemetryPoint? = null
        for (i in inside.indices) {
            val qualifying = abs(inside[i].lateralG!!) >= 0.45
            if (qualifying && start == null) start = inside[i]
            if ((!qualifying || i == inside.lastIndex) && start != null) {
                raw += start to if (qualifying) inside[i] else inside[i - 1]
                start = null
            }
        }
        val merged = mutableListOf<Pair<TelemetryPoint, TelemetryPoint>>()
        for (zone in raw) {
            val last = merged.lastOrNull()
            if (last != null && zone.first.timeSeconds - last.second.timeSeconds <= 0.5)
                merged[merged.lastIndex] = last.first to zone.second
            else merged += zone
        }
        return merged.filter { it.second.timeSeconds - it.first.timeSeconds >= 0.3 }
    }

    private fun buildInsights(
        results: List<LapSectorResult>, bests: List<SectorBest>, sectors: List<SectorDefinition>
    ): List<String> {
        val valid = results.filter { it.durationSeconds != null && it.sectors.isNotEmpty() }
        val best = valid.minByOrNull { it.durationSeconds!! } ?: return emptyList()
        fun f(v: Double, d: Int = 2) = String.format(Locale.US, "%." + d + "f", v)
        fun display(lap: LapSectorResult) = lap.label.substringAfterLast("/ ").trim()
        val out = mutableListOf(
            "${display(best)}: fastest lap; won ${bests.count { it.lapId == best.lapId }} of ${sectors.size} sectors"
        )

        val peak = best.sectors.mapNotNull { it.peakCombinedG }.maxOrNull()
        val otherPeak = valid.filter { it.lapId != best.lapId }
            .mapNotNull { l -> l.sectors.mapNotNull { it.peakCombinedG }.maxOrNull() }.maxOrNull()
        if (peak != null && otherPeak != null) {
            out += "${display(best)}: peak combined G ${f(peak)} g vs ${f(otherPeak)} g next best lap"
        }
        val brake = valid.mapNotNull { l ->
            l.sectors.mapNotNull { it.meanDecelProgress }.average()
                .takeIf { it.isFinite() }?.let { l to it }
        }
        brake.minByOrNull { it.second }?.let { (lap, mean) ->
            out += "${display(lap)}: braking onsets averaged ${f(mean * 100, 0)}% through sectors (lower = earlier)"
        }
        val turns = valid.mapNotNull { l ->
            l.sectors.mapNotNull { it.turnTimeSeconds }.takeIf { it.isNotEmpty() }?.sum()?.let { l to it }
        }
        turns.maxByOrNull { it.second }?.let { (lap, total) ->
            out += "${display(lap)}: most cornering time, ${f(total, 1)} s above 0.45 g"
        }

        // Largest sector losses, with measured contributing differences only.
        sectors.forEach { sector ->
            val winner = bests.firstOrNull { it.sectorIndex == sector.index } ?: return@forEach
            val winnerLap = valid.firstOrNull { it.lapId == winner.lapId } ?: return@forEach
            val winnerMetric = winnerLap.sectors.getOrNull(sector.index) ?: return@forEach
            valid.filter { it.lapId != winner.lapId }
                .mapNotNull { lap ->
                    lap.sectors.getOrNull(sector.index)?.timeSeconds
                        ?.let { lap to (it - winner.timeSeconds) }
                }.maxByOrNull { it.second }
                ?.takeIf { it.second > 0.10 }
                ?.let { (lap, delta) ->
                    val metric = lap.sectors[sector.index]
                    val causes = mutableListOf<String>()
                    fun progress(name: String, a: Double?, b: Double?) {
                        if (a != null && b != null && a - b > 0.04)
                            causes += "$name ${f((a - b) * 100, 0)} pp later"
                    }
                    progress("braking", metric.meanDecelProgress, winnerMetric.meanDecelProgress)
                    progress("acceleration", metric.meanAccelerationProgress, winnerMetric.meanAccelerationProgress)
                    progress("gas", metric.meanGasProgress, winnerMetric.meanGasProgress)
                    if (metric.apexSpeedMps != null && winnerMetric.apexSpeedMps != null &&
                        winnerMetric.apexSpeedMps - metric.apexSpeedMps > 0.25
                    ) causes += "apex ${f((winnerMetric.apexSpeedMps - metric.apexSpeedMps) * 3.6, 1)} km/h slower"
                    if (metric.entrySpeedMps != null && winnerMetric.entrySpeedMps != null &&
                        winnerMetric.entrySpeedMps - metric.entrySpeedMps > 0.25
                    ) causes += "entry ${f((winnerMetric.entrySpeedMps - metric.entrySpeedMps) * 3.6, 1)} km/h slower"
                    if (metric.peakLateralG != null && winnerMetric.peakLateralG != null &&
                        winnerMetric.peakLateralG - metric.peakLateralG > 0.03
                    ) causes += "lateral ${f(winnerMetric.peakLateralG - metric.peakLateralG)} g lower"
                    if (metric.peakDecelG != null && winnerMetric.peakDecelG != null &&
                        winnerMetric.peakDecelG - metric.peakDecelG > 0.03
                    ) causes += "braking ${f(winnerMetric.peakDecelG - metric.peakDecelG)} g weaker"
                    if (metric.turnTimeSeconds != null && winnerMetric.turnTimeSeconds != null &&
                        metric.turnTimeSeconds - winnerMetric.turnTimeSeconds > 0.5
                    ) causes += "cornering ${f(metric.turnTimeSeconds - winnerMetric.turnTimeSeconds, 1)} s longer"
                    val detail = causes.take(4).joinToString("; ")
                    out += "${sector.label}: ${display(lap)} lost ${f(delta)} s to ${display(winnerLap)}" +
                        if (detail.isEmpty()) " (no matching channel difference met threshold)" else " - $detail"
                }
        }
        return out
    }
}
