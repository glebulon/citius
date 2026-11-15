package com.citius.telemetry

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import org.junit.Assert.assertEquals
import org.junit.Test

class TelemetryThemeTest {
    private val colors = TelemetryColors(
        faster = Color(0xFF38BDF8), slower = Color(0xFFFB923C),
        personalBest = Color(0xFF2DD4BF), sessionBest = Color(0xFFFACC15),
        brake = Color(0xFFFF7A00), reference = Color(0xFF94A3B8),
        heatLow = Color(0xFF1E3A8A), heatMid = Color(0xFF06B6D4),
        heatHigh = Color(0xFFFACC15), casing = Color(0xFF252E3A))

    @Test fun speedColorRampsFromHeatLowThroughMidToHigh() {
        assertEquals(colors.heatLow, speedColor(44f, colors))          // t = 0
        assertEquals(colors.heatMid, speedColor(87.5f, colors))       // t = 0.5
        assertEquals(colors.heatHigh, speedColor(131f, colors))       // t = 1
        assertEquals(lerp(colors.heatLow, colors.heatMid, 0.5f), speedColor(65.75f, colors))
        assertEquals(lerp(colors.heatMid, colors.heatHigh, 0.5f), speedColor(109.25f, colors))
    }

    @Test fun speedColorClampsOutsideTheRamp() {
        assertEquals(colors.heatLow, speedColor(0f, colors))
        assertEquals(colors.heatHigh, speedColor(300f, colors))
    }
}
