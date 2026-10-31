package com.citius

import java.util.Locale

/**
 * Presentation-only formatting for the sector analysis screen. Every metric
 * the engine leaves unknown stays unavailable ("--"); nothing is estimated
 * here. Free of Android types so it stays JVM-testable.
 */
object SectorFormat {

    fun seconds(value: Double?): String =
        value?.let { String.format(Locale.US, "%.3f s", it) } ?: "--"

    fun speedKmh(mps: Double?): String =
        mps?.let { String.format(Locale.US, "%.1f km/h", it * 3.6) } ?: "--"

    fun meters(value: Double?): String =
        value?.let { String.format(Locale.US, "%.1f m", it) } ?: "--"

    fun g(value: Double?): String =
        value?.let { String.format(Locale.US, "%.2f g", it) } ?: "--"

    fun percent(value: Double?): String =
        value?.let { String.format(Locale.US, "%.0f%%", it * 100) } ?: "--"

    fun count(value: Int?): String = value?.toString() ?: "--"

    /**
     * Difference to the sector best, slower positive. "best" marks the lap
     * that set it; unavailable values stay "--".
     */
    fun deltaSeconds(value: Double?, bestSeconds: Double?): String {
        if (value == null || bestSeconds == null) return "--"
        val delta = value - bestSeconds
        if (delta == 0.0) return "best"
        return String.format(Locale.US, "%+.3f s", delta)
    }

    /** Label/value rows shown in the per-sector detail dialog, in display order. */
    fun metricRows(metrics: SectorMetrics): List<Pair<String, String>> = listOf(
        "Sector time" to seconds(metrics.timeSeconds),
        "Entry speed" to speedKmh(metrics.entrySpeedMps),
        "Exit speed" to speedKmh(metrics.exitSpeedMps),
        "Apex speed" to speedKmh(metrics.apexSpeedMps),
        "Apex point" to meters(metrics.apexDistanceM),
        "Braking point (GPS proxy)" to meters(metrics.decelPointM),
        "Acceleration onset" to meters(metrics.accelerationOnsetM),
        "Gas pickup (pedal)" to meters(metrics.gasPickupM),
        "Full pedal (>70%)" to meters(metrics.fullThrottleM),
        "Peak lateral G" to g(metrics.peakLateralG),
        "Peak braking G" to g(metrics.peakDecelG),
        "Peak combined G" to g(metrics.peakCombinedG),
        "Braking events" to count(metrics.decelEventCount),
        "Avg braking progress" to percent(metrics.meanDecelProgress),
        "Acceleration events" to count(metrics.accelEventCount),
        "Avg accel progress" to percent(metrics.meanAccelerationProgress),
        "Gas events" to count(metrics.gasEventCount),
        "Avg gas progress" to percent(metrics.meanGasProgress),
        "Turn intervals" to count(metrics.turnEventCount),
        "Time in turns" to seconds(metrics.turnTimeSeconds),
        "Longest turn" to seconds(metrics.maxTurnTimeSeconds)
    )
}
