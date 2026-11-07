package com.citius

import java.io.File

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
        val clean = name.trim().ifEmpty { "Track" }
            .replace(Regex("""[^\w .\-()]"""), "_").take(60)
        val folder = dir(root).apply { mkdirs() }
        var file = File(folder, "$clean.txt")
        var suffix = 2
        while (file.exists()) file = File(folder, "$clean-${suffix++}.txt")
        file.writeText(AutocrossSession.courseText(course))
        return Track(file.nameWithoutExtension, file, course)
    }

    fun delete(track: Track) = track.file.delete()
}
