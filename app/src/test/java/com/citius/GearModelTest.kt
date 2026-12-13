package com.citius

import kotlin.math.abs
import kotlin.math.max
import org.junit.Assert.*
import org.junit.Test

class GearModelTest {
    private val miata = CarProfile(name = "Miata",
        gearRatios = listOf(3.136, 1.888, 1.33, 1.0, 0.814),
        finalDrive = 4.3, tireSize = "225/45R17")

    @Test fun profileRatiosMapSpeedToGear() {
        val model = GearModel.fromProfile(miata)!!
        assertEquals(GearModel.Source.PROFILE, model.source)
        // 2nd gear at 15 m/s: ratio = 60 * 4.3 * 1.88... / circ (1.993 m) ~ 243 rpm per m/s.
        val rpm2 = model.rpmInGear(2, 15.0)!!
        assertEquals(15.0, model.speedAtRpm(2, rpm2)!!, 1e-9)
        assertEquals(2, model.gearAt(rpm2, 15.0))
        // 1st gear at the same speed is much higher.
        assertTrue(model.rpmInGear(1, 15.0)!! > rpm2 * 1.5)
        // Far outside every ratio: no gear.
        assertNull(model.gearAt(rpm2 * 3, 15.0))
        // Stationary / idle: no gear.
        assertNull(model.gearAt(800.0, 0.5))
    }

    @Test fun profileMissingInputsYieldNoModel() {
        assertNull(GearModel.fromProfile(CarProfile(name = "x")))
        assertNull(GearModel.fromProfile(miata.copy(finalDrive = null)))
        assertNull(GearModel.fromProfile(miata.copy(tireSize = null)))
        assertNull(GearModel.fromProfile(miata.copy(gearRatios = emptyList())))
        // Ratios not in gear order cannot be trusted.
        assertNull(GearModel.fromProfile(miata.copy(gearRatios = listOf(1.0, 3.136))))
    }

    private fun samples(ratios: List<Pair<Double, Double>>, noise: Double = 0.0): List<TelemetryPoint> {
        // Each pair is (rpm per m/s ratio, count). Build points at speed 10-20 m/s.
        val out = mutableListOf<TelemetryPoint>()
        var t = 0.0
        for ((ratio, count) in ratios) {
            repeat(count.toInt()) {
                val speed = 10.0 + (t % 10)
                val rpm = ratio * speed * (1 + noise * Math.sin(t * 7))
                out += TelemetryPoint(t, t * speed, GeoPoint(42.0, -71.0), speed, rpm = rpm)
                t += 0.1
            }
        }
        return out
    }

    @Test fun learnedClustersRecoverTwoGears() {
        val model = GearModel.learn(samples(listOf(300.0 to 100.0, 200.0 to 100.0)))!!
        assertEquals(GearModel.Source.LEARNED, model.source)
        assertEquals(2, model.gearCount)
        // Gear 1 is the higher ratio.
        assertEquals(1, model.gearAt(3000.0, 10.0))
        assertEquals(2, model.gearAt(2000.0, 10.0))
        assertTrue(model.confidence > 0.5)
    }

    @Test fun learnedModelNeedsEnoughSamplesAndTwoGears() {
        assertNull(GearModel.learn(samples(listOf(300.0 to 20.0))))
        assertNull(GearModel.learn(samples(listOf(300.0 to 200.0))))
        assertNull(GearModel.learn(emptyList()))
    }

    @Test fun learnedModelIgnoresIdleAndLaunchSlip() {
        val idle = (0..100).map {
            TelemetryPoint(it / 10.0, it * 0.5, GeoPoint(42.0, -71.0), 0.5, rpm = 900.0)
        }
        val driving = samples(listOf(300.0 to 100.0, 200.0 to 100.0))
        val model = GearModel.learn(idle + driving)!!
        assertEquals(2, model.gearCount)
    }
}
