package com.citius

import kotlinx.serialization.Serializable

enum class Drivetrain { FWD, RWD, AWD }
enum class Transmission { MANUAL, AUTO, DCT }
enum class TireCategory { STREET, TW200, RCOMP, SLICK }
enum class Axle { FRONT, REAR, BOTH, NONE }

/** Trackside adjustables can change between runs; the rest defer to "between events" advice. */
enum class SetupTiming { TRACKSIDE, BETWEEN_EVENTS }

enum class AdjustableKind(val timing: SetupTiming) {
    TIRE_PRESSURE(SetupTiming.TRACKSIDE),
    SWAYBAR(SetupTiming.TRACKSIDE),
    DAMPER_COMPRESSION(SetupTiming.TRACKSIDE),
    DAMPER_REBOUND(SetupTiming.TRACKSIDE),
    BRAKE_BIAS(SetupTiming.TRACKSIDE),
    WING(SetupTiming.TRACKSIDE),
    SPLITTER(SetupTiming.TRACKSIDE),
    TC_ESC_MODE(SetupTiming.TRACKSIDE),
    RIDE_HEIGHT(SetupTiming.BETWEEN_EVENTS),
    CAMBER(SetupTiming.BETWEEN_EVENTS),
    TOE(SetupTiming.BETWEEN_EVENTS),
    SPRINGS(SetupTiming.BETWEEN_EVENTS),
    DIFF(SetupTiming.BETWEEN_EVENTS),
    CUSTOM(SetupTiming.TRACKSIDE)
}

/**
 * One thing the driver can change on the car. Values are in [unit] as the
 * driver reads them (psi, positions, clicks); pressures are stored in psi
 * because that is the display unit. [baseline] is where the car started;
 * [current] tracks the last logged state so the next session starts real.
 */
@Serializable
data class Adjustable(
    val id: String,
    val kind: AdjustableKind,
    val axle: Axle = Axle.NONE,
    val label: String? = null,
    val unit: String,
    val min: Double? = null,
    val max: Double? = null,
    val step: Double = 1.0,
    val baseline: Double? = null,
    val current: Double? = null,
    val directionLabel: String = "",
    val enabled: Boolean = false
) {
    /** The effective value used for analysis: current when set, else baseline. */
    val value: Double? get() = current ?: baseline

    fun clamped(value: Double): Double {
        var v = value
        min?.let { v = v.coerceAtLeast(it) }
        max?.let { v = v.coerceAtMost(it) }
        return v
    }

    /** True when one more [step] in [direction] (+1/-1) stays within range. */
    fun canMove(direction: Int): Boolean {
        val v = value ?: return false
        val next = v + direction * step
        return (min == null || next >= min) && (max == null || next <= max)
    }

    val displayName: String
        get() = label ?: buildString {
            append(kind.name.lowercase().replace('_', ' '))
            if (axle == Axle.FRONT) append(" front")
            if (axle == Axle.REAR) append(" rear")
        }

    companion object {
        fun tirePressure(axle: Axle) = Adjustable(
            id = "tire_pressure_" + axle.name.lowercase(),
            kind = AdjustableKind.TIRE_PRESSURE, axle = axle, unit = "psi",
            min = 15.0, max = 60.0, step = 0.5, baseline = 32.0,
            directionLabel = "+ = more pressure", enabled = true)

        fun swaybar(axle: Axle) = Adjustable(
            id = "swaybar_" + axle.name.lowercase(),
            kind = AdjustableKind.SWAYBAR, axle = axle, unit = "pos",
            min = 1.0, max = 5.0, step = 1.0, baseline = 3.0,
            directionLabel = "+ = stiffer")

        fun damperCompression(axle: Axle) = Adjustable(
            id = "damper_compression_" + axle.name.lowercase(),
            kind = AdjustableKind.DAMPER_COMPRESSION, axle = axle, unit = "clicks",
            min = 0.0, max = 24.0, step = 1.0, baseline = 12.0,
            directionLabel = "+ = stiffer")

        fun damperRebound(axle: Axle) = Adjustable(
            id = "damper_rebound_" + axle.name.lowercase(),
            kind = AdjustableKind.DAMPER_REBOUND, axle = axle, unit = "clicks",
            min = 0.0, max = 24.0, step = 1.0, baseline = 12.0,
            directionLabel = "+ = stiffer")

        fun brakeBias() = Adjustable(
            id = "brake_bias", kind = AdjustableKind.BRAKE_BIAS, unit = "%front",
            min = 50.0, max = 80.0, step = 1.0, baseline = 65.0,
            directionLabel = "+ = more front")

        fun wing() = Adjustable(
            id = "wing", kind = AdjustableKind.WING, unit = "pos",
            min = 1.0, max = 7.0, step = 1.0, baseline = 3.0,
            directionLabel = "+ = more angle")

        fun tcEscMode() = Adjustable(
            id = "tc_esc_mode", kind = AdjustableKind.TC_ESC_MODE, unit = "mode",
            min = 0.0, max = 5.0, step = 1.0, baseline = 0.0,
            directionLabel = "+ = more intervention")

        /** All built-in templates, tire pressure enabled, everything else off. */
        fun templates(): List<Adjustable> = listOf(
            tirePressure(Axle.FRONT), tirePressure(Axle.REAR),
            swaybar(Axle.FRONT), swaybar(Axle.REAR),
            damperCompression(Axle.FRONT), damperCompression(Axle.REAR),
            damperRebound(Axle.FRONT), damperRebound(Axle.REAR),
            brakeBias(), wing(), tcEscMode())
    }
}

@Serializable
data class PressureWindow(val min: Double, val max: Double) {
    val mid: Double get() = (min + max) / 2
}

/**
 * A reusable car profile. JSON under `filesDir/cars/<name>.json` because the
 * nested adjustables list does not fit the key=value session format.
 */
@Serializable
data class CarProfile(
    val name: String,
    val drivetrain: Drivetrain = Drivetrain.RWD,
    val transmission: Transmission = Transmission.MANUAL,
    val gearRatios: List<Double> = emptyList(),
    val finalDrive: Double? = null,
    val tireSize: String? = null,
    val redlineRpm: Double? = null,
    val powerbandFloorRpm: Double? = null,
    val shiftRpm: Double? = null,
    val tireCategory: TireCategory = TireCategory.STREET,
    val hotPressureFront: PressureWindow? = null,
    val hotPressureRear: PressureWindow? = null,
    val adjustables: List<Adjustable> = Adjustable.templates()
) {
    fun adjustable(id: String) = adjustables.firstOrNull { it.id == id }
    val enabledAdjustables get() = adjustables.filter { it.enabled }

    /**
     * Rolling circumference in meters parsed from a metric tire size like
     * `225/45R17`; null when absent or unparseable. Never estimated.
     */
    val tireCircumferenceMeters: Double?
        get() {
            val size = tireSize ?: return null
            val m = Regex("""^(\d{3})/(\d{2,3})R(\d{2})$""").matchEntire(size.trim())
                ?: return null
            val widthMm = m.groupValues[1].toDouble()
            val aspect = m.groupValues[2].toDouble()
            val rimInch = m.groupValues[3].toDouble()
            val diameterMm = rimInch * 25.4 + 2 * widthMm * aspect / 100
            return Math.PI * diameterMm / 1000
        }

    companion object {
        val EMPTY = CarProfile(name = "")
    }
}
