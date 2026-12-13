package com.citius

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SetupLogTest {
    @get:Rule val temp = TemporaryFolder()

    private fun profile() = CarProfile(name = "Miata",
        adjustables = Adjustable.templates().map {
            when (it.id) {
                "swaybar_front" -> it.copy(enabled = true)
                "tire_pressure_front" -> it.copy(baseline = 30.0)
                else -> it
            }
        })

    @Test fun baselineSnapshotsEnabledAdjustablesAtRunZero() {
        val baseline = SetupLog.baseline(profile())
        val ids = baseline.map { it.id }
        assertTrue("tire_pressure_front" in ids)
        assertTrue("tire_pressure_rear" in ids)
        assertTrue("swaybar_front" in ids)
        assertFalse("swaybar_rear" in ids) // not enabled
        assertTrue(baseline.all { it.run == 0 && it.source == "profile" })
        assertEquals("30", baseline.first { it.id == "tire_pressure_front" }.value)
    }

    @Test fun roundTripPreservesAllFields() {
        val file = temp.newFile("setup.csv")
        val entries = listOf(
            SetupLog.Entry(0, SetupLog.Kind.SETUP, "tire_pressure_front", "32", "psi", "profile"),
            SetupLog.Entry(3, SetupLog.Kind.SETUP, "swaybar_rear", "3", "pos", "user", "+1 stiffer"),
            SetupLog.Entry(3, SetupLog.Kind.HOT_PRESSURE, "tire_pressure_front", "38.5", "psi"),
            SetupLog.Entry(3, SetupLog.Kind.FEEDBACK, "balance_mid", "understeer", note = "slow, corners"),
            SetupLog.Entry(4, SetupLog.Kind.ANNOTATION, "cones", "1")
        )
        SetupLog.write(file, entries)
        assertEquals(entries, SetupLog.read(file))
    }

    @Test fun appendCreatesHeaderOnceAndAppends() {
        val file = java.io.File(temp.newFolder("s"), "setup.csv")
        SetupLog.append(file, listOf(SetupLog.Entry(0, SetupLog.Kind.SETUP, "a", "1", "psi")))
        SetupLog.append(file, listOf(SetupLog.Entry(2, SetupLog.Kind.SETUP, "a", "2", "psi")))
        val text = file.readText()
        assertEquals(1, text.split("\n").count { it.startsWith("run,") })
        assertEquals(2, SetupLog.read(file).size)
    }

    @Test fun effectiveSetupTakesLastValueAtOrBeforeRun() {
        val entries = listOf(
            SetupLog.Entry(0, SetupLog.Kind.SETUP, "tire_pressure_front", "32"),
            SetupLog.Entry(0, SetupLog.Kind.SETUP, "swaybar_rear", "3"),
            SetupLog.Entry(3, SetupLog.Kind.SETUP, "tire_pressure_front", "30.5"),
            SetupLog.Entry(5, SetupLog.Kind.SETUP, "tire_pressure_front", "29")
        )
        val run2 = SetupLog.effectiveSetup(entries, 2)
        assertEquals(32.0, run2["tire_pressure_front"]!!, 1e-9)
        assertEquals(3.0, run2["swaybar_rear"]!!, 1e-9)
        val run4 = SetupLog.effectiveSetup(entries, 4)
        assertEquals(30.5, run4["tire_pressure_front"]!!, 1e-9)
        val run9 = SetupLog.effectiveSetup(entries, 9)
        assertEquals(29.0, run9["tire_pressure_front"]!!, 1e-9)
    }

    @Test fun changesAtExcludesBaselineAndOtherRuns() {
        val entries = listOf(
            SetupLog.Entry(0, SetupLog.Kind.SETUP, "a", "1"),
            SetupLog.Entry(3, SetupLog.Kind.SETUP, "a", "2"),
            SetupLog.Entry(3, SetupLog.Kind.FEEDBACK, "balance_mid", "understeer"),
            SetupLog.Entry(4, SetupLog.Kind.SETUP, "b", "5")
        )
        val changes = SetupLog.changesAt(entries, 3)
        assertEquals(1, changes.size)
        assertEquals("a", changes.single().id)
        assertTrue(SetupLog.changesAt(entries, 0).isEmpty())
    }

    @Test fun feedbackAndHotPressureQueriesFilterByRunAndKind() {
        val entries = listOf(
            SetupLog.Entry(3, SetupLog.Kind.FEEDBACK, "balance_mid", "understeer"),
            SetupLog.Entry(4, SetupLog.Kind.FEEDBACK, "balance_mid", "neutral"),
            SetupLog.Entry(3, SetupLog.Kind.HOT_PRESSURE, "tire_pressure_front", "38.5", "psi")
        )
        assertEquals("understeer", SetupLog.feedback(entries, 3).single().value)
        assertTrue(SetupLog.feedback(entries, 2).isEmpty())
        assertEquals(38.5, SetupLog.hotPressures(entries, 3).single().number!!, 1e-9)
        // Newest first for balance history.
        assertEquals(listOf(4 to "neutral", 3 to "understeer"), SetupLog.balanceReports(entries, "balance_mid"))
    }

    @Test fun corruptRowsAreSkipped() {
        val file = temp.newFile("setup.csv")
        file.writeText("run,kind,id,value,unit,source,note\n" +
            "x,setup,a,1,psi,user,\n" +
            "3,nonsense,a,1,psi,user,\n" +
            "3,setup,,1,psi,user,\n" +
            "3,setup,a,2,psi,user,\n")
        val entries = SetupLog.read(file)
        assertEquals(1, entries.size)
        assertEquals("2", entries.single().value)
    }

    @Test fun notesWithCommasAndQuotesRoundTrip() {
        val file = temp.newFile("setup.csv")
        val e = SetupLog.Entry(3, SetupLog.Kind.FEEDBACK, "balance_exit", "oversteer",
            note = "slow corners, \"cold tires\"")
        SetupLog.write(file, listOf(e))
        assertEquals(e, SetupLog.read(file).single())
    }
}
