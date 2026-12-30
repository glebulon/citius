package com.citius

import java.io.File
import java.io.Reader

data class TelemetryPoint(
    val timeSeconds: Double,
    val distanceMeters: Double,
    val position: GeoPoint,
    val speedMps: Double? = null,
    val lateralG: Double? = null,
    val longitudinalG: Double? = null,
    val pedalPercent: Double? = null,
    val rpm: Double? = null,
    val throttlePercent: Double? = null,
    val obdSpeedMps: Double? = null,
    val gearRatio: Double? = null
)

/** One condition channel (e.g. a temperature) summarized across a lap. */
data class ChannelSummary(val start: Double, val end: Double, val max: Double)

/**
 * Slow vehicle condition channels (temperatures, pressures, ...) keyed by the
 * OBD channel label. Only channels not used as fast driving channels are
 * included. Absent when the channel was never logged — never fabricated.
 */
data class LapConditions(val channels: Map<String, ChannelSummary> = emptyMap()) {
    /** First matching channel label from [names], exact match. */
    fun channel(vararg names: String): ChannelSummary? =
        names.firstNotNullOfOrNull { channels[it] }

    companion object {
        val INTAKE_AIR = arrayOf("Intake air temp")
        val AMBIENT_AIR = arrayOf("Ambient air temp")
        val COOLANT = arrayOf("Coolant temp")
        val OIL = arrayOf("Engine oil temp")
    }
}

data class TelemetryLap(
    val id: String,
    val label: String,
    val samples: List<TelemetryPoint>,
    val complete: Boolean = true,
    val warnings: List<String> = emptyList(),
    val conditions: LapConditions = LapConditions()
)

object SectorTelemetry {
    /** Reads from the same session folder used by the recorder. */
    fun readSession(dir: File): List<TelemetryLap> {
        val info = SessionStore.info(dir)
        if (info.isAutocross) return readAutocross(dir)
        val csv = requireNotNull(info.csv) { "This session has no recorded CSV telemetry yet." }
        return listOf(csv.bufferedReader().use {
            readNative(it, dir.name, "${dir.name} / recorded segment", null, null)
        })
    }

    fun readRaceChrono(reader: Reader, id: String, label: String): List<TelemetryLap> {
        var header: List<String>? = null
        var units: List<String>? = null
        var sources: List<String>? = null
        var format2 = false
        val laps = mutableListOf<TelemetryLap>()
        val samples = mutableListOf<TelemetryPoint>()
        val notes = mutableListOf<String>()
        var group: String? = null
        var originDistance: Double? = null
        var originTime: Double? = null
        var previousPosition: GeoPoint? = null
        var totalDistance = 0.0
        var synthetic = false
        var rejected = 0
        var duplicates = 0
        val conditionValues = LinkedHashMap<String, MutableList<Double>>()
        fun flush() {
            val key = group
            if (key != null && samples.isNotEmpty()) {
                laps += TelemetryLap("$id:${laps.size}", "$label / Lap $key", samples.toList(),
                    warnings = listOf(
                        "RaceChrono lap labels define the timed range; completeness/start-finish accuracy is not independently verified."
                    ) + if (synthetic) listOf("SYNTHETIC DEMO: simulated laps, not real driving results.") else emptyList(),
                    conditions = LapConditions(conditionValues.mapValues { (_, v) ->
                        ChannelSummary(v.first(), v.last(), v.max())
                    }))
            }
            samples.clear()
            originDistance = null
            originTime = null
            previousPosition = null
            totalDistance = 0.0
        }
        Csv.forEachRecord(reader) { row ->
            if (header == null) {
                val first = row.firstOrNull()?.trim()?.removePrefix("\uFEFF")
                if (first == "timestamp") {
                    header = row.map { it.trim().removePrefix("\uFEFF") }
                } else if (first == "Time (s)") {
                    header = row.map { it.trim().removePrefix("\uFEFF") }
                    format2 = true
                    units = emptyList()
                    sources = emptyList()
                } else if (row.any { it.contains("SYNTHETIC", ignoreCase = true) }) synthetic = true
                return@forEachRecord
            }
            if (!format2) {
                if (units == null) { units = row; return@forEachRecord }
                if (sources == null) { sources = row; return@forEachRecord }
            }
            val h = header!!
            fun index(name: String, source: String? = null): Int? {
                val candidates = h.indices.filter { h[it] == name }
                return if (source == null) candidates.firstOrNull()
                    else candidates.firstOrNull { sources!!.getOrNull(it)?.contains(source, true) == true }
            }
            fun indexCi(suffix: String, contains: String? = null): Int? =
                h.indices.firstOrNull {
                    h[it].endsWith(suffix, ignoreCase = true) &&
                        (contains == null || h[it].contains(contains, ignoreCase = true))
                }
            fun number(i: Int?): Double? = i?.let { row.getOrNull(it)?.toDoubleOrNull()?.takeIf(Double::isFinite) }
            fun value(name: String) = number(index(name))
            fun requireUnit(i: Int?, expected: String) {
                if (!format2 && i != null) require(units!!.getOrNull(i)?.equals(expected, true) == true) {
                    "Unsupported RaceChrono unit for ${h[i]}: ${units!!.getOrNull(i)} (expected $expected)"
                }
            }
            val lapNumber: String?
            val fragment: Int
            val time: Double?
            val lat: Double?
            val lon: Double?
            if (format2) {
                // Format 2: epoch seconds, lap markers in "Lap #", no units row.
                lapNumber = value("Lap #")?.takeIf { it > 0 && it % 1.0 == 0.0 }?.toInt()?.toString()
                fragment = value("Session fragment #")?.toInt() ?: 0
                time = value("Time (s)")
                lat = value("Latitude (deg)")
                lon = value("Longitude (deg)")
            } else {
                lapNumber = value("lap_number")?.takeIf { it > 0 && it % 1.0 == 0.0 }?.toInt()?.toString()
                fragment = value("fragment_id")?.toInt() ?: 0
                time = value("elapsed_time")
                lat = value("latitude")
                lon = value("longitude")
            }
            val key = lapNumber?.let { "$it (fragment $fragment)" }
            if (key != group) { flush(); group = key }
            if (key == null) return@forEachRecord
            if (time == null || lat == null || lon == null || lat !in -90.0..90.0 || lon !in -180.0..180.0) {
                rejected++
                return@forEachRecord
            }
            val speedMps: Double?
            val lateralG: Double?
            val longitudinalG: Double?
            val pedalPercent: Double?
            val rpm: Double?
            val throttlePercent: Double?
            val obdSpeedMps: Double?
            val distance: Double?
            if (format2) {
                speedMps = number(index("Speed (m/s)"))
                distance = value("Distance (m)")
                // RaceChrono acceleration is in m/s2, lateral positive turning LEFT;
                // Citius uses g with lateral positive turning right.
                lateralG = number(index("Lateral acceleration (m/s2)"))?.let { -it / 9.80665 }
                longitudinalG = number(index("Longitudinal acceleration (m/s2)"))?.let { it / 9.80665 }
                val pedalIndex = indexCi("*OBD", "accelerator position")
                val rpmIndex = indexCi("RPM (rpm) *OBD") ?: indexCi("*OBD", "rpm")
                val throttleIndex = indexCi("*OBD", "throttle position")
                val obdSpeedIndex = indexCi("Speed (m/s) *OBD")
                pedalPercent = number(pedalIndex)
                rpm = number(rpmIndex)
                throttlePercent = number(throttleIndex)
                obdSpeedMps = number(obdSpeedIndex)
                // Unconsumed OBD columns are slow condition channels.
                val consumed = setOfNotNull(pedalIndex, rpmIndex, throttleIndex, obdSpeedIndex)
                h.forEachIndexed { i, name ->
                    if (i !in consumed && name.endsWith("*OBD", ignoreCase = true)) {
                        number(i)?.let { conditionValues.getOrPut(name) { mutableListOf() } += it }
                    }
                }
            } else {
                requireUnit(index("elapsed_time"), "s")
                requireUnit(index("latitude"), "deg")
                requireUnit(index("longitude"), "deg")
                val speedIndex = index("speed", "gps") ?: index("speed", "calc")
                requireUnit(speedIndex, "m/s")
                requireUnit(index("distance_traveled"), "m")
                requireUnit(index("lateral_acc"), "G")
                requireUnit(index("longitudinal_acc"), "G")
                requireUnit(index("accelerator_pos"), "%")
                speedMps = number(speedIndex)
                distance = value("distance_traveled")
                lateralG = value("lateral_acc")
                longitudinalG = value("longitudinal_acc")
                pedalPercent = value("accelerator_pos")
                rpm = value("rpm")
                throttlePercent = value("throttle_pos")
                obdSpeedMps = null
            }
            val position = GeoPoint(lat, lon)
            if (originTime == null) originTime = time
            if (originDistance == null && samples.isEmpty()) originDistance = distance
            previousPosition?.let { totalDistance += SectorAnalysis.meters(it, position) }
            previousPosition = position
            require((distance != null) == (originDistance != null)) {
                "Distance channel has missing samples in lap $key"
            }
            val point = TelemetryPoint(time - originTime!!,
                if (distance != null) distance - originDistance!! else totalDistance,
                position, speedMps, lateralG, longitudinalG, pedalPercent, rpm, throttlePercent, obdSpeedMps)
            val previous = samples.lastOrNull()
            if (previous != null && point.timeSeconds == previous.timeSeconds) {
                duplicates++
                samples[samples.lastIndex] = point.copy(
                    speedMps = point.speedMps ?: previous.speedMps,
                    lateralG = point.lateralG ?: previous.lateralG,
                    longitudinalG = point.longitudinalG ?: previous.longitudinalG,
                    pedalPercent = point.pedalPercent ?: previous.pedalPercent,
                    rpm = point.rpm ?: previous.rpm,
                    throttlePercent = point.throttlePercent ?: previous.throttlePercent,
                    obdSpeedMps = point.obdSpeedMps ?: previous.obdSpeedMps)
            } else samples += point
        }
        flush()
        require(header != null) {
            "Not a RaceChrono CSV (timestamp or Time (s) header missing). For Citius runs, use Sessions > Analyze sectors."
        }
        require(laps.isNotEmpty()) { "No numbered laps with valid GPS positions found in $label" }
        if (rejected > 0) notes += "$rejected invalid GPS/time rows dropped; gaps over 1 s exclude the lap."
        if (duplicates > 0) notes += "$duplicates duplicate timestamps merged (last non-empty channel value)."
        if (format2) notes += "RaceChrono format 2: acceleration converted from m/s2, lateral sign normalized."
        return laps.map { it.copy(warnings = (it.warnings + notes).distinct()) }
    }

    /**
     * Completed runs are trimmed to the timed gate crossings; aborted/stopped
     * runs still hold real telemetry, so they are analyzed as whole recorded
     * segments rather than hidden. Pre/post-roll is removed using GPS UTC.
     */
    fun readAutocross(dir: File): List<TelemetryLap> {
        val laps = mutableListOf<TelemetryLap>()
        val invalid = File(dir, "invalid.txt").takeIf { it.isFile }
            ?.readLines()?.map { it.trim() }?.filter { it.isNotEmpty() }?.toSet() ?: emptySet()
        // Laps share one stint stem, so lapping sessions mark rows invalid by
        // index; run sessions keep stem-based marking.
        val lapping = AutocrossSession.loadCourse(dir)?.lapping == true
        for (record in AutocrossSession.load(dir).runRecords()) {
            if ((if (lapping) record.index.toString() else record.stem) in invalid) continue
            require(record.stem.matches(Regex("""run-\d{3,}"""))) { "Invalid run filename" }
            val file = File(dir, "${record.stem}.csv")
            if (!file.isFile) continue
            val start = record.timingStartUtcSec
            val finish = record.timingFinishUtcSec
            val timed = record.status == "completed" && record.durationSeconds != null &&
                start != null && finish != null && start.isFinite() && finish.isFinite() && finish > start
            val label = "${if (lapping) "Lap" else "Run"} ${record.index}" +
                if (timed) "" else " (${record.status})"
            laps += file.bufferedReader().use {
                // Lapping sessions share one stint stem across laps, so the
                // index is part of the id — duplicate ids collapse every
                // id-keyed lookup (reference lap, dropdown selection, durations).
                readNative(it, "${dir.name}:${record.stem}:${record.index}", label,
                    if (timed) start else null, if (timed) finish else null)
            }
        }
        return laps
    }

    private data class NativeFix(val ns: Long, val point: TelemetryPoint)
    private data class NsValue(val ns: Long, val value: Double)

    /**
     * A fast vehicle channel aligned to GPS fixes by the phone monotonic
     * clock. Channel names are in priority order: once a better-priority
     * channel is seen, lower-priority samples already collected are dropped.
     */
    private data class AlignedChannelSpec(
        val names: List<String>,
        val unit: String,
        val range: ClosedFloatingPointRange<Double>,
        val scale: Double = 1.0
    )

    private val alignedSpecs = listOf(
        // Throttle-plate angle is not accelerator pedal position.
        AlignedChannelSpec(listOf("Relative accel pedal", "Accel pedal D", "Accel pedal E", "Accel pedal F"),
            "%", 0.0..100.0),
        AlignedChannelSpec(listOf("Engine speed"), "rpm", 0.0..20000.0),
        AlignedChannelSpec(listOf("Throttle position", "Relative throttle", "Throttle position G",
            "Cmd throttle actuator", "Abs throttle B", "Abs throttle C"), "%", 0.0..100.0),
        AlignedChannelSpec(listOf("Vehicle speed"), "km/h", 0.0..255.0, 1.0 / 3.6),
        AlignedChannelSpec(listOf("Gear ratio"), "", 0.0..40.0)
    )

    private class Aligner {
        var priority = Int.MAX_VALUE
        val samples = mutableListOf<NsValue>()
        private var sorted = false

        fun add(ns: Long, value: Double, namePriority: Int) {
            if (namePriority < priority) { samples.clear(); priority = namePriority; sorted = false }
            if (namePriority == priority) samples += NsValue(ns, value)
        }

        /** Exact value or interpolation across a gap of at most 500 ms; else absent. */
        fun at(ns: Long): Double? {
            if (samples.isEmpty()) return null
            if (!sorted) { samples.sortBy { it.ns }; sorted = true }
            var i = samples.binarySearchBy(ns) { it.ns }
            if (i >= 0) return samples[i].value
            i = -i - 1
            val a = samples.getOrNull(i - 1) ?: return null
            val b = samples.getOrNull(i) ?: return null
            if (b.ns - a.ns !in 1..500_000_000L) return null
            return a.value + (b.value - a.value) * (ns - a.ns).toDouble() / (b.ns - a.ns)
        }
    }

    private fun readNative(reader: Reader, id: String, label: String, start: Double?, finish: Double?): TelemetryLap {
        var header: Map<String, Int>? = null
        val fixes = mutableListOf<NativeFix>()
        val aligners = alignedSpecs.map { Aligner() }
        val consumedNames = alignedSpecs.flatMap { it.names }.toSet()
        val conditionRows = LinkedHashMap<String, MutableList<Pair<Long, Double>>>()
        var lastUtc: Double? = null
        var day = 0.0
        var distance = 0.0
        val warnings = if (start == null) listOf(
            "Recorded segment from first to last GPS fix; no timed lap boundaries were recorded. " +
                "Duration is recording coverage, not a verified lap time. G channels are GPS-derived motion estimates."
        ) else listOf("Timing uses recorded GPS start/finish crossings. G channels are GPS-derived motion estimates.")
        Csv.forEachRecord(reader) { row ->
            if (header == null) {
                header = row.withIndex().associate { it.value.removePrefix("﻿") to it.index }
                require(header!!.containsKey("elapsed_ns") && header!!.containsKey("source")) { "Not a Citius unified CSV" }
                return@forEachRecord
            }
            fun get(name: String) = header!![name]?.let { row.getOrNull(it) }.orEmpty()
            fun number(name: String) = get(name).toDoubleOrNull()?.takeIf(Double::isFinite)
            val ns = get("elapsed_ns").toLongOrNull() ?: return@forEachRecord
            if (get("source") == "obd") {
                val channel = get("obd_channel")
                val value = number("obd_value")
                if (value != null) {
                    var consumed = false
                    alignedSpecs.forEachIndexed { i, spec ->
                        val priority = spec.names.indexOf(channel)
                        if (priority >= 0) {
                            consumed = true
                            if (get("obd_unit") == spec.unit && value in spec.range) {
                                aligners[i].add(ns, value * spec.scale, priority)
                            }
                        }
                    }
                    if (!consumed && channel.isNotEmpty() && channel !in consumedNames) {
                        conditionRows.getOrPut(channel) { mutableListOf() } += ns to value
                    }
                }
                return@forEachRecord
            }
            if (get("source") != "gps") return@forEachRecord
            val lat = number("latitude") ?: return@forEachRecord
            val lon = number("longitude") ?: return@forEachRecord
            if (lat !in -90.0..90.0 || lon !in -180.0..180.0) return@forEachRecord
            val utc = GpsAccelTracker.utcSeconds(get("gps_utc")) ?: return@forEachRecord
            val previous = lastUtc
            if (previous != null && previous > 86390 && utc < 10) day += 86400
            val time = utc + day
            if (fixes.isNotEmpty() && time <= fixes.last().point.timeSeconds) return@forEachRecord
            lastUtc = utc
            val position = GeoPoint(lat, lon)
            fixes.lastOrNull()?.let { distance += SectorAnalysis.meters(it.point.position, position) }
            fixes += NativeFix(ns, TelemetryPoint(time, distance, position,
                number("speed_kmh")?.div(3.6), number("accel_lateral_g"), number("accel_longitudinal_g")))
        }
        val offset = if (start != null && fixes.isNotEmpty())
            kotlin.math.floor((start - fixes.first().point.timeSeconds + 10) / 86400) * 86400 else 0.0
        val points = fixes.map { fix ->
            fix.point.copy(timeSeconds = fix.point.timeSeconds + offset,
                pedalPercent = aligners[0].at(fix.ns),
                rpm = aligners[1].at(fix.ns),
                throttlePercent = aligners[2].at(fix.ns),
                obdSpeedMps = aligners[3].at(fix.ns),
                gearRatio = aligners[4].at(fix.ns))
        }
        // Condition channels are slow rows spanning the whole stint file, so
        // in a lapping session they must be clipped to this lap's share of the
        // recording or every lap reports the same first-to-last summary.
        val nsWindow = if (start != null && finish != null) {
            val inside = fixes.filter { it.point.timeSeconds in start..finish }
            if (inside.isEmpty()) null else
                (inside.first().ns - 2_000_000_000L)..(inside.last().ns + 2_000_000_000L)
        } else null
        val conditions = LapConditions(conditionRows.mapValues { (_, rows) ->
            val v = (nsWindow?.let { w -> rows.filter { it.first in w }.map { it.second } }
                ?: rows.map { it.second }).ifEmpty { rows.map { it.second } }
            ChannelSummary(v.first(), v.last(), v.max())
        })
        fun boundary(t: Double): TelemetryPoint? {
            points.firstOrNull { kotlin.math.abs(it.timeSeconds - t) < 1e-7 }?.let { return it }
            val i = points.indexOfFirst { it.timeSeconds > t }
            if (i <= 0) return null
            val a = points[i - 1]
            val b = points[i]
            if (b.timeSeconds - a.timeSeconds > 1) return null
            return SectorAnalysis.interpolate(a, b, t)
        }
        val rangeStart = start ?: points.firstOrNull()?.timeSeconds
        val rangeFinish = finish ?: points.lastOrNull()?.timeSeconds
        val first = rangeStart?.let(::boundary)
        val last = rangeFinish?.let(::boundary)
        if (first == null || last == null) return TelemetryLap(id, label, emptyList(), complete = false,
            warnings = warnings + "GPS does not bracket the recorded range; segment excluded.", conditions = conditions)
        val trimmed = listOf(first) + points.filter { it.timeSeconds > first.timeSeconds && it.timeSeconds < last.timeSeconds } + last
        return TelemetryLap(id, label, trimmed.map {
            it.copy(timeSeconds = it.timeSeconds - first.timeSeconds, distanceMeters = it.distanceMeters - first.distanceMeters)
        }, warnings = warnings, conditions = conditions)
    }
}
