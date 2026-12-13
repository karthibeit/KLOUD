package com.lagradost.cloudstream3.kloud

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.text.InputType
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Toast
import androidx.core.content.FileProvider
import androidx.preference.PreferenceManager
import com.lagradost.cloudstream3.R
import java.io.File
import org.json.JSONArray
import org.json.JSONObject

/**
 * Kloud custom scene skips: parent-marked skip ranges for
 * movies the databases (CringeMDB/Filmiway) have no scene
 * data for — most Tamil titles. Ranges are keyed by cleaned
 * title+year (same cleaning as the safety lookup), so the
 * same movie matches from any extension. Stored locally as
 * JSON in default SharedPreferences; survives app updates.
 * No descriptions are ever stored or shown — times only.
 *
 * Export/import JSON format:
 * {"version":1,"movies":[{"title":"Coolie","year":2025,
 *   "ranges":[[600,900]]}]}
 * Range times are seconds [start, end].
 */
object KloudCustomSkips {

    private const val PREF_CUSTOM_SKIPS = "kloud_custom_skips_json"

    data class Range(val startSec: Int, val endSec: Int)

    data class Entry(
        val title: String,
        val year: Int?,
        val ranges: List<Range>,
    ) {
        val display: String
            get() = if (year != null) "$title ($year)" else title
    }

    // ------------------------------------------------------------ storage

    private fun keyOf(title: String, year: Int?): String =
        "${KloudSafety.cleanTitle(title)}|${year ?: ""}"

    fun loadAll(context: Context): List<Entry> {
        val raw = PreferenceManager.getDefaultSharedPreferences(context)
            .getString(PREF_CUSTOM_SKIPS, null) ?: return emptyList()
        return try {
            parseEntries(JSONObject(raw))
        } catch (e: Exception) {
            emptyList()
        }
    }

    private fun parseEntries(root: JSONObject): List<Entry> {
        val movies = root.optJSONArray("movies") ?: return emptyList()
        val out = mutableListOf<Entry>()
        for (i in 0 until movies.length()) {
            val movie = movies.optJSONObject(i) ?: continue
            val rawTitle = movie.optString("title").trim()
            if (rawTitle.isEmpty()) continue
            val rawYear = if (movie.has("year") && !movie.isNull("year")) {
                movie.optInt("year").takeIf { it in 1900..2100 }
            } else {
                null
            }
            val cleaned = KloudSafety.cleanReleaseTitle(rawTitle, rawYear)
            val rangesJson = movie.optJSONArray("ranges") ?: JSONArray()
            val ranges = mutableListOf<Range>()
            for (j in 0 until rangesJson.length()) {
                val pair = rangesJson.optJSONArray(j) ?: continue
                val start = pair.optInt(0, -1)
                val end = pair.optInt(1, -1)
                if (start >= 0 && end > start) ranges.add(Range(start, end))
            }
            if (ranges.isNotEmpty()) {
                out.add(
                    Entry(cleaned.title, cleaned.year, mergeRanges(ranges))
                )
            }
        }
        // Merge duplicate title+year entries (import safety).
        return out.groupBy { keyOf(it.title, it.year) }
            .values.map { group ->
                Entry(
                    group[0].title, group[0].year,
                    mergeRanges(group.flatMap { it.ranges })
                )
            }
            .sortedBy { it.title.lowercase() }
    }

    private fun saveAll(context: Context, entries: List<Entry>) {
        PreferenceManager.getDefaultSharedPreferences(context)
            .edit()
            .putString(PREF_CUSTOM_SKIPS, exportJson(entries))
            .apply()
    }

    fun exportJson(entries: List<Entry> = emptyList()): String {
        val movies = JSONArray()
        for (entry in entries) {
            val ranges = JSONArray()
            for (range in entry.ranges) {
                ranges.put(
                    JSONArray().put(range.startSec).put(range.endSec)
                )
            }
            val movie = JSONObject()
                .put("title", entry.title)
                .put("ranges", ranges)
            if (entry.year != null) movie.put("year", entry.year)
            movies.put(movie)
        }
        return JSONObject()
            .put("version", 1)
            .put("movies", movies)
            .toString(2)
    }

    fun exportJson(context: Context): String = exportJson(loadAll(context))

    /**
     * Merge imported JSON into storage (dedupe overlaps).
     * Returns number of NEW ranges added, or -1 on invalid file.
     */
    fun importJson(context: Context, text: String): Int {
        val imported = try {
            parseEntries(JSONObject(text))
        } catch (e: Exception) {
            return -1
        }
        if (imported.isEmpty()) return -1
        val before = loadAll(context)
        val beforeCount = before.sumOf { it.ranges.size }
        val merged = (before + imported)
            .groupBy { keyOf(it.title, it.year) }
            .values.map { group ->
                Entry(
                    group[0].title, group[0].year,
                    mergeRanges(group.flatMap { it.ranges })
                )
            }
            .sortedBy { it.title.lowercase() }
        saveAll(context, merged)
        return merged.sumOf { it.ranges.size } - beforeCount
    }

    // ------------------------------------------------------------ ranges

    /** Sort + merge overlapping/touching ranges. */
    fun mergeRanges(ranges: List<Range>): List<Range> {
        val sorted = ranges.filter { it.endSec > it.startSec }
            .sortedBy { it.startSec }
        if (sorted.isEmpty()) return emptyList()
        val out = mutableListOf(sorted[0])
        for (range in sorted.drop(1)) {
            val last = out[out.lastIndex]
            if (range.startSec <= last.endSec) {
                out[out.lastIndex] = Range(
                    last.startSec, maxOf(last.endSec, range.endSec)
                )
            } else {
                out.add(range)
            }
        }
        return out
    }

    /**
     * Custom ranges for a title. Exact cleaned title+year wins;
     * when the year is unknown on either side, a unique
     * same-title entry matches. Ambiguous same-title entries
     * (remakes) never guess.
     */
    fun rangesFor(
        context: Context,
        rawTitle: String,
        rawYear: Int?,
    ): List<Range> {
        val cleaned = KloudSafety.cleanReleaseTitle(rawTitle, rawYear)
        val entries = loadAll(context)
        val exact = entries.firstOrNull {
            keyOf(it.title, it.year) == keyOf(cleaned.title, cleaned.year)
        }
        if (exact != null) return exact.ranges
        val sameTitle = entries.filter {
            KloudSafety.cleanTitle(it.title) ==
                KloudSafety.cleanTitle(cleaned.title)
        }
        if (sameTitle.size == 1 &&
            (cleaned.year == null || sameTitle[0].year == null)
        ) {
            return sameTitle[0].ranges
        }
        return emptyList()
    }

    /** Add one range; returns the entry's merged ranges. */
    fun addRange(
        context: Context,
        rawTitle: String,
        rawYear: Int?,
        startSec: Int,
        endSec: Int,
    ): List<Range> {
        val cleaned = KloudSafety.cleanReleaseTitle(rawTitle, rawYear)
        val entries = loadAll(context).toMutableList()
        val index = entries.indexOfFirst {
            keyOf(it.title, it.year) == keyOf(cleaned.title, cleaned.year)
        }
        val merged = if (index >= 0) {
            mergeRanges(entries[index].ranges + Range(startSec, endSec))
                .also { ranges ->
                    entries[index] = entries[index].copy(ranges = ranges)
                }
        } else {
            listOf(Range(startSec, endSec)).also { ranges ->
                entries.add(Entry(cleaned.title, cleaned.year, ranges))
            }
        }
        saveAll(context, entries.sortedBy { it.title.lowercase() })
        return merged
    }

    fun summary(context: Context): String {
        val entries = loadAll(context)
        if (entries.isEmpty()) {
            return "None yet — mark scenes in the player, or tap to add"
        }
        val ranges = entries.sumOf { it.ranges.size }
        return "${entries.size} movie(s), $ranges skip range(s) — tap to manage"
    }

    // ------------------------------------------------------------ time text

    fun formatTime(totalSec: Int): String {
        val h = totalSec / 3600
        val m = (totalSec % 3600) / 60
        val s = totalSec % 60
        return if (h > 0) {
            "%d:%02d:%02d".format(h, m, s)
        } else {
            "%d:%02d".format(m, s)
        }
    }

    /** "10:00", "1:10:00", or plain seconds "600". */
    fun parseTimeInput(text: String): Int? {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return null
        if (!trimmed.contains(':')) {
            return trimmed.toIntOrNull()?.takeIf { it >= 0 }
        }
        return KloudSafety.parseTimeToSec(trimmed)
    }

    // ------------------------------------------------------------ manager UI
    //
    // Dialog-based (no new fragment): movie list -> range list ->
    // edit. All times only, no descriptions. PIN-gated by the
    // caller via KloudSafety.requireParentPin.

    fun showManager(
        activity: Activity,
        onExportFile: () -> Unit,
        onImportFile: () -> Unit,
    ) {
        val entries = loadAll(activity)
        val items = entries.map { entry ->
            "${entry.display} — ${entry.ranges.size} range(s)"
        }.toTypedArray()
        AlertDialog.Builder(activity, R.style.AlertDialogCustom)
            .setTitle("Custom scene skips")
            .setMessage(
                if (entries.isEmpty()) {
                    "No custom skips yet.\n\nIn the player, tap the " +
                        "mark icon at a scene start, tap again at " +
                        "the scene end. Or add a range manually here."
                } else {
                    null
                }
            )
            .setItems(items) { _, which ->
                showEntry(activity, entries[which], onExportFile, onImportFile)
            }
            .setPositiveButton("Add range") { _, _ ->
                showAddRange(activity, null) {
                    showManager(activity, onExportFile, onImportFile)
                }
            }
            .setNeutralButton("Export / Import") { _, _ ->
                showExportImport(activity, onExportFile, onImportFile)
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun showExportImport(
        activity: Activity,
        onExportFile: () -> Unit,
        onImportFile: () -> Unit,
    ) {
        AlertDialog.Builder(activity, R.style.AlertDialogCustom)
            .setTitle("Export / Import")
            .setItems(
                arrayOf(
                    "Export to file (kloud-custom-skips.json)",
                    "Share export file",
                    "Import from file",
                )
            ) { _, which ->
                when (which) {
                    0 -> onExportFile()
                    1 -> shareExport(activity)
                    2 -> onImportFile()
                }
            }
            .setNegativeButton("Back") { _, _ ->
                showManager(activity, onExportFile, onImportFile)
            }
            .show()
    }

    private fun shareExport(activity: Activity) {
        try {
            val file = File(activity.cacheDir, "kloud-custom-skips.json")
            file.writeText(exportJson(activity))
            val uri = FileProvider.getUriForFile(
                activity, "${activity.packageName}.provider", file
            )
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = "application/json"
                putExtra(Intent.EXTRA_STREAM, uri)
                putExtra(
                    Intent.EXTRA_SUBJECT, "Kloud custom scene skips"
                )
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            activity.startActivity(
                Intent.createChooser(intent, "Share custom scene skips")
            )
        } catch (e: Exception) {
            Toast.makeText(
                activity, "Share failed: ${e.message}", Toast.LENGTH_LONG
            ).show()
        }
    }

    private fun showEntry(
        activity: Activity,
        entry: Entry,
        onExportFile: () -> Unit,
        onImportFile: () -> Unit,
    ) {
        // Re-read: ranges may have changed since the list opened.
        val current = loadAll(activity).firstOrNull {
            keyOf(it.title, it.year) == keyOf(entry.title, entry.year)
        } ?: run {
            showManager(activity, onExportFile, onImportFile)
            return
        }
        val items = current.ranges.map { range ->
            "${formatTime(range.startSec)} – ${formatTime(range.endSec)}"
        }.toTypedArray()
        AlertDialog.Builder(activity, R.style.AlertDialogCustom)
            .setTitle(current.display)
            .setItems(items) { _, which ->
                showEditRange(activity, current, current.ranges[which]) {
                    showEntry(activity, current, onExportFile, onImportFile)
                }
            }
            .setPositiveButton("Add range") { _, _ ->
                showAddRange(activity, current) {
                    showEntry(activity, current, onExportFile, onImportFile)
                }
            }
            .setNeutralButton("Delete movie") { _, _ ->
                saveAll(
                    activity,
                    loadAll(activity).filter {
                        keyOf(it.title, it.year) !=
                            keyOf(current.title, current.year)
                    }
                )
                Toast.makeText(
                    activity,
                    "Deleted custom skips for ${current.display}",
                    Toast.LENGTH_SHORT
                ).show()
                showManager(activity, onExportFile, onImportFile)
            }
            .setNegativeButton("Back") { _, _ ->
                showManager(activity, onExportFile, onImportFile)
            }
            .show()
    }

    private fun timeEditText(
        activity: Activity,
        hint: String,
        initial: String = "",
    ): EditText = EditText(activity).apply {
        this.hint = hint
        setText(initial)
        inputType = InputType.TYPE_CLASS_TEXT
        isFocusable = true
        isFocusableInTouchMode = true
        setSingleLine(true)
    }

    private fun dialogContainer(
        activity: Activity,
        vararg views: EditText,
    ): LinearLayout = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(64, 24, 64, 8)
        views.forEach { addView(it) }
    }

    private fun showAddRange(
        activity: Activity,
        entry: Entry?,
        onDone: () -> Unit,
    ) {
        val titleInput = timeEditText(
            activity, "Movie title", entry?.title ?: ""
        ).apply {
            inputType = InputType.TYPE_CLASS_TEXT or
                InputType.TYPE_TEXT_FLAG_CAP_WORDS
            isEnabled = entry == null
        }
        val yearInput = timeEditText(
            activity, "Year (optional)", entry?.year?.toString() ?: ""
        ).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            isEnabled = entry == null
        }
        val startInput = timeEditText(activity, "Start (mm:ss)")
        val endInput = timeEditText(activity, "End (mm:ss)")
        val dialog = AlertDialog.Builder(activity, R.style.AlertDialogCustom)
            .setTitle(
                if (entry == null) "Add custom skip" else "Add range — ${entry.display}"
            )
            .setView(
                dialogContainer(
                    activity, titleInput, yearInput, startInput, endInput
                )
            )
            .setPositiveButton("Save", null)
            .setNegativeButton("Cancel") { _, _ -> onDone() }
            .create()
        dialog.setOnShowListener {
            (if (entry == null) titleInput else startInput).requestFocus()
            dialog.getButton(AlertDialog.BUTTON_POSITIVE)
                .setOnClickListener {
                    val title = titleInput.text.toString().trim()
                    val year = yearInput.text.toString().trim()
                        .toIntOrNull()
                    val start = parseTimeInput(startInput.text.toString())
                    val end = parseTimeInput(endInput.text.toString())
                    when {
                        title.isEmpty() ->
                            titleInput.error = "Enter movie title"
                        start == null ->
                            startInput.error = "Use mm:ss"
                        end == null ->
                            endInput.error = "Use mm:ss"
                        end <= start ->
                            endInput.error = "End must be after start"
                        else -> {
                            addRange(activity, title, year, start, end)
                            Toast.makeText(
                                activity,
                                "Skip saved: ${formatTime(start)} – " +
                                    formatTime(end),
                                Toast.LENGTH_SHORT
                            ).show()
                            dialog.dismiss()
                            onDone()
                        }
                    }
                }
        }
        dialog.show()
    }

    private fun showEditRange(
        activity: Activity,
        entry: Entry,
        range: Range,
        onDone: () -> Unit,
    ) {
        val startInput = timeEditText(
            activity, "Start (mm:ss)", formatTime(range.startSec)
        )
        val endInput = timeEditText(
            activity, "End (mm:ss)", formatTime(range.endSec)
        )
        val dialog = AlertDialog.Builder(activity, R.style.AlertDialogCustom)
            .setTitle("Edit range — ${entry.display}")
            .setView(dialogContainer(activity, startInput, endInput))
            .setPositiveButton("Save", null)
            .setNeutralButton("Delete range", null)
            .setNegativeButton("Cancel") { _, _ -> onDone() }
            .create()
        dialog.setOnShowListener {
            startInput.requestFocus()
            dialog.getButton(AlertDialog.BUTTON_POSITIVE)
                .setOnClickListener {
                    val start = parseTimeInput(startInput.text.toString())
                    val end = parseTimeInput(endInput.text.toString())
                    when {
                        start == null -> startInput.error = "Use mm:ss"
                        end == null -> endInput.error = "Use mm:ss"
                        end <= start ->
                            endInput.error = "End must be after start"
                        else -> {
                            replaceRange(
                                activity, entry, range, Range(start, end)
                            )
                            dialog.dismiss()
                            onDone()
                        }
                    }
                }
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL)
                .setOnClickListener {
                    replaceRange(activity, entry, range, null)
                    Toast.makeText(
                        activity, "Range deleted", Toast.LENGTH_SHORT
                    ).show()
                    dialog.dismiss()
                    onDone()
                }
        }
        dialog.show()
    }

    /** Replace [old] with [new] (null deletes); empty entry removed. */
    private fun replaceRange(
        context: Context,
        entry: Entry,
        old: Range,
        new: Range?,
    ) {
        val entries = loadAll(context).mapNotNull { current ->
            if (keyOf(current.title, current.year) !=
                keyOf(entry.title, entry.year)
            ) {
                current
            } else {
                val ranges = mergeRanges(
                    current.ranges.filter { it != old } +
                        listOfNotNull(new)
                )
                if (ranges.isEmpty()) null
                else current.copy(ranges = ranges)
            }
        }
        saveAll(context, entries)
    }
}
