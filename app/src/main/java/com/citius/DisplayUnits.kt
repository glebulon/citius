package com.citius

import java.util.Locale

/**
 * Driver-facing display units: mph, psi, feet, °F, g. Analysis keeps SI
 * internally; convert only at the edges (editors, sheets, templates,
 * CoachPack). A single object so per-profile unit choice is a one-place
 * change later.
 */
object DisplayUnits {
    fun speedMph(mps: Double) = mps * 2.2369362921
    fun mphToMps(mph: Double) = mph / 2.2369362921
    fun pressurePsi(kpa: Double) = kpa * 0.1450377377
    fun psiToKpa(psi: Double) = psi / 0.1450377377
    fun distanceFeet(meters: Double) = meters * 3.280839895
    fun feetToMeters(feet: Double) = feet / 3.280839895
    fun tempF(celsius: Double) = celsius * 9.0 / 5.0 + 32
    fun fToCelsius(f: Double) = (f - 32) * 5.0 / 9.0

    fun speed(mps: Double, decimals: Int = 1) = format(speedMph(mps), decimals, "mph")
    fun distance(meters: Double, decimals: Int = 0) = format(distanceFeet(meters), decimals, "ft")
    fun pressure(psi: Double, decimals: Int = 1) = format(psi, decimals, "psi")
    fun temp(celsius: Double, decimals: Int = 0) = format(tempF(celsius), decimals, "\u00B0F")
    fun time(seconds: Double, decimals: Int = 2) = format(seconds, decimals, "s")
    fun g(g: Double, decimals: Int = 2) = format(g, decimals, "g")
    fun rpm(rpm: Double) = format(rpm, 0, "rpm")

    private fun format(value: Double, decimals: Int, unit: String) =
        String.format(Locale.US, "%.${decimals}f %s", value, unit)
}
