package com.citius

import java.io.File
import java.nio.file.Files
import kotlinx.serialization.json.Json

/**
 * Named, reusable car profiles stored as JSON under `filesDir/cars/`.
 * Follows the TrackStore patterns for naming, sanitizing, renaming, and
 * listing; corrupt or unreadable files are skipped, never fatal.
 */
object CarStore {
    data class Car(val name: String, val file: File, val profile: CarProfile)

    val json = Json {
        prettyPrint = true
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    fun dir(root: File) = File(root, "cars")

    fun list(root: File): List<Car> =
        (dir(root).listFiles { f -> f.isFile && f.name.endsWith(".json") } ?: emptyArray())
            .mapNotNull { file -> read(file)?.let { Car(file.nameWithoutExtension, file, it) } }
            .sortedBy { it.name.lowercase() }

    fun read(file: File): CarProfile? = try {
        json.decodeFromString(CarProfile.serializer(), file.readText())
            .takeIf { it.name.isNotBlank() }
    } catch (_: Exception) { null }

    fun save(root: File, profile: CarProfile): Car {
        val folder = dir(root).apply { mkdirs() }
        val file = availableFile(folder, profile.name)
        file.writeText(json.encodeToString(CarProfile.serializer(), profile))
        return Car(file.nameWithoutExtension, file, profile)
    }

    /** Overwrites the car's existing file in place (e.g. after a setup change updates `current`). */
    fun update(car: Car, profile: CarProfile): Car {
        car.file.writeText(json.encodeToString(CarProfile.serializer(), profile))
        return Car(car.name, car.file, profile)
    }

    fun rename(car: Car, name: String): Car {
        require(name.isNotBlank()) { "Enter a car name." }
        val file = availableFile(car.file.parentFile!!, name, car.file)
        if (file != car.file) Files.move(car.file.toPath(), file.toPath())
        val renamed = car.profile.copy(name = name.trim())
        file.writeText(json.encodeToString(CarProfile.serializer(), renamed))
        return Car(file.nameWithoutExtension, file, renamed)
    }

    private fun availableFile(folder: File, name: String, current: File? = null): File {
        val clean = name.trim().ifEmpty { "Car" }
            .replace(Regex("""[^\w .\-()]"""), "_").take(60)
        var file = File(folder, "$clean.json")
        var suffix = 2
        while (file.exists() && file != current) file = File(folder, "$clean-${suffix++}.json")
        return file
    }

    fun delete(car: Car) = car.file.delete()
}
