package com.citius

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ObdPidsTest {
    private fun pid(pid: Int) = ObdPids.forPid(pid)!!
    private fun values(pid: Int, response: String) = ObdPids.decode(pid(pid), response)!!.map { it.value }

    @Test fun decodesCommonPids() {
        assertEquals(listOf(1726.0), values(0x0C, "41 0C 1A F8\r"))
        assertEquals(listOf(40.0), values(0x0D, "410D28"))
        assertEquals(50.0, values(0x11, "41 11 7F")[0], 0.2)
        assertEquals(listOf(50.0), values(0x05, "41 05 5A"))
        assertEquals(listOf(-100.0), values(0x06, "41 06 00"))
        assertEquals(listOf(123.45), values(0x10, "41 10 30 39"))
        assertEquals(listOf(12.5), values(0x42, "41 42 30 D4"))
        assertEquals(listOf(12345.6), values(0xA6, "41 A6 00 01 E2 40"))
    }

    @Test fun decodesSignedAndMultiValuePids() {
        assertEquals(listOf(-8192.0), values(0x32, "41 32 80 00"))
        assertEquals(listOf(-1.0), values(0x54, "41 54 FF FF"))
        assertEquals(listOf(0.9), values(0x14, "41 14 B4 FF"))
        val o2 = values(0x24, "41 24 80 00 40 00")
        assertEquals(1.0, o2[0], 1e-9)
        assertEquals(2.0, o2[1], 1e-9)
        assertEquals(listOf(-125.0, -25.0, 0.0, 25.0, 130.0), values(0x64, "41 64 00 64 7D 96 FF"))
    }

    @Test fun honorsSensorSupportBits() {
        val mafBOnly = ObdPids.decode(pid(0x66), "41 66 02 00 00 01 00")!!
        assertEquals(listOf("MAF sensor B"), mafBOnly.map { it.field.label })
        assertEquals(8.0, mafBOnly[0].value, 1e-9)
        assertNull(ObdPids.decode(pid(0xA4), "41 A4 00 00 0B B8"))
        assertEquals(listOf(3.0), values(0xA4, "41 A4 02 00 0B B8"))
    }

    @Test fun rejectsErrorsAndWrongReplies() {
        assertNull(ObdPids.decode(pid(0x0D), "NO DATA\r"))
        assertNull(ObdPids.decode(pid(0x0D), "41 0C 1A F8"))
        assertNull(ObdPids.decode(pid(0x0C), "41 0C 1A"))
        assertEquals("NO DATA", Elm327Response.error("NO DATA\r\r"))
        assertEquals("CAN ERROR", Elm327Response.error("CAN ERROR"))
        assertEquals("Command not understood", Elm327Response.error("?\r"))
        assertNull(Elm327Response.error("SEARCHING...\r41 0D 28"))
        assertEquals(listOf(40.0), values(0x0D, "SEARCHING...\r41 0D 28\r\r"))
        assertEquals(listOf(40.0), values(0x0D, "BUS INIT: ...OK\r41 0D 28"))
    }

    @Test fun decodesSupportedPidBitmaskFromWikipediaExample() {
        assertEquals(
            setOf(0x01, 0x03, 0x04, 0x05, 0x06, 0x07, 0x0C, 0x0D, 0x0E, 0x0F, 0x10, 0x11,
                0x13, 0x15, 0x1C, 0x1F, 0x20),
            Elm327Response.supportedPids("41 00 BE 1F A8 13", 0x00)
        )
    }

    @Test fun mergesSupportedPidsFromMultipleEcus() {
        val supported = Elm327Response.supportedPids("41 20 80 00 00 00\r41 20 00 00 00 01\r", 0x20)
        assertEquals(setOf(0x21, 0x40), supported)
    }

    @Test fun reassemblesCanMultiFrameReplies() {
        val response = "00C\r0: 41 70 01 00 00 0C\r1: 80 00 00 00 00 00 00\r"
        assertEquals(100.0, values(0x70, response)[0], 1e-9)
    }

    @Test fun pidTableHasUniqueDecodableEntries() {
        val pids = ObdPids.all.map { it.pid }
        assertEquals(pids.size, pids.toSet().size)
        for (pid in ObdPids.all) {
            val decoded = pid.fields.map { it.decode(IntArray(pid.bytes) { 0xFF }) }
            assertTrue("${pid.command} decodes", decoded.any { it != null && it.isFinite() })
        }
    }

    @Test fun schedulerInterleavesTimedPidsWithFastPids() {
        var now = 0L
        val rpm = pid(0x0C)
        val speed = pid(0x0D)
        val coolant = pid(0x05)
        val scheduler = ObdScheduler(listOf(rpm, speed, coolant)) { now }
        assertEquals(listOf(coolant, rpm, speed, rpm, speed), List(5) { scheduler.next() })
        now = PollRate.SLOW.intervalNanos
        assertEquals(listOf(coolant, rpm, speed), List(3) { scheduler.next() })
        scheduler.remove(rpm)
        scheduler.remove(speed)
        assertNull(scheduler.next())
        scheduler.remove(coolant)
        assertTrue(scheduler.isEmpty)
    }

    @Test fun sessionInitializesDiscoversAndReads() {
        val replies = mapOf(
            "ATZ" to "\r\rELM327 v1.5\r",
            "ATE0" to "ATE0\rOK\r", "ATL0" to "OK", "ATS0" to "OK", "ATH0" to "OK", "ATSP0" to "OK",
            "0100" to "SEARCHING...\r4100BE1FA813\r",
            "0120" to "41208005B011\r",
            "0140" to "4140FED00400\r",
            "010C" to "410C1AF8\r",
            "010D" to "NO DATA\r",
            "ATDP" to "AUTO, ISO 15765-4 (CAN 11/500)\r"
        )
        val sent = mutableListOf<String>()
        val session = Elm327Session { command, _ -> sent += command; replies.getValue(command) }
        assertEquals("ELM327 v1.5", session.initialize())
        val supported = session.discoverSupported()
        assertTrue(0x0C in supported && 0x21 in supported && 0x42 in supported)
        assertEquals(listOf("0100", "0120", "0140"), sent.filter { it.startsWith("01") })
        assertEquals("AUTO, ISO 15765-4 (CAN 11/500)", session.protocol())
        assertEquals(1726.0, (session.read(pid(0x0C)) as ObdRead.Values).values[0].value, 0.0)
        assertEquals(ObdRead.Failed("NO DATA"), session.read(pid(0x0D)))
    }

    @Test(expected = NoEcuResponseException::class)
    fun sessionReportsMissingEcu() {
        Elm327Session { _, _ -> "SEARCHING...\rUNABLE TO CONNECT\r" }.discoverSupported()
    }

    @Test fun coachingSetCoversFastDrivingChannelsAndConditionTemps() {
        // Every coaching PID exists and decodable fast channels dominate the set.
        for (pid in ObdPids.coaching) {
            assertNotNull("PID %02X missing from catalog".format(pid), ObdPids.forPid(pid))
        }
        val labels = ObdPids.coaching.mapNotNull { ObdPids.forPid(it) }
            .flatMap { it.fields }.map { it.label }
        assertTrue("Engine speed" in labels)
        assertTrue("Vehicle speed" in labels)
        assertTrue("Throttle position" in labels)
        assertTrue(labels.any { it.startsWith("Accel pedal") || it == "Relative accel pedal" })
        assertTrue("Gear ratio" in labels)
        assertTrue("Coolant temp" in labels)
        assertTrue("Intake air temp" in labels)
        assertTrue("Ambient air temp" in labels)
        assertTrue("Engine oil temp" in labels)
    }
}
