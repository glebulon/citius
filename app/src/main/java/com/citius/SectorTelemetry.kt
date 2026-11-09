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
    val pedalPercent: Double? = null
)

data class TelemetryLap(
    val id: String,
    val label: String,
    val samples: List<TelemetryPoint>,
    val complete: Boolean = true,
    val warnings: List<String> = emptyList()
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
        fun flush() {
            val key = group
            if (key != null && samples.isNotEmpty()) {
                laps += TelemetryLap("$id:${laps.size}", "$label / Lap $key", samples.toList(),
                    warnings = listOf(
                        "RaceChrono lap labels define the timed range; completeness/start-finish accuracy is not independently verified."
                    ) + if (synthetic) listOf("SYNTHETIC DEMO: simulated laps, not real driving results.") else emptyList())
            }
            samples.clear()
            originDistance = null
            originTime = null
            previousPosition = null
            totalDistance = 0.0
        }
        Csv.forEachRecord(reader) { row ->
            if (header == null) {
                if (row.firstOrNull()?.trim()?.removePrefix("\uFEFF") == "timestamp") {
                    header = row.map { it.trim().removePrefix("\uFEFF") }
                } else if (row.any { it.contains("SYNTHETIC", ignoreCase = true) }) synthetic = true
                return@forEachRecord
            }
            if (units == null) { units = row; return@forEachRecord }
            if (sources == null) { sources = row; return@forEachRecord }
            val h = header!!
            fun index(name: String, source: String? = null): Int? {
                val candidates = h.indices.filter { h[it] == name }
                return if (source == null) candidates.firstOrNull()
                    else candidates.firstOrNull { sources!!.getOrNull(it)?.contains(source, true) == true }
            }
            fun number(i: Int?): Double? = i?.let { row.getOrNull(it)?.toDoubleOrNull()?.takeIf(Double::isFinite) }
            fun value(name: String) = number(index(name))
            fun requireUnit(i: Int?, expected: String) {
                if (i != null) require(units!!.getOrNull(i)?.equals(expected, true) == true) {
                    "Unsupported RaceChrono unit for ${h[i]}: ${units!!.getOrNull(i)} (expected $expected)"
                }
            }
            val lapNumber = value("lap_number")?.takeIf { it > 0 && it % 1.0 == 0.0 }?.toInt()?.toString()
            val fragment = value("fragment_id")?.toInt() ?: 0
            val key = lapNumber?.let { "$it (fragment $fragment)" }
            if (key != group) { flush(); group = key }
            if (key == null) return@forEachRecord
            val time = value("elapsed_time")
            val lat = value("latitude")
            val lon = value("longitude")
            if (time == null || lat == null || lon == null || lat !in -90.0..90.0 || lon !in -180.0..180.0) {
                rejected++
                return@forEachRecord
            }
            requireUnit(index("elapsed_time"), "s")
            requireUnit(index("latitude"), "deg")
            requireUnit(index("longitude"), "deg")
            val speedIndex = index("speed", "gps") ?: index("speed", "calc")
            requireUnit(speedIndex, "m/s")
            requireUnit(index("distance_traveled"), "m")
            requireUnit(index("lateral_acc"), "G")
            requireUnit(index("longitudinal_acc"), "G")
            requireUnit(index("accelerator_pos"), "%")
            val position = GeoPoint(lat, lon)
            val distance = value("distance_traveled")
            if (originTime == null) originTime = time
            if (originDistance == null && samples.isEmpty()) originDistance = distance
            previousPosition?.let { totalDistance += SectorAnalysis.meters(it, position) }
            previousPosition = position
            require((distance != null) == (originDistance != null)) {
                "Distance channel has missing samples in lap $key"
            }
            val point = TelemetryPoint(time - originTime!!,
                if (distance != null) distance - originDistance!! else totalDistance,
                position, number(speedIndex), value("lateral_acc"), value("longitudinal_acc"), value("accelerator_pos"))
            val previous = samples.lastOrNull()
            if (previous != null && point.timeSeconds == previous.timeSeconds) {
                duplicates++
                samples[samples.lastIndex] = point.copy(
                    speedMps = point.speedMps ?: previous.speedMps,
                    lateralG = point.lateralG ?: previous.lateralG,
                    longitudinalG = point.longitudinalG ?: previous.longitudinalG,
                    pedalPercent = point.pedalPercent ?: previous.pedalPercent)
            } else samples += point
        }
        flush()
        require(header != null) {
            "Not a RaceChrono CSV (timestamp header missing). For Citius runs, use Sessions > Analyze sectors."
        }
        require(laps.isNotEmpty()) { "No numbered laps with valid GPS positions found in $label" }
        if (rejected > 0) notes += "$rejected invalid GPS/time rows dropped; gaps over 1 s exclude the lap."
        if (duplicates > 0) notes += "$duplicates duplicate timestamps merged (last non-empty channel value)."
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
                readNative(it, "${dir.name}:${record.stem}", label,
                    if (timed) start else null, if (timed) finish else null)
            }
        }
        return laps
    }

    private data class NativeFix(val ns: Long, val point: TelemetryPoint)
    private data class Pedal(val ns: Long, val percent: Double)

    private fun readNative(reader: Reader, id: String, label: String, start: Double?, finish: Double?): TelemetryLap {
        var header: Map<String, Int>? = null
        val fixes = mutableListOf<NativeFix>()
        val pedals = mutableListOf<Pedal>()
        var pedalPriority = Int.MAX_VALUE
        var lastUtc: Double? = null
        var day = 0.0
        var distance = 0.0
        val warnings = if (start == null) listOf(
            "Recorded segment from first to last GPS fix; no timed lap boundaries were recorded. " +
                "Duration is recording coverage, not a verified lap time. G channels are GPS-derived motion estimates."
        ) else listOf("Timing uses recorded GPS start/finish crossings. G channels are GPS-derived motion estimates.")
        Csv.forEachRecord(reader) { row ->
            if (header == null) {
                header = row.withIndex().associate { it.value.removePrefix("\uFEFF") to it.index }
                require(header!!.containsKey("elapsed_ns") && header!!.containsKey("source")) { "Not a Citius unified CSV" }
                return@forEachRecord
            }
            fun get(name: String) = header!![name]?.let { row.getOrNull(it) }.orEmpty()
            fun number(name: String) = get(name).toDoubleOrNull()?.takeIf(Double::isFinite)
            val ns = get("elapsed_ns").toLongOrNull() ?: return@forEachRecord
            if (get("source") == "obd" && get("obd_unit") == "%") {
                // Throttle-plate angle is not accelerator pedal position.
                val priority = when (get("obd_channel")) {
                    "Relative accel pedal" -> 0
                    "Accel pedal D" -> 1
                    "Accel pedal E" -> 2
                    "Accel pedal F" -> 3
                    else -> return@forEachRecord
                }
                val value = number("obd_value")?.takeIf { it in 0.0..100.0 } ?: return@forEachRecord
                if (priority < pedalPriority) { pedals.clear(); pedalPriority = priority }
                if (priority == pedalPriority) pedals += Pedal(ns, value)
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
        val orderedPedals = pedals.sortedBy { it.ns }
        var pedalIndex = 0
        val points = fixes.map { fix ->
            while (pedalIndex + 1 < orderedPedals.size && orderedPedals[pedalIndex + 1].ns <= fix.ns) pedalIndex++
            val a = orderedPedals.getOrNull(pedalIndex)
            val b = orderedPedals.getOrNull(pedalIndex + 1)
            val pedal = when {
                a == null -> null
                a.ns == fix.ns -> a.percent
                b != null && a.ns < fix.ns && b.ns - a.ns in 1..500_000_000L ->
                    a.percent + (b.percent - a.percent) * (fix.ns - a.ns).toDouble() / (b.ns - a.ns)
                else -> null
            }
            fix.point.copy(timeSeconds = fix.point.timeSeconds + offset, pedalPercent = pedal)
        }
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
            warnings = warnings + "GPS does not bracket the recorded range; segment excluded.")
        val trimmed = listOf(first) + points.filter { it.timeSeconds > first.timeSeconds && it.timeSeconds < last.timeSeconds } + last
        return TelemetryLap(id, label, trimmed.map {
            it.copy(timeSeconds = it.timeSeconds - first.timeSeconds, distanceMeters = it.distanceMeters - first.distanceMeters)
        }, warnings = warnings)
    }
}
