package com.citius

import java.io.File

/**
 * Per-run setup log and driver feedback, stored as `setup.csv` in the session
 * folder so it exports with the session and stays attached to its runs.
 *
 * ```
 * run,kind,id,value,unit,source,note
 * 0,setup,tire_pressure_front,32.0,psi,profile,
 * 3,setup,swaybar_rear,3,pos,user,"+1 stiffer"
 * 3,hot_pressure,tire_pressure_front,38.5,psi,user,
 * 3,feedback,balance_mid,understeer,,user,"slow corners"
 * 3,annotation,cones,1,,user,
 * ```
 *
 * `run 0` is the baseline snapshot copied from the car profile when the
 * session starts; later rows record changes only. The effective setup for
 * run N is the last value of each id at or before N.
 */
object SetupLog {
    const val FILE_NAME = "setup.csv"
    const val HEADER = "run,kind,id,value,unit,source,note"

    enum class Kind { SETUP, HOT_PRESSURE, FEEDBACK, ANNOTATION;
        val key get() = name.lowercase()
        companion object {
            fun parse(text: String) = entries.firstOrNull { it.key == text.trim() }
        }
    }

    data class Entry(
        val run: Int,
        val kind: Kind,
        val id: String,
        val value: String = "",
        val unit: String = "",
        val source: String = "user",
        val note: String = ""
    ) {
        val number: Double? get() = value.toDoubleOrNull()?.takeIf(Double::isFinite)
    }

    fun file(dir: File) = File(dir, FILE_NAME)

    fun read(file: File): List<Entry> {
        if (!file.isFile) return emptyList()
        val entries = mutableListOf<Entry>()
        file.bufferedReader().use { reader ->
            Csv.forEachRecord(reader) { row ->
                if (row.firstOrNull() == "run") return@forEachRecord
                val run = row.getOrNull(0)?.toIntOrNull() ?: return@forEachRecord
                val kind = Kind.parse(row.getOrNull(1) ?: return@forEachRecord) ?: return@forEachRecord
                val id = row.getOrNull(2)?.takeIf { it.isNotBlank() } ?: return@forEachRecord
                entries += Entry(run, kind, id,
                    value = row.getOrNull(3) ?: "",
                    unit = row.getOrNull(4) ?: "",
                    source = row.getOrNull(5)?.ifEmpty { "user" } ?: "user",
                    note = row.getOrNull(6) ?: "")
            }
        }
        return entries
    }

    fun write(file: File, entries: List<Entry>) {
        file.writeText(HEADER + "\n" + entries.joinToString("\n") { row(it) } + "\n")
    }

    /** Appends entries, creating the file with its header when missing. */
    fun append(file: File, entries: List<Entry>) {
        if (entries.isEmpty()) return
        val header = if (file.isFile && file.length() > 0) "" else HEADER + "\n"
        file.appendText(header + entries.joinToString("\n") { row(it) } + "\n")
    }

    private fun row(e: Entry) = Csv.row(listOf(e.run, e.kind.key, e.id, e.value, e.unit, e.source, e.note))

    /** Baseline snapshot (run 0) from the enabled adjustables of a car profile. */
    fun baseline(profile: CarProfile): List<Entry> =
        profile.enabledAdjustables.mapNotNull { adj ->
            adj.value?.let {
                Entry(0, Kind.SETUP, adj.id, trimNumber(it), adj.unit, "profile")
            }
        }

    /**
     * Effective setup for [run]: the last numeric SETUP value of each id at
     * or before that run. Ids are adjustable ids from the car profile.
     */
    fun effectiveSetup(entries: List<Entry>, run: Int): Map<String, Double> =
        entries.filter { it.kind == Kind.SETUP && it.run <= run }
            .sortedBy { it.run }
            .mapNotNull { e -> e.number?.let { e.id to it } }
            .toMap()

    /** Setup changes made at exactly [run] (excludes the run-0 baseline snapshot). */
    fun changesAt(entries: List<Entry>, run: Int): List<Entry> =
        entries.filter { it.kind == Kind.SETUP && it.run == run && run != 0 }

    fun feedback(entries: List<Entry>, run: Int): List<Entry> =
        entries.filter { it.kind == Kind.FEEDBACK && it.run == run }

    fun hotPressures(entries: List<Entry>, run: Int): List<Entry> =
        entries.filter { it.kind == Kind.HOT_PRESSURE && it.run == run }

    fun annotations(entries: List<Entry>, run: Int): List<Entry> =
        entries.filter { it.kind == Kind.ANNOTATION && it.run == run }

    /** Balance feedback values for a corner phase across runs, newest first. */
    fun balanceReports(entries: List<Entry>, phaseId: String): List<Pair<Int, String>> =
        entries.filter { it.kind == Kind.FEEDBACK && it.id == phaseId && it.value.isNotBlank() }
            .sortedByDescending { it.run }
            .map { it.run to it.value }

    private fun trimNumber(value: Double): String =
        if (value % 1.0 == 0.0) value.toInt().toString() else value.toString()
}
