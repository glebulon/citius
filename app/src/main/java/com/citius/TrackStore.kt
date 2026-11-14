package com.citius

import java.io.File
import java.nio.file.Files

/**
 * Named, reusable autocross courses ("tracks"), stored as `course.txt`-format
 * key=value files under `filesDir/tracks/`. File name is the sanitized track
 * name; contents are the same course block AutocrossSession writes.
 */
object TrackStore {
    data class Track(val name: String, val file: File, val course: Course)

    fun dir(root: File) = File(root, "tracks")

    fun list(root: File): List<Track> =
        (dir(root).listFiles { f -> f.isFile && f.name.endsWith(".txt") } ?: emptyArray())
            .mapNotNull { file ->
                AutocrossSession.parseCourse(file.readLines())
                    ?.let { Track(file.nameWithoutExtension, file, it) }
            }
            .sortedBy { it.name.lowercase() }

    fun save(root: File, name: String, course: Course): Track {
        val folder = dir(root).apply { mkdirs() }
        val file = availableFile(folder, name)
        file.writeText(AutocrossSession.courseText(course))
        return Track(file.nameWithoutExtension, file, course)
    }

    /** Moves only the saved track; recorded sessions retain their own course metadata. */
    fun rename(track: Track, name: String): Track {
        require(name.isNotBlank()) { "Enter a track name." }
        val file = availableFile(track.file.parentFile!!, name, track.file)
        if (file != track.file) Files.move(track.file.toPath(), file.toPath())
        return Track(file.nameWithoutExtension, file, track.course)
    }

    private fun availableFile(folder: File, name: String, current: File? = null): File {
        val clean = name.trim().ifEmpty { "Track" }
            .replace(Regex("""[^\w .\-()]"""), "_").take(60)
        var file = File(folder, "$clean.txt")
        var suffix = 2
        while (file.exists() && file != current) file = File(folder, "$clean-${suffix++}.txt")
        return file
    }

    fun delete(track: Track) = track.file.delete()
}
