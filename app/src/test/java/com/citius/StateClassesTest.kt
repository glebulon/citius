package com.citius

import com.citius.telemetry.RecorderReadout
import com.citius.telemetry.TelemetryColors
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pure state/data classes that live inside Android-bound files. */
class StateClassesTest {

    @Test fun cameraControlRequiresConnectionAndAStableLink() {
        val off = CameraState()
        assertFalse(off.controlAvailable)

        val connected = off.copy(connected = true)
        assertTrue(connected.controlAvailable)
        assertFalse(connected.copy(linkLost = true).controlAvailable)
        assertFalse(connected.copy(captureUncertain = true).controlAvailable)
        assertFalse(connected.copy(linkLost = true, captureUncertain = true).controlAvailable)
    }

    @Test fun cameraStateCarriesStatusAndError() {
        val state = CameraState(connected = true, recording = true, name = "Ace Pro",
            status = "Recording", clockStatus = "Synced", wifi = true, captureError = "battery low")
        assertEquals("Ace Pro", state.name)
        assertEquals("Recording", state.status)
        assertEquals("Synced", state.clockStatus)
        assertTrue(state.wifi && state.recording)
        assertEquals("battery low", state.captureError)
        assertNull(state.copy(captureError = null).captureError)
    }

    @Test fun phoneCameraStateDefaultsToIdle() {
        val idle = PhoneCameraState()
        assertFalse(idle.enabled || idle.recording || idle.busy || idle.audio)
        assertEquals("", idle.name)
        assertEquals("Off", idle.status)

        val busy = idle.copy(recording = true, busy = true, name = "Back", status = "REC", audio = true)
        assertFalse(busy.enabled) // copy keeps unset fields
        assertEquals("Back", busy.name)
        assertTrue(busy.recording && busy.busy && busy.audio)
    }

    @Test fun instaCameraTestOptionsAreIndependentFlags() {
        val options = InstaCamera.TestOptions(gps = true, clocks = true)
        assertTrue(options.gps && options.clocks)
        assertFalse(options.preview)
        assertTrue(options.polling)
    }

    @Test fun obdAdapterInfoBundlesProbeResults() {
        val pid = ObdPid(0x0C, 2, PollRate.FAST, emptyList())
        val info = ObdAdapterInfo("ELM327 v1.5", "ISO 15765-4", listOf(pid))
        assertEquals("ELM327 v1.5", info.adapter)
        assertEquals("ISO 15765-4", info.protocol)
        assertEquals(listOf(pid), info.pids)
    }

    @Test fun obdPidFormatsCommandAndLabel() {
        val pid = ObdPid(0x0C, 2, PollRate.FAST, emptyList())
        assertEquals("010C", pid.command)
        assertEquals("PID 0C", pid.toString())
        assertEquals(0x0C, pid.pid)
        assertEquals(2, pid.bytes)
        assertEquals(PollRate.FAST, pid.rate)
    }

    @Test fun obdRateMeterNeedsTwoSamplesInsideTheWindow() {
        val meter = ObdRateMeter()
        assertNull(meter.add(0))
        // Two samples with zero elapsed still yield no rate.
        assertNull(meter.add(0))
        assertEquals(2.0, meter.add(1_000_000_000)!!, 1e-9)
        assertEquals(0.6, meter.add(5_000_000_000)!!, 1e-9)
    }

    @Test fun obdRateMeterDropsSamplesOutsideTheWindow() {
        val meter = ObdRateMeter(windowNanos = 1_000_000_000L)
        meter.add(0)
        assertEquals(2.0, meter.add(500_000_000)!!, 1e-9)
        // Both earlier samples fall out of the 1 s window: back to one.
        assertNull(meter.add(2_000_000_000))
        assertEquals(2.0, meter.add(2_500_000_000)!!, 1e-9)
    }

    @Test fun phoneStampCapturesWallAndMonotonicClocks() {
        val before = System.currentTimeMillis()
        val stamp = PhoneStamp.now()
        assertTrue(stamp.epochMs >= before)
    }

    @Test fun recorderReadoutDefaultsToIdleDashboard() {
        val readout = RecorderReadout()
        assertEquals("READY TO RECORD", readout.title)
        assertEquals("READY", readout.clock)
        assertFalse(readout.active || readout.canStage)
        assertNull(readout.stage)
        val recording = readout.copy(title = "RECORDING", active = true, stage = "RUN 3", speed = "88")
        assertTrue(recording.active)
        assertEquals("RUN 3", recording.stage)
        assertEquals("88", recording.speed)
    }

    @Test fun telemetryColorsHoldTenPaletteEntries() {
        val colors = TelemetryColors(
            androidx.compose.ui.graphics.Color(0xFF000001), androidx.compose.ui.graphics.Color(0xFF000002),
            androidx.compose.ui.graphics.Color(0xFF000003), androidx.compose.ui.graphics.Color(0xFF000004),
            androidx.compose.ui.graphics.Color(0xFF000005), androidx.compose.ui.graphics.Color(0xFF000006),
            androidx.compose.ui.graphics.Color(0xFF000007), androidx.compose.ui.graphics.Color(0xFF000008),
            androidx.compose.ui.graphics.Color(0xFF000009), androidx.compose.ui.graphics.Color(0xFF00000A))
        assertEquals(androidx.compose.ui.graphics.Color(0xFF000001), colors.faster)
        assertEquals(androidx.compose.ui.graphics.Color(0xFF00000A), colors.casing)
    }
}
