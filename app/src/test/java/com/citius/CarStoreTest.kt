package com.citius

import java.io.File
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class CarStoreTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun profileRoundTripsThroughJson() {
        val root = temp.newFolder("files")
        val profile = CarProfile(
            name = "Miata", drivetrain = Drivetrain.RWD, transmission = Transmission.MANUAL,
            gearRatios = listOf(3.136, 1.888, 1.33, 1.0, 0.814), finalDrive = 4.3,
            tireSize = "225/45R17", redlineRpm = 7200.0, shiftRpm = 6800.0,
            tireCategory = TireCategory.TW200,
            hotPressureFront = PressureWindow(34.0, 38.0),
            hotPressureRear = PressureWindow(32.0, 36.0),
            adjustables = Adjustable.templates().map {
                if (it.id == "swaybar_front") it.copy(enabled = true) else it
            })
        val saved = CarStore.save(root, profile)
        val loaded = CarStore.list(root).single()
        assertEquals(profile, loaded.profile)
        assertTrue(saved.file.readText().contains("\"swaybar_front\""))
    }

    @Test fun corruptFilesAreSkipped() {
        val root = temp.newFolder("files")
        CarStore.save(root, CarProfile(name = "Good"))
        File(CarStore.dir(root), "broken.json").writeText("{not json")
        File(CarStore.dir(root), "empty-name.json").writeText("{\"name\":\"\"}")
        val cars = CarStore.list(root)
        assertEquals(1, cars.size)
        assertEquals("Good", cars.single().name)
    }

    @Test fun missingDirectoryListsEmpty() {
        assertTrue(CarStore.list(temp.newFolder("nothing")).isEmpty())
    }

    @Test fun saveSanitizesAndDeduplicatesFileNames() {
        val root = temp.newFolder("files")
        val first = CarStore.save(root, CarProfile(name = "A/B:C"))
        val second = CarStore.save(root, CarProfile(name = "A/B:C"))
        assertNotEquals(first.file, second.file)
        assertFalse(first.file.name.contains('/'))
        assertFalse(first.file.name.contains(':'))
    }

    @Test fun renameMovesFileAndUpdatesProfileName() {
        val root = temp.newFolder("files")
        val car = CarStore.save(root, CarProfile(name = "Old"))
        val renamed = CarStore.rename(car, "New Name")
        assertFalse(car.file.exists())
        assertEquals("New Name", renamed.profile.name)
        assertEquals("New Name", CarStore.list(root).single().profile.name)
    }

    @Test fun updateOverwritesInPlace() {
        val root = temp.newFolder("files")
        val car = CarStore.save(root, CarProfile(name = "Miata"))
        val updated = car.profile.copy(finalDrive = 4.1)
        CarStore.update(car, updated)
        assertEquals(4.1, CarStore.list(root).single().profile.finalDrive!!, 1e-9)
    }

    @Test fun tireCircumferenceParsesMetricSizes() {
        val p = { size: String? -> CarProfile(name = "x", tireSize = size).tireCircumferenceMeters }
        // 225/45R17: rim 431.8 mm + 2 x 101.25 mm sidewall = 634.3 mm diameter.
        assertEquals(Math.PI * 0.6343, p("225/45R17")!!, 1e-4)
        assertNull(p(null))
        assertNull(p("not a size"))
        assertNull(p("225/45-17"))
    }

    @Test fun adjustableClampAndCanMove() {
        val bar = Adjustable.swaybar(Axle.REAR).copy(enabled = true) // pos 1..5, baseline 3
        assertTrue(bar.canMove(1))
        assertTrue(bar.canMove(-1))
        assertEquals(5.0, bar.clamped(99.0), 1e-9)
        assertEquals(1.0, bar.clamped(-4.0), 1e-9)
        val stiffest = bar.copy(current = 5.0)
        assertFalse(stiffest.canMove(1))
        assertTrue(stiffest.canMove(-1))
        // Value falls back to baseline when no current is set.
        assertEquals(3.0, bar.value!!, 1e-9)
    }

    @Test fun tirePressureIsTheOnlyTemplateEnabledByDefault() {
        val templates = Adjustable.templates()
        assertTrue(templates.filter { it.enabled }.all { it.kind == AdjustableKind.TIRE_PRESSURE })
        assertTrue(templates.count { it.enabled } == 2) // front + rear
    }

    @Test fun unknownJsonKeysAreIgnoredForForwardCompatibility() {
        val root = temp.newFolder("files")
        val car = CarStore.save(root, CarProfile(name = "Miata"))
        val text = car.file.readText().replace("\"name\": \"Miata\"", "\"name\": \"Miata\", \"futureField\": 42")
        car.file.writeText(text)
        assertEquals("Miata", CarStore.list(root).single().profile.name)
    }

    @Test fun displayUnitsConvertBothWays() {
        assertEquals(22.369, DisplayUnits.speedMph(10.0), 1e-2)
        assertEquals(10.0, DisplayUnits.mphToMps(DisplayUnits.speedMph(10.0)), 1e-9)
        assertEquals(14.5038, DisplayUnits.pressurePsi(100.0), 1e-3)
        assertEquals(32.808, DisplayUnits.distanceFeet(10.0), 1e-2)
        assertEquals(212.0, DisplayUnits.tempF(100.0), 1e-9)
        assertEquals(100.0, DisplayUnits.fToCelsius(212.0), 1e-9)
        assertEquals("22.4 mph", DisplayUnits.speed(10.0))
    }
}
