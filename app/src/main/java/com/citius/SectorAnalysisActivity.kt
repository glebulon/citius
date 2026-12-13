package com.citius

import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.*
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.io.File
import java.util.Locale
import kotlin.concurrent.thread

/**
 * Compares telemetry sector-by-sector. Content sources:
 *
 *  - Imported CSVs: multi-select via SAF, copied into a unique app-private
 *    folder ([AnalysisStore]) so the selection survives restarts; original
 *    file names are kept only as lap labels. ADD FILES appends after the
 *    existing selection (previous files survive a failed append), CLEAR drops
 *    the whole selection. The first usable imported lap is the fixed
 *    reference; files that fail to parse are skipped with a warning.
 *  - A stored autocross session ([EXTRA_SESSION_NAME] carrying the session
 *    folder name under the sessions root — validated, never a raw path): each
 *    completed run becomes a lap, trimmed at the logged run boundaries.
 *  - A regular stored session: its unified CSV is read directly as one
 *    recorded segment, with no claim of timed lap boundaries.
 *
 * Analysis is only recomputed when the user taps REFRESH (or reopens the
 * screen): nothing pops up on its own while driving, and a freshly closed run
 * appears once its log files are finalized and a refresh is requested.
 */
class SectorAnalysisActivity : ComponentActivity() {
    private val cockpit by lazy { CockpitStyle(this) }
    private val background get()=cockpit.background
    private val panel get()=cockpit.surface
    private val cream get()=cockpit.text
    private val muted get()=cockpit.muted
    private val accent get()=cockpit.slower
    private val good get()=cockpit.best
    private val oxanium by lazy { Typeface.create("sans-serif",Typeface.NORMAL) }
    private var uiStatus by mutableStateOf("")
    private var uiNotes by mutableStateOf("")
    private var uiWarnings by mutableStateOf("")

    private val importRoot get() = File(filesDir, "analysis")
    private var sessionDir: File? = null
    private var sessionError: String? = null
    private var importDir: File? = null
    private var generation = 0
    private var busy by mutableStateOf(false)
    private var lastReport by mutableStateOf<SectorReport?>(null)
    private var lastLaps by mutableStateOf<List<TelemetryLap>>(emptyList())
    private var preferredRefId: String? = null
    private var mode by mutableStateOf(Mode.SECTORS)

    // Coach state. [coachFacts] keeps the input alive for chat after generation.
    private var coachReport by mutableStateOf<CoachOrchestrator.Report?>(null)
    private var coachInput: CoachOrchestrator.Input? = null
    private var coachBusy = false
    private var coachStatus by mutableStateOf("")
    private var coachSignature: String? = null
    private var chatLog by mutableStateOf<List<Pair<String, String>>>(emptyList())
    private var chatBusy = false

    private enum class Mode(val label: String) {
        SECTORS("sectors"), SUMMARY("summary"), SPLITS("splits"), CHANNELS("channels"), COACH("coach");
        val next get() = values()[(ordinal + 1) % values().size]
    }

    private lateinit var summary: TextView
    private lateinit var notes: TextView
    private lateinit var warnings: TextView
    private lateinit var status: TextView
    private lateinit var tableBox: LinearLayout
    private lateinit var mapView: TrackMapView
    private lateinit var addButton: Button
    private lateinit var clearButton: Button
    private lateinit var refreshButton: Button
    private lateinit var sessionsButton: Button

    /** True when a background callback must not touch this activity anymore. */
    private val gone get() = isFinishing || isDestroyed

    override fun onCreate(savedInstanceState: Bundle?) {
        CockpitStyle.prepare(this)
        super.onCreate(savedInstanceState)
        cockpit.applyWindow(this)
        buildScreen()
        preferredRefId = savedInstanceState?.getString("reference_lap")
        val name = intent.getStringExtra(EXTRA_SESSION_NAME)
            ?: savedInstanceState?.getString(STATE_SESSION_NAME)
        if (name != null) {
            sessionDir = AnalysisStore.resolveSessionDir(LogFileProvider.sessionsRoot(this), name)
            if (sessionDir == null) {
                // Stay an error: never fall back to an unrelated prior import.
                sessionError = "Session '$name' was not found under the sessions folder."
            }
        }
        if (sessionDir == null && sessionError == null) {
            importDir = AnalysisStore.current(importRoot)
        }
        updateButtons()
        if (name == null && savedInstanceState == null && showRecordedSessions(quietIfEmpty = true)) return
        refresh()
    }

    private fun buildScreen() {
        // Preserve the existing data/import/export and detailed comparison renderers.
        summary=TextView(this)
        notes=TextView(this);warnings=TextView(this);status=TextView(this)
        addButton=Button(this);clearButton=Button(this);refreshButton=Button(this);sessionsButton=Button(this)
        tableBox=LinearLayout(this).apply { orientation=LinearLayout.VERTICAL }
        mapView=TrackMapView(this)
        setContent {
            com.citius.telemetry.RecordedTelemetryScreen(
                dark=cockpit.dark,laps=lastLaps,report=lastReport,busy=busy,status=uiStatus,
                notes=uiNotes,warnings=uiWarnings,mode=mode.name,table=tableBox,
                onBack={ finish() },onTheme={ CockpitStyle.toggle(this) },
                onSessions={ showRecordedSessions() },onImport={ pickFiles() },
                onClear={ if(sessionDir==null && sessionError==null) confirmClear() },onRefresh={ refresh() },
                onReference={ pickReferenceLap() },
                onMode={ mode=mode.next;renderResults() },
                onSector={ sector ->
                    lastReport?.let { report -> showSectorDetail(sector,report.laps,report.bests.firstOrNull { it.sectorIndex==sector.index }) }
                })
        }
    }

    private fun updateButtons() {
        val sessionMode = sessionDir != null || sessionError != null
        addButton.text = if (sessionMode) "IMPORT CSV" else "ADD FILES"
        clearButton.visibility = if (sessionMode) View.GONE else View.VISIBLE
        uiNotes = if (sessionMode && sessionDir?.let { !SessionStore.info(it).isAutocross } == true) {
            "Recorded session: ${sessionDir?.name}. The full GPS recording is analyzed as one " +
                "segment; it has no timed lap boundaries. Times describe recording coverage."
        } else if (sessionMode) {
            "Each completed autocross run is one lap, trimmed at the logged run " +
                "boundaries; aborted runs are not analyzed. Analysis recomputes only when " +
                "you tap REFRESH — nothing pops up while driving; a run appears once its " +
                "files are closed and a refresh is requested. Sector bounds are distances " +
                "in meters along the reference lap."
        } else {
            "Import RaceChrono-style CSV lap exports. The first usable imported lap is the " +
                "fixed reference; files that fail to parse or have no lap markers are " +
                "skipped with a warning. ADD FILES appends after the current selection, " +
                "CLEAR drops it. Sector bounds are distances in meters along the reference " +
                "lap; per-lap event distances are along each lap's own distance. The " +
                "theoretical best combines the fastest sectors across laps — it is not an " +
                "actual lap. Braking point is a GPS-derived proxy; acceleration onset is " +
                "speed-derived and distinct from pedal gas pickup."
        }
    }

    private fun updateBusy(value: Boolean) {
        busy = value
        addButton.isEnabled = !value
        clearButton.isEnabled = !value
        refreshButton.isEnabled = !value
        sessionsButton.isEnabled = !value
    }

    private fun showRecordedSessions(quietIfEmpty: Boolean = false): Boolean {
        if (busy) return false
        val sessions = SessionStore.list(LogFileProvider.sessionsRoot(this))
            .filter { it.csv != null || it.isAutocross }
        if (sessions.isEmpty()) {
            if (!quietIfEmpty) message("No recorded session CSVs yet. Stop logging to finalize a session, then try again.")
            return false
        }
        AlertDialog.Builder(this)
            .setTitle("Analyze recorded session")
            .setItems(sessions.map { it.displayName }.toTypedArray()) { _, index ->
                sessionDir = sessions[index].dir
                sessionError = null
                preferredRefId = null
                lastReport = null
                lastLaps = emptyList()
                updateButtons()
                refresh()
            }
            .setNeutralButton("IMPORT CSV") { _, _ -> pickFiles() }
            .setNegativeButton("Cancel", null)
            .show()
        return true
    }

    // SAF import

    private fun pickFiles() {
        if (busy) return
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "text/csv"
            putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
        }
        try {
            startActivityForResult(intent, REQUEST_PICK)
        } catch (error: Exception) {
            typeFallback(intent)
        }
    }

    /** Some pickers reject text/csv; retry once with a wildcard type. */
    private fun typeFallback(intent: Intent) {
        try {
            startActivityForResult(Intent(intent).setType("*/*"), REQUEST_PICK)
        } catch (error: Exception) {
            message("No file picker available: ${error.message}")
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQUEST_PICK || resultCode != RESULT_OK || data == null) return
        val uris = ArrayList<Uri>()
        data.clipData?.let { clip -> for (i in 0 until clip.itemCount) uris += clip.getItemAt(i).uri }
        if (uris.isEmpty()) data.data?.let(uris::add)
        if (uris.isEmpty()) return
        uiStatus = "Importing ${uris.size} file${if (uris.size == 1) "" else "s"}..."
        updateBusy(true)
        val gen = ++generation
        thread(name = "sector-import") {
            // Resolve display names on the background thread; labels only.
            val labeled = uris.map { it to displayName(it) }
            // Append: previous selection is recopied ahead of the new files and
            // stays current if any new copy fails.
            val result = runCatching {
                AnalysisStore.appendFiles(importRoot, labeled.map { it.second }) { index ->
                    contentResolver.openInputStream(labeled[index].first)
                        ?: throw java.io.FileNotFoundException("Cannot open ${labeled[index].second}")
                }
            }
            runOnUiThread {
                if (gen != generation || gone) return@runOnUiThread
                updateBusy(false)
                result.fold(
                    { dir ->
                        sessionDir = null
                        sessionError = null
                        importDir = dir
                        updateButtons()
                        refresh()
                    },
                    { error ->
                        uiStatus = "Import failed; previous selection kept."
                        message(error.message ?: "Could not import the selected files.")
                    }
                )
            }
        }
    }

    private fun displayName(uri: Uri): String =
        runCatching {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { cursor ->
                    if (cursor.moveToFirst()) cursor.getString(0) else null
                }
        }.getOrNull() ?: uri.lastPathSegment?.substringAfterLast('/') ?: "imported.csv"

    private fun confirmClear() {
        if (busy || (importDir == null && lastLaps.isEmpty())) return
        AlertDialog.Builder(this)
            .setTitle("Clear loaded laps?")
            .setMessage("All imported analysis copies are deleted from the app's " +
                "analysis folder; the original files are untouched.")
            .setPositiveButton("CLEAR") { _, _ -> clearSelection() }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun clearSelection() {
        // Folder deletion can be slow on large imports: do it off the UI thread.
        updateBusy(true)
        val gen = ++generation
        thread(name = "sector-clear") {
            runCatching { AnalysisStore.clearAll(importRoot) }
            runOnUiThread {
                if (gen != generation || gone) return@runOnUiThread
                updateBusy(false)
                importDir = null
                lastReport = null
                lastLaps = emptyList()
                uiStatus = "Selection cleared."
                renderResults()
            }
        }
    }

    // Load + analyze (background, generation-guarded)

    private fun refresh() {
        if (busy) return
        sessionError?.let {
            uiStatus = it
            renderResults()
            return
        }
        val session = sessionDir
        if (session == null && importDir == null &&
            AnalysisStore.current(importRoot) == null) {
            uiStatus = "Choose RECORDED SESSIONS to analyze a log, or ADD FILES to import lap CSVs."
            renderResults()
            return
        }
        uiStatus = "Analyzing..."
        updateBusy(true)
        val gen = ++generation
        thread(name = "sector-analysis") {
            val outcome = runCatching {
                if (session != null) {
                    @Suppress("USELESS_CAST")
                    (null as File?) to (SectorTelemetry.readSession(session) to emptyList<String>())
                } else {
                    // Read the latest pointer and files under the store lock so a
                    // concurrent clear or append cannot swap files mid-read; the
                    // worker also picks up selections imported after screen open.
                    AnalysisStore.locked {
                        val dir = AnalysisStore.current(importRoot)
                            ?: throw IllegalStateException(
                                "No imported lap files found; use ADD FILES to import CSV logs.")
                        val entries = AnalysisStore.readIndex(dir)
                        if (entries.isEmpty()) {
                            throw IllegalStateException(
                                "No imported lap files found; use ADD FILES to import CSV logs.")
                        }
                        val laps = ArrayList<TelemetryLap>()
                        val loadWarnings = ArrayList<String>()
                        for (entry in entries) {
                            try {
                                entry.file(dir).bufferedReader().use { reader ->
                                    laps += SectorTelemetry.readRaceChrono(reader, entry.fileName, entry.label)
                                }
                            } catch (error: Exception) {
                                loadWarnings += "${entry.label}: ${error.message ?: error.javaClass.simpleName}"
                            }
                        }
                        if (laps.isEmpty()) {
                            throw IllegalArgumentException(
                                "None of the imported files could be read as lap telemetry. " +
                                    loadWarnings.joinToString(" "))
                        }
                        dir to (laps.toList() to loadWarnings.toList())
                    }
                }
            }
            val report = outcome.mapCatching { (_, payload) ->
                SectorAnalysis.analyze(payload.first, preferredRefId,
                    session?.let { AutocrossSession.loadCourse(it) }?.sectors)
                    .also { r -> session?.let { persistSectors(it, r) } }
            }
            runOnUiThread {
                if (gen != generation || gone) return@runOnUiThread
                updateBusy(false)
                outcome.fold(
                    { (dir, payload) ->
                        val (laps, loadWarnings) = payload
                        lastLaps = laps
                        importDir = dir
                        report.fold(
                            { lastReport = it; uiStatus = "" },
                            { error ->
                                lastReport = null
                                uiStatus = "Analysis failed: ${error.message ?: error.javaClass.simpleName}"
                            }
                        )
                        if (laps.isEmpty()) {
                            lastReport = null
                            uiStatus = "No completed runs with finalized telemetry yet; " +
                                "finish/close a run, then refresh."
                        }
                        renderResults(loadWarnings)
                    },
                    { error ->
                        lastLaps = emptyList()
                        lastReport = null
                        uiStatus = "Cannot analyze this source."
                        renderResults()
                        message(error.message ?: "Unsupported telemetry file.")
                    }
                )
            }
        }
    }

    /**
     * Learn sectors into the track: when a session's course has no stored
     * split gates and auto-detection produced them, write the gates back to
     * the session's course.txt and the matching saved track so every future
     * session on this track gets the same sectors.
     */
    private fun persistSectors(dir: File, report: SectorReport) {
        if (report.generatedGates.isEmpty()) return
        val course = AutocrossSession.loadCourse(dir) ?: return
        if (course.sectors.isNotEmpty()) return
        val sectorLines = AutocrossSession.courseText(course.copy(sectors = report.generatedGates))
            .lines().filter { it.startsWith("sector_") }
        File(dir, AutocrossSession.COURSE_FILE).appendText(sectorLines.joinToString("\n") + "\n")
        TrackStore.list(filesDir).firstOrNull { t ->
            t.course.sectors.isEmpty() &&
                SectorAnalysis.meters(t.course.start.center, course.start.center) < 30 &&
                SectorAnalysis.meters(t.course.finish.center, course.finish.center) < 30
        }?.let { track ->
            track.file.writeText(
                AutocrossSession.courseText(track.course.copy(sectors = report.generatedGates)))
        }
    }

    /** RaceChrono-style: choose which lap defines sector gates and best-lap deltas. */
    private fun pickReferenceLap() {
        if (busy || lastLaps.isEmpty()) { message("Load a session first."); return }
        // Annotate each choice with its duration so picking the fastest or the
        // last lap does not require memorizing numbers. Best/last get markers.
        val durations = lastReport?.laps?.associate { it.lapId to it.durationSeconds } ?: emptyMap()
        val bestId = lastReport?.laps
            ?.filter { it.durationSeconds != null }?.minByOrNull { it.durationSeconds!! }?.lapId
        val items = lastLaps.mapIndexed { index, lap ->
            val duration = durations[lap.id]
            val marks = buildString {
                if (lap.id == bestId) append(" ★ BEST")
                if (index == lastLaps.lastIndex) append(" • LAST")
                if (lap.id == lastReport?.referenceLapId) append(" ✓")
            }
            "${lap.label} — ${SectorFormat.seconds(duration)}$marks"
        }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Reference lap")
            .setItems(items) { _, index ->
                preferredRefId = lastLaps[index].id
                refresh()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    // Rendering

    private fun renderResults(extraWarnings: List<String> = emptyList()) {
        tableBox.removeAllViews()
        val report = lastReport
        if (report == null || lastLaps.isEmpty()) {
            uiWarnings = extraWarnings.takeIf { it.isNotEmpty() }
                ?.let { "Warnings:\n" + it.joinToString("\n") } ?: ""
            summary.text = ""
            mapView.setLaps(emptyList())
            return
        }
        mapView.setLaps(lastLaps)
        val refLabel = report.laps.firstOrNull { it.lapId == report.referenceLapId }?.label
            ?: report.laps.firstOrNull()?.label ?: "--"
        val bestLap = report.laps.firstOrNull { it.durationSeconds == report.bestLapSeconds }
        val recordedSegment = sessionDir?.let { !SessionStore.info(it).isAutocross } == true
        summary.text = "Reference: $refLabel  |  " +
            (if (recordedSegment) "Recorded duration: " else "Best complete lap: ") +
            (bestLap?.let { "${SectorFormat.seconds(it.durationSeconds)} (${it.label})" } ?: "--") +
            "\nTheoretical best: ${SectorFormat.seconds(report.theoreticalBestSeconds)}" +
            "  |  ${report.laps.size} " + (if (recordedSegment) "segment" else "lap") +
            (if (report.laps.size == 1) "" else "s") +
            "  |  ${report.sectors.size} fixed sector${if (report.sectors.size == 1) "" else "s"}" +
            lastLaps.mapIndexed { index, lap -> lapStats(index + 1, lap) }.joinToString("")

        when (mode) {
            Mode.SECTORS -> {
                val bestBySector = report.bests.associateBy { it.sectorIndex }
                tableBox.addView(headerRow(report, bestLap))
                for (sector in report.sectors) {
                    tableBox.addView(sectorRow(sector, report.laps, bestBySector[sector.index]))
                }
            }
            Mode.SUMMARY -> summaryRows(report, bestLap)
            Mode.SPLITS -> splitRows(report, bestLap)
            Mode.CHANNELS -> channelRows()
            Mode.COACH -> coachRows()
        }

        val allWarnings = buildList {
            addAll(extraWarnings)
            addAll(report.warnings)
            report.laps.forEach { lap -> lap.warnings.forEach { add("${lap.label}: $it") } }
            lastLaps.forEach { lap -> lap.warnings.forEach { add("${lap.label}: $it") } }
        }.distinct()
        uiWarnings = buildString {
            if (report.insights.isNotEmpty()) {
                append("Insights:\n")
                append(report.insights.joinToString("\n"))
            }
            if (allWarnings.isNotEmpty()) {
                if (isNotEmpty()) append("\n\n")
                append("Warnings:\n")
                append(allWarnings.joinToString("\n"))
            }
        }
    }

    /** Per-lap headline stats: top speed, average, peak |G|, distance. */
    private fun lapStats(number: Int, lap: TelemetryLap): String {
        val top = lap.samples.mapNotNull { it.speedMps }.maxOrNull()
        val last = lap.samples.lastOrNull()
        val avg = last?.takeIf { it.timeSeconds > 0 }?.let { it.distanceMeters / it.timeSeconds }
        val latG = lap.samples.mapNotNull { it.lateralG }.maxOfOrNull { kotlin.math.abs(it) }
        val lonG = lap.samples.mapNotNull { it.longitudinalG }.maxOfOrNull { kotlin.math.abs(it) }
        fun kmh(v: Double?) = v?.let { String.format(Locale.US, "%.1f", it * 3.6) } ?: "--"
        fun g(v: Double?) = v?.let { String.format(Locale.US, "%.2f", it) } ?: "--"
        return "\nLap $number: top ${kmh(top)} km/h | avg ${kmh(avg)} km/h | " +
            "peak lat ${g(latG)} g | peak long ${g(lonG)} g | " +
            (last?.let { String.format(Locale.US, "%.2f", it.distanceMeters / 1000) } ?: "--") + " km"
    }

    /** Column headers: each lap's label and its total time; ref/best lap tagged. */
    private fun headerRow(report: SectorReport, bestLap: LapSectorResult?): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val lapWidth = lapColumnWidth(report.laps.size, dp(92))
        row.addView(cell("SECTOR\nreference m", cream, bold = true),
            LinearLayout.LayoutParams(dp(92), LinearLayout.LayoutParams.WRAP_CONTENT))
        report.laps.forEachIndexed { index, lap ->
            val tag = buildString {
                if (lap.lapId == report.referenceLapId) append(" REF")
                if (bestLap != null && lap.lapId == bestLap.lapId) append(" BEST LAP")
            }
            // Sequential comparison ID keeps laps sharing a lap number distinct.
            row.addView(cell("${index + 1}: ${lap.label}$tag\n${SectorFormat.seconds(lap.durationSeconds)}",
                if (tag.isEmpty()) cream else good, bold = true).apply {
                contentDescription = "Lap ${index + 1}: ${lap.label}, " +
                    SectorFormat.seconds(lap.durationSeconds) + tag.trim()
            },
                LinearLayout.LayoutParams(lapWidth, LinearLayout.LayoutParams.WRAP_CONTENT)
                    .apply { leftMargin = dp(4) })
        }
        return row
    }

    private fun sectorRow(
        sector: SectorDefinition,
        laps: List<LapSectorResult>,
        best: SectorBest?
    ): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setOnClickListener { showSectorDetail(sector, laps, best) }
        }
        val bounds = String.format(Locale.US, "%s\n%.0f–%.0f m",
            sector.label, sector.startDistanceM, sector.endDistanceM)
        val lapWidth = lapColumnWidth(laps.size, dp(92))
        row.addView(cell(bounds, cream, bold = true),
            LinearLayout.LayoutParams(dp(92), LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(2) })
        for (lap in laps) {
            val metrics = lap.sectors.firstOrNull { it.sectorIndex == sector.index }
            val isBest = best != null && best.lapId == lap.lapId
            val text = SectorFormat.seconds(metrics?.timeSeconds) + "\n" +
                (if (isBest) "winner" else SectorFormat.deltaSeconds(metrics?.timeSeconds, best?.timeSeconds))
            row.addView(cell(text, if (isBest) good else muted, bold = isBest),
                LinearLayout.LayoutParams(lapWidth, LinearLayout.LayoutParams.WRAP_CONTENT)
                    .apply { leftMargin = dp(4); topMargin = dp(2) })
        }
        return row
    }

    /** RaceChrono "Summary" mode: time, delta vs best, distance, top speed per lap. */
    private fun summaryRows(report: SectorReport, bestLap: LapSectorResult?) {
        val total = resources.displayMetrics.widthPixels - dp(32)
        val firstWidth = (total * 0.28f).toInt()
        val restWidth = (total - firstWidth - dp(4) * 4) / 4
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        listOf("LAP", "TIME", "Δ BEST", "DIST", "TOP km/h").forEachIndexed { i, t ->
            row.addView(cell(t, cream, bold = true), LinearLayout.LayoutParams(
                if (i == 0) firstWidth else restWidth, LinearLayout.LayoutParams.WRAP_CONTENT)
                .apply { if (i > 0) leftMargin = dp(4) })
        }
        tableBox.addView(row)
        for (lap in report.laps) {
            val tele = lastLaps.firstOrNull { it.id == lap.lapId }
            val r = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            val delta = if (bestLap != null && lap.lapId != bestLap.lapId)
                SectorFormat.deltaSeconds(lap.durationSeconds, bestLap.durationSeconds) else ""
            val values = listOf(lap.label, SectorFormat.seconds(lap.durationSeconds), delta,
                tele?.samples?.lastOrNull()?.let { String.format(Locale.US, "%.0f m", it.distanceMeters) } ?: "--",
                tele?.samples?.mapNotNull { it.speedMps }?.maxOrNull()
                    ?.let { String.format(Locale.US, "%.1f", it * 3.6) } ?: "--")
            values.forEachIndexed { i, v ->
                r.addView(cell(v, if (lap.lapId == bestLap?.lapId) good else cream),
                    LinearLayout.LayoutParams(if (i == 0) firstWidth else restWidth,
                        LinearLayout.LayoutParams.WRAP_CONTENT)
                        .apply { if (i > 0) leftMargin = dp(4); topMargin = dp(2) })
            }
            tableBox.addView(r)
        }
    }

    /** RaceChrono "Splits" mode: cumulative time at each sector end. */
    private fun splitRows(report: SectorReport, bestLap: LapSectorResult?) {
        tableBox.addView(headerRow(report, bestLap))
        val lapWidth = lapColumnWidth(report.laps.size, dp(92))
        for (sector in report.sectors) {
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            row.addView(cell("Split ${sector.index + 1}\n@ ${"%.0f".format(sector.endDistanceM)} m", cream, bold = true),
                LinearLayout.LayoutParams(dp(92), LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(2) })
            for (lap in report.laps) {
                val cumulative = lap.sectors
                    .filter { it.sectorIndex <= sector.index }
                    .mapNotNull { it.timeSeconds }.sum().takeIf { lap.sectors.isNotEmpty() }
                val text = SectorFormat.seconds(cumulative) + "\n" +
                    SectorFormat.deltaSeconds(cumulative, bestLap?.let { b ->
                        b.sectors.filter { it.sectorIndex <= sector.index }.mapNotNull { it.timeSeconds }.sum()
                    })
                row.addView(cell(text, if (lap.lapId == bestLap?.lapId) good else muted,
                    bold = lap.lapId == bestLap?.lapId),
                    LinearLayout.LayoutParams(lapWidth, LinearLayout.LayoutParams.WRAP_CONTENT)
                        .apply { leftMargin = dp(4); topMargin = dp(2) })
            }
            tableBox.addView(row)
        }
    }

    /** RaceChrono channel mode: max / min / avg of recorded channels per lap. */
    private fun channelRows() {
        data class C(val label: String, val get: (TelemetryPoint) -> Double?)
        val channels = listOf(
            C("speed km/h") { it.speedMps?.times(3.6) },
            C("lateral G") { it.lateralG },
            C("longitudinal G") { it.longitudinalG },
            C("pedal %") { it.pedalPercent })
        val lapWidth = lapColumnWidth(lastLaps.size, dp(92))
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        row.addView(cell("CHANNEL", cream, bold = true),
            LinearLayout.LayoutParams(dp(92), LinearLayout.LayoutParams.WRAP_CONTENT))
        lastLaps.forEach {
            row.addView(cell(it.label, cream, bold = true),
                LinearLayout.LayoutParams(lapWidth, LinearLayout.LayoutParams.WRAP_CONTENT)
                    .apply { leftMargin = dp(4) })
        }
        tableBox.addView(row)
        for (c in channels) {
            for (stat in listOf("max", "avg", "min")) {
                val r = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
                r.addView(cell("${c.label}\n$stat", muted),
                    LinearLayout.LayoutParams(dp(92), LinearLayout.LayoutParams.WRAP_CONTENT))
                for (lap in lastLaps) {
                    val vs = lap.samples.mapNotNull(c.get)
                    val v = when (stat) {
                        "max" -> vs.maxOrNull(); "min" -> vs.minOrNull()
                        else -> if (vs.isEmpty()) null else vs.average()
                    }
                    r.addView(cell(v?.let { String.format(Locale.US, "%.1f", it) } ?: "--", cream),
                        LinearLayout.LayoutParams(lapWidth, LinearLayout.LayoutParams.WRAP_CONTENT)
                            .apply { leftMargin = dp(4); topMargin = dp(2) })
                }
                tableBox.addView(r)
            }
        }
    }


    // ---------- Coach ----------

    /** Tracks the analysis generation the coach report was built from. */
    private var coachGen = -1

    private fun sessionType(): String =
        sessionDir?.let { if (SessionStore.info(it).isAutocross) "autocross" else "track" } ?: "imported"

    /** The car named in the session metadata, matched against stored profiles. */
    private fun resolveCarProfile(session: File?): CarProfile? {
        val dir = session ?: return null
        val carName = runCatching {
            File(dir, "session.txt").readLines()
                .firstOrNull { it.startsWith("car=") }?.removePrefix("car=")?.trim()
        }.getOrNull() ?: return null
        if (carName.isEmpty()) return null
        val root = getExternalFilesDir(null) ?: filesDir
        return CarStore.list(root).firstOrNull { it.name == carName }?.profile
    }

    /**
     * Generates (or reuses) the coach report. Everything heavy runs on a
     * background thread: fact computation, model loading, and generation.
     */
    private fun ensureCoachReport() {
        val report = lastReport ?: return
        val laps = lastLaps
        if (laps.isEmpty() || coachBusy) return
        if (coachReport != null && coachGen == generation) return
        coachBusy = true
        val gen = generation
        thread(name = "coach-report") {
            try {
                val session = sessionDir
                val entries = session?.let { SetupLog.read(SetupLog.file(it)) } ?: emptyList()
                val profile = resolveCarProfile(session)
                val facts = CoachFacts.build(report, laps, entries, profile)
                val candidates = Coach.rank(CoachRules.evaluate(facts))
                val tier = CoachRuntime.resolveTier(this)
                val input = CoachOrchestrator.Input(facts, candidates, profile, entries, tier, sessionType())
                val cached = session?.let { CoachStore.readReport(it) }
                val result = if (CoachStore.fresh(cached, input)) {
                    cached!!
                } else {
                    val model = CoachRuntime.model(this)
                    // First-load benchmark: measures speed for the tier-downgrade
                    // decision and records peak memory for pre-generation checks.
                    if (model != null) {
                        val rootDir = getExternalFilesDir(null)
                        val installed = rootDir?.let { ModelStore.installed(it) }
                        if (rootDir != null && installed != null &&
                            ModelStore.peakRss(rootDir, installed.id) == null) {
                            val gpu = ModelCatalog.forId(installed.id)?.gpu == true &&
                                CoachRuntime.gpuProven(this)
                            CoachRuntime.benchmark(this, model, gpu)
                        }
                    }
                    val generated = kotlinx.coroutines.runBlocking {
                        CoachOrchestrator.generate(input, model)
                    }
                    session?.let { CoachStore.writeReport(it, generated) }
                    generated
                }
                runOnUiThread {
                    if (gen != generation || gone) return@runOnUiThread
                    coachBusy = false
                    coachReport = result
                    coachInput = input
                    coachGen = gen
                    coachStatus = ""
                    session?.let { dir ->
                        chatLog = CoachStore.readChat(dir).map { it.question to it.answer }
                    }
                    renderResults()
                }
            } catch (error: Exception) {
                runOnUiThread {
                    if (gen != generation || gone) return@runOnUiThread
                    coachBusy = false
                    coachStatus = "Coach failed: ${error.message ?: error.javaClass.simpleName}"
                    renderResults()
                }
            }
        }
    }

    private fun coachText(text: String, bold: Boolean = false) = TextView(this).apply {
        this.text = text
        textSize = 12f
        setTextColor(cream)
        CockpitStyle.typography(this, bold, false)
        setPadding(dp(10), dp(8), dp(10), dp(8))
    }

    private fun coachCard(card: CoachOrchestrator.ReportCard): View {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(panel)
            setPadding(dp(10), dp(8), dp(10), dp(8))
        }
        val titleColor = if (card.cat == "SETUP") accent else cream
        box.addView(TextView(this).apply {
            text = card.title
            textSize = 13f
            setTextColor(titleColor)
            CockpitStyle.typography(this, true, false)
        })
        box.addView(TextView(this).apply {
            text = card.body
            textSize = 12f
            setTextColor(if (card.fallback) muted else cream)
            setPadding(0, dp(4), 0, 0)
        })
        card.change?.takeIf { card.cat == "SETUP" }?.let { change ->
            box.addView(TextView(this).apply {
                text = change
                textSize = 12f
                setTextColor(accent)
                CockpitStyle.typography(this, true, true)
                setPadding(0, dp(4), 0, 0)
            })
            if (sessionDir != null && card.adj != null) {
                box.addView(actionButton("MARK APPLIED").apply {
                    setOnClickListener { markApplied(card) }
                })
            }
        }
        return box
    }

    /** Records a setup card's change in setup.csv at the next run number. */
    private fun markApplied(card: CoachOrchestrator.ReportCard) {
        val dir = sessionDir ?: return
        val change = card.change ?: return
        val adj = card.adj ?: return
        val after = change.substringAfter("->", "").trim()
        val tokens = after.split(Regex("\\s+"))
        val value = tokens.firstOrNull()?.toDoubleOrNull()
        if (value == null) { message("Cannot parse the new value from '" + change + "'."); return }
        val unit = tokens.drop(1).joinToString(" ")
        val input = coachInput ?: return
        val nextRun = (input.facts.runs.maxOfOrNull { it.run } ?: 0) + 1
        SetupLog.append(SetupLog.file(dir), listOf(
            SetupLog.Entry(nextRun, SetupLog.Kind.SETUP, adj,
                value.toString().removeSuffix(".0"), unit, "user", "marked applied")))
        message("Recorded: " + change + " (applies from run " + nextRun + ").")
        coachGen = -1
        coachReport = null
        renderResults()
    }

    private fun coachRows() {
        if (coachBusy) {
            tableBox.addView(coachText(if (CoachRuntime.resolveTier(this).hasModel)
                "The coach model is analyzing the session (first load can take a minute)..."
            else "Preparing the coaching report..."))
            return
        }
        if (coachStatus.isNotEmpty()) {
            tableBox.addView(coachText(coachStatus))
        }
        val report = coachReport
        if (report == null) {
            if (coachStatus.isEmpty()) tableBox.addView(coachText("Preparing the coaching report..."))
            ensureCoachReport()
            return
        }
        val tier = CoachRuntime.resolveTier(this)
        if (!tier.hasModel) {
            tableBox.addView(coachText("Rule-based tips. " + CoachRuntime.selection(this).reason))
        }
        tableBox.addView(coachText(report.summary, bold = true))
        report.cards.forEach { card ->
            tableBox.addView(coachCard(card), LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6) })
        }
        if (report.cards.isEmpty()) {
            tableBox.addView(coachText("No coaching points detected yet. More complete runs will help."))
        }
        chatRows()
        promptRows()
        if (coachGen != generation) ensureCoachReport()
    }

    /** Copy-to-clipboard access to the exact prompt/raw output for frontier-model comparison. */
    private fun promptRows() {
        val input = coachInput ?: return
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        fun copyButton(label: String, text: () -> String?) {
            row.addView(Button(this).apply {
                this.text = label
                textSize = 10f
                CockpitStyle.typography(this, true, true)
                setOnClickListener {
                    val body = text()
                    if (body.isNullOrEmpty()) message("Nothing to copy yet.")
                    else {
                        (getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager)
                            .setPrimaryClip(android.content.ClipData.newPlainText(label, body))
                        message("$label copied — paste it into your model.")
                    }
                }
            }, LinearLayout.LayoutParams(0, -2, 1f).apply {
                if (row.childCount > 0) leftMargin = dp(6); topMargin = dp(6)
            })
        }
        copyButton("COPY PROMPT") {
            runCatching { CoachOrchestrator.promptText(input) }.getOrNull()
        }
        copyButton("COPY RAW OUTPUT") { coachReport?.modelRaw }
        tableBox.addView(row)
    }

    private fun chatRows() {
        if (coachInput == null) return
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(panel)
            setPadding(dp(10), dp(8), dp(10), dp(8))
        }
        box.addView(TextView(this).apply {
            text = "ASK ABOUT THIS SESSION"
            textSize = 11f
            setTextColor(muted)
            CockpitStyle.typography(this, true, false)
        })
        for (pair in chatLog) {
            box.addView(TextView(this).apply {
                text = "You: " + pair.first
                textSize = 12f
                setTextColor(cream)
                setPadding(0, dp(6), 0, 0)
            })
            box.addView(TextView(this).apply {
                text = pair.second
                textSize = 12f
                setTextColor(muted)
                setPadding(dp(8), dp(2), 0, 0)
            })
        }
        val entry = android.widget.EditText(this).apply {
            hint = "e.g. where should I brake later?"
            textSize = 12f
            setTextColor(cream)
            setHintTextColor(muted)
        }
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        row.addView(entry, LinearLayout.LayoutParams(0, -2, 1f).apply { topMargin = dp(6) })
        row.addView(actionButton("SEND").apply {
            setOnClickListener {
                val question = entry.text.toString().trim()
                if (question.isNotEmpty()) {
                    entry.text.clear()
                    askCoach(question)
                }
            }
        }, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(6); leftMargin = dp(6) })
        box.addView(row)
        tableBox.addView(box, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
    }

    private fun askCoach(question: String) {
        val input = coachInput ?: return
        if (chatBusy) return
        chatBusy = true
        val gen = generation
        chatLog = chatLog + (question to "...")
        renderResults()
        thread(name = "coach-chat") {
            val answer = try {
                kotlinx.coroutines.runBlocking {
                    CoachChat.answer(question, input, coachReport?.summary ?: "", CoachRuntime.model(this@SectorAnalysisActivity))
                }
            } catch (error: Exception) {
                CoachChat.Answer(CoachPrompts.CANT_TELL, model = false)
            }
            runOnUiThread {
                if (gen != generation || gone) return@runOnUiThread
                chatBusy = false
                chatLog = chatLog.dropLast(1) + (question to answer.text)
                sessionDir?.let {
                    CoachStore.appendChat(it, CoachStore.ChatTurn(question, answer.text,
                        System.currentTimeMillis(), answer.model))
                }
                renderResults()
            }
        }
    }

    private fun cell(text: String, color: Int, bold: Boolean = false) =
        TextView(this).apply {
            this.text = text
            textSize = 11f
            setTextColor(color)
            gravity = Gravity.CENTER
            CockpitStyle.typography(this,bold,true)
            background = rounded(panel)
        }

    private fun showSectorDetail(
        sector: SectorDefinition,
        laps: List<LapSectorResult>,
        best: SectorBest?
    ) {
        val text = buildString {
            append("Sector bounds (reference lap): ")
            append(String.format(Locale.US, "%.1f–%.1f m\n\n",
                sector.startDistanceM, sector.endDistanceM))
            for (lap in laps) {
                append(lap.label)
                if (best != null && best.lapId == lap.lapId) append("  (sector winner)")
                append('\n')
                val metrics = lap.sectors.firstOrNull { it.sectorIndex == sector.index }
                if (metrics == null) {
                    append("  --\n")
                } else {
                    for ((metricLabel, value) in SectorFormat.metricRows(metrics)) {
                        append(String.format(Locale.US, "  %-26s %s\n", metricLabel, value))
                    }
                    append(String.format(Locale.US, "  %-26s %s\n", "vs sector best",
                        SectorFormat.deltaSeconds(metrics.timeSeconds, best?.timeSeconds)))
                }
                append('\n')
            }
            append("Speeds km/h. Sector bounds are along the reference lap; per-lap " +
                "event distances (apex, braking point, acceleration onset, gas pickup, " +
                "full pedal) are along each lap's own distance. Braking point is a " +
                "GPS-derived proxy; '--' means unavailable data or no qualifying event observed.")
        }
        AlertDialog.Builder(this)
            .setTitle("Sector ${sector.label}")
            .setView(ScrollView(this).apply {
                addView(TextView(this@SectorAnalysisActivity).apply {
                    this.text = text
                    textSize = 11f
                    setTextColor(cream)
                    typeface = Typeface.create(oxanium, Typeface.NORMAL)
                    setPadding(dp(12), dp(4), dp(12), dp(4))
                })
            })
            .setPositiveButton("OK", null)
            .show()
    }

    // Style helpers (same palette as MainActivity)

    private fun message(text: String) =
        AlertDialog.Builder(this).setMessage(text).setPositiveButton("OK", null).show()

    private fun label(text: String, sp: Int, color: Int, heading: Boolean = false) =
        TextView(this).apply {
            this.text = text
            textSize = sp.toFloat()
            setTextColor(color)
            gravity = Gravity.CENTER_VERTICAL
            CockpitStyle.typography(this,heading,text.any { it.isDigit() })
        }

    private fun actionButton(text: String) = PressFeedbackButton(this).apply {
        this.text = text
        textSize = 11f
        setTextColor(cream)
        isAllCaps = false
        setPadding(dp(4), 0, dp(4), 0)
    }

    private fun rounded(color: Int) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(12).toFloat()
        setStroke(dp(1),cockpit.outline)
    }

    private fun rowHeight(height: Int) = LinearLayout.LayoutParams(-1, dp(height))
    private fun dp(value: Int) = (value * resources.displayMetrics.density + 0.5f).toInt()

    /**
     * Width of a per-lap table column in px: the screen width minus the page
     * padding, label column and inter-column margins, shared evenly between
     * laps. Floored so very lap-heavy sessions scroll horizontally instead of
     * crushing columns into unreadability.
     */
    private fun lapColumnWidth(lapCount: Int, labelWidth: Int): Int {
        val margins = dp(4) * lapCount
        val available = resources.displayMetrics.widthPixels - dp(32) - labelWidth - margins
        return maxOf(dp(72), available / lapCount.coerceAtLeast(1))
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        preferredRefId?.let { outState.putString("reference_lap",it) }
        sessionDir?.let { outState.putString(STATE_SESSION_NAME, it.name) }
        sessionError?.let { outState.putString(STATE_SESSION_NAME, "") }
    }

    override fun onDestroy() {
        // Invalidate in-flight import/analysis callbacks so they never touch a
        // destroyed activity; the generation bump alone is enough since every
        // callback checks it (plus isFinishing/isDestroyed) first.
        generation++
        super.onDestroy()
    }

    companion object {
        /** Session folder *name* (never a path) under the sessions root. */
        const val EXTRA_SESSION_NAME = "com.citius.extra.SESSION_NAME"
        private const val STATE_SESSION_NAME = "session_name"
        private const val REQUEST_PICK = 41

        fun intent(context: Context, sessionName: String? = null) =
            Intent(context, SectorAnalysisActivity::class.java).apply {
                if (sessionName != null) putExtra(EXTRA_SESSION_NAME, sessionName)
            }
    }
}
