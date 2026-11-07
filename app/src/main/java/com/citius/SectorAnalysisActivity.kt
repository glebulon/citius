package com.citius

import android.app.Activity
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
class SectorAnalysisActivity : Activity() {
    private val background = Color.rgb(17, 37, 35)
    private val panel = Color.rgb(28, 57, 53)
    private val cream = Color.rgb(247, 243, 227)
    private val muted = Color.rgb(168, 195, 184)
    private val accent = Color.rgb(232, 112, 69)
    private val good = Color.rgb(183, 232, 169)
    private val oxanium by lazy { resources.getFont(R.font.oxanium) }

    private val importRoot get() = File(filesDir, "analysis")
    private var sessionDir: File? = null
    private var sessionError: String? = null
    private var importDir: File? = null
    private var generation = 0
    private var busy = false
    private var lastReport: SectorReport? = null
    private var lastLaps: List<TelemetryLap> = emptyList()
    private var preferredRefId: String? = null
    private var mode = Mode.SECTORS

    private enum class Mode(val label: String) {
        SECTORS("sectors"), SUMMARY("summary"), SPLITS("splits"), CHANNELS("channels");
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
        super.onCreate(savedInstanceState)
        buildScreen()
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
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(this@SectorAnalysisActivity.background)
            setPadding(dp(16), dp(10), dp(16), dp(12))
            fitsSystemWindows = true
        }
        setContentView(root)

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        root.addView(header, rowHeight(46))
        header.addView(label("Sector analysis", 24, cream, true),
            LinearLayout.LayoutParams(0, -1, 1f))
        val closeButton = actionButton("CLOSE").apply { background = rounded(panel) }
        closeButton.setOnClickListener { finish() }
        header.addView(closeButton, LinearLayout.LayoutParams(dp(80), dp(36)))

        status = label("", 11, muted)
        root.addView(status, rowHeight(24))
        summary = label("", 12, cream)
        summary.setLineSpacing(0f, 1.1f)
        root.addView(summary, LinearLayout.LayoutParams(-1, -2))

        sessionsButton = actionButton("RECORDED SESSIONS").apply {
            background = rounded(panel)
            setOnClickListener { showRecordedSessions() }
        }
        root.addView(sessionsButton, LinearLayout.LayoutParams(-1, dp(36)))

        val buttons = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        root.addView(buttons, LinearLayout.LayoutParams(-1, dp(40)).apply { topMargin = dp(4) })
        addButton = actionButton("ADD FILES")
        addButton.setOnClickListener { pickFiles() }
        clearButton = actionButton("CLEAR").apply { background = rounded(panel) }
        clearButton.setOnClickListener { confirmClear() }
        refreshButton = actionButton("REFRESH").apply { background = rounded(panel) }
        refreshButton.setOnClickListener { refresh() }
        buttons.addView(addButton, LinearLayout.LayoutParams(0, dp(32), 1f).apply { rightMargin = dp(6) })
        buttons.addView(clearButton, LinearLayout.LayoutParams(0, dp(32), 1f).apply { rightMargin = dp(6) })
        buttons.addView(refreshButton, LinearLayout.LayoutParams(0, dp(32), 1f))

        val tools = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        root.addView(tools, LinearLayout.LayoutParams(-1, dp(40)).apply { topMargin = dp(4) })
        val modeButton = actionButton("VIEW: $mode").apply { background = rounded(panel) }
        modeButton.setOnClickListener { mode = mode.next; modeButton.text = "VIEW: $mode"; renderResults() }
        val refButton = actionButton("REFERENCE LAP").apply { background = rounded(panel) }
        refButton.setOnClickListener { pickReferenceLap() }
        tools.addView(modeButton, LinearLayout.LayoutParams(0, dp(32), 1f).apply { rightMargin = dp(6) })
        tools.addView(refButton, LinearLayout.LayoutParams(0, dp(32), 1f))

        notes = label("", 10, muted)
        root.addView(notes, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(4) })

        mapView = TrackMapView(this).apply { background = rounded(panel) }
        root.addView(mapView, LinearLayout.LayoutParams(-1, dp(200)).apply { topMargin = dp(6) })

        tableBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        // Vertical scroll for many sectors inside horizontal scroll for many laps.
        val horizontal = HorizontalScrollView(this).apply { addView(tableBox) }
        val vertical = ScrollView(this).apply { addView(horizontal) }
        root.addView(vertical, LinearLayout.LayoutParams(-1, 0, 1f).apply { topMargin = dp(6) })

        warnings = label("", 10, accent)
        root.addView(ScrollView(this).apply { addView(warnings) },
            LinearLayout.LayoutParams(-1, dp(72)).apply { topMargin = dp(4) })
    }

    private fun updateButtons() {
        val sessionMode = sessionDir != null || sessionError != null
        addButton.text = if (sessionMode) "IMPORT CSV" else "ADD FILES"
        clearButton.visibility = if (sessionMode) View.GONE else View.VISIBLE
        notes.text = if (sessionMode && sessionDir?.let { !SessionStore.info(it).isAutocross } == true) {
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

    private fun setBusy(value: Boolean) {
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
        status.text = "Importing ${uris.size} file${if (uris.size == 1) "" else "s"}..."
        setBusy(true)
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
                setBusy(false)
                result.fold(
                    { dir ->
                        sessionDir = null
                        sessionError = null
                        importDir = dir
                        updateButtons()
                        refresh()
                    },
                    { error ->
                        status.text = "Import failed; previous selection kept."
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
        setBusy(true)
        val gen = ++generation
        thread(name = "sector-clear") {
            runCatching { AnalysisStore.clearAll(importRoot) }
            runOnUiThread {
                if (gen != generation || gone) return@runOnUiThread
                setBusy(false)
                importDir = null
                lastReport = null
                lastLaps = emptyList()
                status.text = "Selection cleared."
                renderResults()
            }
        }
    }

    // Load + analyze (background, generation-guarded)

    private fun refresh() {
        if (busy) return
        sessionError?.let {
            status.text = it
            renderResults()
            return
        }
        val session = sessionDir
        if (session == null && importDir == null &&
            AnalysisStore.current(importRoot) == null) {
            status.text = "Choose RECORDED SESSIONS to analyze a log, or ADD FILES to import lap CSVs."
            renderResults()
            return
        }
        status.text = "Analyzing..."
        setBusy(true)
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
                setBusy(false)
                outcome.fold(
                    { (dir, payload) ->
                        val (laps, loadWarnings) = payload
                        lastLaps = laps
                        importDir = dir
                        report.fold(
                            { lastReport = it; status.text = "" },
                            { error ->
                                lastReport = null
                                status.text = "Analysis failed: ${error.message ?: error.javaClass.simpleName}"
                            }
                        )
                        if (laps.isEmpty()) {
                            lastReport = null
                            status.text = "No completed runs with finalized telemetry yet; " +
                                "finish/close a run, then refresh."
                        }
                        renderResults(loadWarnings)
                    },
                    { error ->
                        lastLaps = emptyList()
                        lastReport = null
                        status.text = "Cannot analyze this source."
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
        AlertDialog.Builder(this)
            .setTitle("Reference lap")
            .setItems(lastLaps.map {
                it.label + if (it.id == lastReport?.referenceLapId) " (current)" else ""
            }.toTypedArray()) { _, index ->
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
            warnings.text = extraWarnings.takeIf { it.isNotEmpty() }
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
        }

        val allWarnings = buildList {
            addAll(extraWarnings)
            addAll(report.warnings)
            report.laps.forEach { lap -> lap.warnings.forEach { add("${lap.label}: $it") } }
            lastLaps.forEach { lap -> lap.warnings.forEach { add("${lap.label}: $it") } }
        }.distinct()
        warnings.text = buildString {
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
        row.addView(cell("SECTOR\nreference m", cream, bold = true),
            LinearLayout.LayoutParams(dp(92), dp(72)))
        report.laps.forEachIndexed { index, lap ->
            val tag = buildString {
                if (lap.lapId == report.referenceLapId) append(" REF")
                if (bestLap != null && lap.lapId == bestLap.lapId) append(" BEST LAP")
            }
            // Sequential comparison ID keeps laps sharing a lap number distinct.
            row.addView(cell("${index + 1}: ${lap.label}$tag\n${SectorFormat.seconds(lap.durationSeconds)}",
                if (tag.isEmpty()) cream else good, bold = true).apply {
                maxLines = 4
                ellipsize = android.text.TextUtils.TruncateAt.END
                contentDescription = "Lap ${index + 1}: ${lap.label}, " +
                    SectorFormat.seconds(lap.durationSeconds) + tag.trim()
            },
                LinearLayout.LayoutParams(dp(96), dp(72)).apply { leftMargin = dp(4) })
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
        row.addView(cell(bounds, cream, bold = true),
            LinearLayout.LayoutParams(dp(92), dp(44)).apply { topMargin = dp(2) })
        for (lap in laps) {
            val metrics = lap.sectors.firstOrNull { it.sectorIndex == sector.index }
            val isBest = best != null && best.lapId == lap.lapId
            val text = SectorFormat.seconds(metrics?.timeSeconds) + "\n" +
                (if (isBest) "winner" else SectorFormat.deltaSeconds(metrics?.timeSeconds, best?.timeSeconds))
            row.addView(cell(text, if (isBest) good else muted, bold = isBest),
                LinearLayout.LayoutParams(dp(96), dp(44)).apply { leftMargin = dp(4); topMargin = dp(2) })
        }
        return row
    }

    /** RaceChrono "Summary" mode: time, delta vs best, distance, top speed per lap. */
    private fun summaryRows(report: SectorReport, bestLap: LapSectorResult?) {
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        listOf("LAP", "TIME", "Δ BEST", "DIST", "TOP km/h").forEachIndexed { i, t ->
            row.addView(cell(t, cream, bold = true), LinearLayout.LayoutParams(
                if (i == 0) dp(120) else dp(76), dp(36)).apply { if (i > 0) leftMargin = dp(4) })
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
                    LinearLayout.LayoutParams(if (i == 0) dp(120) else dp(76), dp(40))
                        .apply { if (i > 0) leftMargin = dp(4); topMargin = dp(2) })
            }
            tableBox.addView(r)
        }
    }

    /** RaceChrono "Splits" mode: cumulative time at each sector end. */
    private fun splitRows(report: SectorReport, bestLap: LapSectorResult?) {
        tableBox.addView(headerRow(report, bestLap))
        for (sector in report.sectors) {
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            row.addView(cell("Split ${sector.index + 1}\n@ ${"%.0f".format(sector.endDistanceM)} m", cream, bold = true),
                LinearLayout.LayoutParams(dp(92), dp(44)).apply { topMargin = dp(2) })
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
                    LinearLayout.LayoutParams(dp(96), dp(44)).apply { leftMargin = dp(4); topMargin = dp(2) })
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
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        row.addView(cell("CHANNEL", cream, bold = true), LinearLayout.LayoutParams(dp(120), dp(36)))
        lastLaps.forEach {
            row.addView(cell(it.label, cream, bold = true).apply { maxLines = 3 },
                LinearLayout.LayoutParams(dp(120), dp(36)).apply { leftMargin = dp(4) })
        }
        tableBox.addView(row)
        for (c in channels) {
            for (stat in listOf("max", "avg", "min")) {
                val r = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
                r.addView(cell("${c.label}\n$stat", muted), LinearLayout.LayoutParams(dp(120), dp(40)))
                for (lap in lastLaps) {
                    val vs = lap.samples.mapNotNull(c.get)
                    val v = when (stat) {
                        "max" -> vs.maxOrNull(); "min" -> vs.minOrNull()
                        else -> if (vs.isEmpty()) null else vs.average()
                    }
                    r.addView(cell(v?.let { String.format(Locale.US, "%.1f", it) } ?: "--", cream),
                        LinearLayout.LayoutParams(dp(120), dp(40)).apply { leftMargin = dp(4); topMargin = dp(2) })
                }
                tableBox.addView(r)
            }
        }
    }

    private fun cell(text: String, color: Int, bold: Boolean = false) =
        TextView(this).apply {
            this.text = text
            textSize = 11f
            setTextColor(color)
            gravity = Gravity.CENTER
            typeface = Typeface.create(oxanium, if (bold) Typeface.BOLD else Typeface.NORMAL)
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
            typeface = Typeface.create(oxanium, if (heading) Typeface.BOLD else Typeface.NORMAL)
        }

    private fun actionButton(text: String) = Button(this).apply {
        this.text = text
        textSize = 11f
        setTextColor(cream)
        background = rounded(accent)
        isAllCaps = false
        setPadding(dp(4), 0, dp(4), 0)
    }

    private fun rounded(color: Int) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(8).toFloat()
    }

    private fun rowHeight(height: Int) = LinearLayout.LayoutParams(-1, dp(height))
    private fun dp(value: Int) = (value * resources.displayMetrics.density + 0.5f).toInt()

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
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
