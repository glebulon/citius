package com.citius

import kotlin.math.abs

/**
 * Maps between RPM and road speed per gear. With a car profile the ratios
 * are computed exactly; without one, stable speed/RPM ratios are clustered
 * into gears with a confidence. Never fabricates gears: when no clustering
 * is possible the model is absent and gear advice is not produced.
 */
class GearModel private constructor(
    /** rpm per (m/s) per gear, gear 1 first (highest ratio first). */
    private val ratios: List<Double>,
    val source: Source,
    val confidence: Double
) {
    enum class Source { PROFILE, LEARNED }

    val gearCount get() = ratios.size

    /** The gear matching this rpm/speed pair, or null when outside every ratio. */
    fun gearAt(rpm: Double, speedMps: Double): Int? {
        if (rpm < 500 || speedMps < 2.0) return null
        val ratio = rpm / speedMps
        val best = ratios.withIndex().minByOrNull { abs(it.value - ratio) / it.value } ?: return null
        return if (abs(ratios[best.index] - ratio) / ratios[best.index] <= TOLERANCE) best.index + 1 else null
    }

    /** Expected RPM in [gear] (1-based) at [speedMps]; null for an unknown gear. */
    fun rpmInGear(gear: Int, speedMps: Double): Double? =
        ratios.getOrNull(gear - 1)?.times(speedMps)

    /** Road speed in [gear] (1-based) at [rpm]; null for an unknown gear. */
    fun speedAtRpm(gear: Int, rpm: Double): Double? =
        ratios.getOrNull(gear - 1)?.let { rpm / it }

    companion object {
        private const val TOLERANCE = 0.12

        /**
         * Exact ratios from the car profile: engine revolutions per minute
         * per meter-per-second is `60 * finalDrive * gearRatio / tireCircumference`.
         * Null when any input is missing — never estimated.
         */
        fun fromProfile(profile: CarProfile): GearModel? {
            val fd = profile.finalDrive ?: return null
            val circ = profile.tireCircumferenceMeters ?: return null
            if (profile.gearRatios.size < 2 || fd <= 0 || circ <= 0) return null
            if (profile.gearRatios.any { it <= 0 }) return null
            val ratios = profile.gearRatios.map { 60.0 * fd * it / circ }
            // Gear 1 must have the highest ratio; otherwise the list cannot be trusted.
            if (ratios != ratios.sortedDescending()) return null
            return GearModel(ratios, Source.PROFILE, 1.0)
        }

        /**
         * Learns gears by clustering stable rpm/speed ratios. Only samples
         * with rpm > 1500 and speed above walking pace are used, so idle and
         * launch slip do not pollute the clusters. Null when fewer than two
         * distinct gears are found or coverage is too thin.
         */
        fun learn(samples: List<TelemetryPoint>): GearModel? {
            val ratios = samples.mapNotNull { p ->
                val rpm = p.rpm ?: return@mapNotNull null
                val speed = p.speedMps ?: return@mapNotNull null
                if (rpm > 1500 && speed > 3.0) rpm / speed else null
            }.sorted()
            if (ratios.size < 50) return null
            // Cluster consecutive ratios within 8% of the running mean.
            val clusters = mutableListOf<MutableList<Double>>()
            for (r in ratios) {
                val current = clusters.lastOrNull()
                if (current != null && abs(r - current.average()) / current.average() <= 0.08) {
                    current += r
                } else {
                    clusters += mutableListOf(r)
                }
            }
            val minCluster = maxOf(5, ratios.size / 100)
            val kept = clusters.filter { it.size >= minCluster }
                .map { it.average() }
                .sortedDescending()
            if (kept.size < 2) return null
            // Adjacent clusters must be separated by at least 15% or they are the same gear.
            val distinct = mutableListOf<Double>()
            for (r in kept) {
                if (distinct.isEmpty() || abs(r - distinct.last()) / distinct.last() > 0.15) distinct += r
            }
            if (distinct.size < 2) return null
            val coverage = clusters.filter { it.size >= minCluster }.sumOf { it.size }.toDouble() / ratios.size
            return GearModel(distinct, Source.LEARNED, coverage.coerceIn(0.0, 1.0))
        }
    }
}
