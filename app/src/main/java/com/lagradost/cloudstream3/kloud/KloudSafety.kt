package com.lagradost.cloudstream3.kloud

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.text.InputType
import android.view.Gravity
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Toast
import androidx.preference.PreferenceManager
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.isEpisodeBased
import java.net.InetAddress
import java.net.URLEncoder
import java.util.concurrent.TimeUnit
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import org.jsoup.Jsoup

/**
 * Kloud kids-mode safety alert.
 *
 * When kids mode is on (Settings -> Player -> Kloud kids mode),
 * pressing play on a movie first checks CringeMDB — a keyless
 * community database of flagged scenes — and shows a dialog:
 * NOT SAFE with the flagged scenes, no flagged scenes reported,
 * or no safety data. The parent then chooses Play or Cancel.
 * Series/episodes are not checked (CringeMDB covers movies).
 *
 * Matching is strict (cleaned title equal, year equal when
 * known; a one-year-off candidate only when it is the unique
 * exact-title candidate) so another movie's scenes are never
 * attached. "No flagged scenes" means nobody has reported any
 * yet — it is not a guarantee, and the dialog says so.
 *
 * Network uses DNS-over-HTTPS fallback because cringemdb.com
 * does not resolve on Karthi's home DNS (proven on-device).
 */
object KloudSafety {

    const val PREF_KIDS_MODE = "kloud_kids_mode"
    const val PREF_SCENE_SKIP = "kloud_scene_skip"
    private const val PREF_LAST_TITLE = "kloud_last_safety_title"
    private const val PREF_LAST_VERDICT = "kloud_last_safety_verdict"
    private const val PREF_LAST_DETAILS = "kloud_last_safety_details"
    private const val PREF_PIN_SALT = "kloud_parent_pin_salt"
    private const val PREF_PIN_HASH = "kloud_parent_pin_hash"

    data class Scene(
        val rangeText: String,
        val startSec: Int?,
        val endSec: Int?,
        val category: String,
        val intensity: String,
        val description: String,
    )

    data class Safety(
        val notSafe: Boolean,
        val scenes: List<Scene>,
        val slug: String,
        val source: String = "CringeMDB",
    )

    /** A movie title with release-filename junk removed. */
    data class CleanedTitle(val title: String, val year: Int?) {
        val display: String
            get() = if (year != null) "$title ($year)" else title
    }

    // ------------------------------------------------------------ title cleaning
    //
    // App-level, extension-independent: some sources (MyList
    // HubCloud links, file-host catalogs) name a movie by its
    // release filename — "Anora (2024) 1080p 10bit UHD BluRay
    // HDR HEVC [Hindi DDP 5.1 + English DDP 5.1] x265
    // (REBORN-Ionicboy).mkv" — and CringeMDB's strict
    // title+year match then finds nothing. Cleaning runs here,
    // once, for every caller (kids dialog, PIN gate, scene
    // skip, last-check storage), so no plugin has to.

    /** Junk that never appears in a real title: always cut. */
    private val strongJunk = setOf(
        "2160p", "1440p", "1080p", "720p", "576p", "480p", "360p",
        "4k", "8k", "uhd", "fhd", "qhd", "hdr", "hdr10", "hdr10+",
        "dv", "hevc", "avc", "av1", "vp9", "remux", "bluray",
        "blu-ray", "bdrip", "brrip", "web-dl", "webdl", "webrip",
        "hdrip", "dvdrip", "hdtv", "telesync", "dvdscr", "screener",
        "aac", "ac3", "eac3", "ddp", "atmos", "truehd", "dts",
        "dts-hd", "dtshd", "flac", "opus", "mp3", "esubs",
        "readnfo", "nfo",
    )

    /**
     * Junk only in filename context: these words also occur in
     * clean titles ("The English Patient", "Charlotte's Web",
     * "Cam"), so they cut only when the raw name already looks
     * like a release filename (extension, brackets, dot-separated
     * tokens, or a strong-junk tag — a year in parentheses alone
     * is not enough, clean metadata has that too) and the next
     * token is also junk/a year/the end, so a language word
     * inside a real title survives.
     */
    private val languageJunk = setOf(
        "hindi", "english", "tamil", "telugu", "malayalam",
        "kannada", "bengali", "punjabi", "marathi", "gujarati",
        "urdu", "french", "german", "spanish", "italian",
        "japanese", "korean", "chinese", "russian", "arabic",
        "portuguese",
    )

    private val weakJunk = languageJunk + setOf(
        // audio descriptors
        "multi", "dual", "audio", "dubbed",
        "subbed", "subs", "hc", "dolby", "vision",
        // source / quality shorthand
        "hd", "sd", "web", "cam", "ts", "scr", "hybrid",
        // edition / release descriptors
        "extended", "unrated", "remastered", "directors",
        "director's", "cut", "edition", "complete", "pack",
        "collection", "final", "theatrical", "anniversary",
        "special", "ultimate", "definitive", "proper", "repack",
        "internal", "limited", "proof", "sample",
    )

    private val junkPatterns = listOf(
        Regex("""^\d{3,4}p$"""),
        Regex("""^\d+bit$"""),
        Regex("""^[xh]26[45]$"""),
        Regex("""^dd[p+]?\d(\.\d)?$"""),
        Regex("""^dts.*"""),
        Regex("""^\d+(\.\d+)?(gb|mb)$"""),
        Regex("""^s\d{1,2}e\d{1,3}$"""),
    )

    private val yearPattern = Regex("""^(19|20)\d\d$""")

    private fun normalizeToken(token: String): String =
        token.lowercase().trim(
            '[', ']', '(', ')', '{', '}', '<', '>', '.', ',',
            ';', ':', '!', '?', '"', '\'', '-', '–', '—', '_', '+'
        )

    private fun isJunkToken(
        normalized: String,
        filenameLike: Boolean,
    ): Boolean =
        normalized in strongJunk ||
            junkPatterns.any { it.matches(normalized) } ||
            (filenameLike && normalized in weakJunk)

    /**
     * Clean a raw movie name (metadata title or release
     * filename) into a plain title + year for safety lookup
     * and display. [knownYear] (LoadResponse.year) wins over a
     * year extracted from the name. Clean titles pass through
     * unchanged, including numeric titles ("1917", "2001: A
     * Space Odyssey") and colon subtitles ("Dune: Part Two").
     */
    fun cleanReleaseTitle(
        raw: String,
        knownYear: Int? = null,
    ): CleanedTitle {
        val original = raw.trim()
        if (original.isEmpty()) return CleanedTitle(original, knownYear)

        val noExtension = original.replace(
            Regex(
                """(?i)\.(mkv|mp4|avi|mov|webm|m4v|ts|wmv|flv|mpg|mpeg)$"""
            ), ""
        ).trim()
        val filenameLike =
            noExtension != original ||
                original.contains('[') ||
                Regex("""[A-Za-z0-9]\.[A-Za-z0-9].*[A-Za-z0-9]\.[A-Za-z0-9]""")
                    .containsMatchIn(noExtension) ||
                noExtension.split(Regex("""\s+""")).any {
                    isJunkToken(normalizeToken(it), filenameLike = false)
                }

        var extractedYear: Int? = null

        // Drop bracketed junk ("[Hindi DDP 5.1]") and parenthesised
        // years/editions/groups; keep meaningful parentheticals.
        // A leading bracket is kept ("[REC] (2007)").
        var text = Regex("""\[([^\]]*)\]|\(([^)]*)\)""")
            .replace(noExtension) { match ->
                val bracket = match.groupValues[1]
                val paren = match.groupValues[2]
                val inner = (if (bracket.isNotEmpty()) bracket else paren)
                    .trim()
                when {
                    yearPattern.matches(inner) -> {
                        if (extractedYear == null) {
                            extractedYear = inner.toIntOrNull()
                        }
                        " "
                    }
                    bracket.isNotEmpty() -> {
                        val leading = noExtension
                            .trimStart().startsWith(match.value)
                        if (leading && inner.length <= 30 &&
                            !inner.split(Regex("""\s+""")).any {
                                isJunkToken(
                                    normalizeToken(it), filenameLike
                                )
                            }
                        ) {
                            " $inner "
                        } else {
                            " "
                        }
                    }
                    else -> {
                        val innerTokens = inner.split(Regex("""\s+"""))
                        val trailing = noExtension
                            .substring(match.range.last + 1)
                            .isBlank()
                        val junky = innerTokens.any {
                            isJunkToken(normalizeToken(it), filenameLike)
                        } || ((filenameLike || extractedYear != null) &&
                            trailing &&
                            innerTokens.size == 1 &&
                            !yearPattern.matches(inner) &&
                            !inner.matches(Regex("""(?i)[ivxl]+""")))
                        if (junky) " " else " $inner "
                    }
                }
            }

        // Site tags ("www.example.com") are never part of a title.
        text = text.replace(
            Regex(
                """(?i)\b(www\.)?[a-z0-9-]+\.(com|net|org|io|site|xyz|info|me)\b"""
            ), " "
        )
        // Dot/underscore-separated filename tokens -> spaces.
        // A dot followed by a space ("Mr. Robot") is punctuation.
        text = text.replace(
            Regex("""(?<=[A-Za-z0-9])\.(?=[A-Za-z0-9])"""), " "
        ).replace('_', ' ')

        val tokens = text.split(Regex("""\s+"""))
            .map { it.trim() }.filter { it.isNotEmpty() }
            .toMutableList()
        if (tokens.isEmpty()) {
            return CleanedTitle(original, knownYear ?: extractedYear)
        }

        // Skip leading strong-junk tags ("1080p Movie 2024"), but
        // never a lone title that happens to be a junk word
        // ("Cam") and never a weak-junk title word.
        var start = 0
        while (start < tokens.size - 1 &&
            isJunkToken(
                normalizeToken(tokens[start]), filenameLike = false
            )
        ) {
            start++
        }

        var cut = tokens.size
        var i = start
        while (i < tokens.size) {
            val normalized = normalizeToken(tokens[i])
            val next = tokens.getOrNull(i + 1)
                ?.let { normalizeToken(it) }
            when {
                yearPattern.matches(normalized) -> {
                    val tokenYear = normalized.toIntOrNull()
                    when {
                        // A year right after a year-like token:
                        // the first is title ("1917 2019",
                        // "Blade Runner 2049 2017"), the second
                        // is the release year, handled next pass.
                        next != null && yearPattern.matches(next) -> i++
                        i == start -> i++ // numeric title ("1917")
                        // Year-like word inside a clean title
                        // ("Blade Runner 2049", year 2017 known;
                        // "Class of 1984"): not a boundary.
                        !filenameLike && knownYear != null &&
                            tokenYear != knownYear -> i++
                        else -> {
                            if (extractedYear == null) {
                                extractedYear = tokenYear
                            }
                            cut = i
                            i = tokens.size
                        }
                    }
                }
                i > start &&
                    isJunkToken(normalized, filenameLike = false) -> {
                    cut = i
                    i = tokens.size
                }
                // Weak junk cuts only with a junk/year neighbour
                // or at the end ("Coolie Tamil 720p"), so title
                // words survive ("The English Patient" in a
                // filename: English is followed by Patient).
                i > start && filenameLike && normalized in weakJunk &&
                    (next == null || yearPattern.matches(next) ||
                        isJunkToken(next, filenameLike)) -> {
                    cut = i
                    i = tokens.size
                }
                else -> {
                    // Hyphen-joined junk suffix ("Movie-1080p").
                    val hyphen = tokens[i].lastIndexOf('-')
                    if (i > start && hyphen > 0 &&
                        isJunkToken(
                            normalizeToken(
                                tokens[i].substring(hyphen + 1)
                            ), filenameLike
                        )
                    ) {
                        tokens[i] = tokens[i].substring(0, hyphen)
                        cut = i + 1
                        i = tokens.size
                    } else {
                        i++
                    }
                }
            }
        }

        var title = tokens.subList(start, cut).joinToString(" ")
            .replace(Regex("""\s+"""), " ")
            .trim(' ', '-', '–', '—', ',', ';')
            .trim()
        // Trailing language tag after a year ("Coolie (2025)
        // Tamil" with no other filename markers).
        if (filenameLike || extractedYear != null) {
            val parts = title.split(" ").toMutableList()
            while (parts.size > 1 &&
                normalizeToken(parts.last()) in languageJunk
            ) {
                parts.removeAt(parts.lastIndex)
            }
            title = parts.joinToString(" ")
        }
        // Trailing release group ("Movie - GROUP") in filenames.
        if ((filenameLike || extractedYear != null) &&
            title.contains(" - ")
        ) {
            val head = title.substringBeforeLast(" - ").trim()
            val tail = title.substringAfterLast(" - ").trim()
            if (head.isNotEmpty() && tail.isNotEmpty() &&
                !tail.contains(' ') &&
                !tail.matches(Regex("""(?i)[ivxl0-9]+"""))
            ) {
                title = head
            }
        }
        if (title.isEmpty()) title = original
        return CleanedTitle(title, knownYear ?: extractedYear)
    }

    fun isKidsMode(context: Context): Boolean =
        PreferenceManager.getDefaultSharedPreferences(context)
            .getBoolean(PREF_KIDS_MODE, false)

    fun isSceneSkip(context: Context): Boolean =
        PreferenceManager.getDefaultSharedPreferences(context)
            .getBoolean(PREF_SCENE_SKIP, false)

    /**
     * Gate a play action behind the safety dialog when kids
     * mode is on and the response is a movie. Otherwise runs
     * [proceed] immediately.
     */
    fun maybeWarn(
        activity: Activity?,
        response: LoadResponse?,
        proceed: () -> Unit,
    ) {
        if (activity == null || response == null ||
            response.isEpisodeBased() || !isKidsMode(activity)
        ) {
            proceed()
            return
        }
        // App-level cleaning: response.name may be a release
        // filename (MyList/file-host sources), not a title.
        val cleaned = cleanReleaseTitle(response.name, response.year)
        val title = cleaned.title
        val year = cleaned.year
        Toast.makeText(
            activity, "Kloud: checking kids safety…", Toast.LENGTH_SHORT
        ).show()
        Thread {
            val result = try {
                lookupWithTitle(title, year)
            } catch (e: Exception) {
                LookupResult(null, cleaned)
            }
            activity.runOnUiThread {
                if (activity.isFinishing || activity.isDestroyed) {
                    return@runOnUiThread
                }
                // Dialog shows the resolved clean title, never
                // the raw release filename.
                showDialog(
                    activity, result.display.title,
                    result.display.year, result.safety, proceed
                )
            }
        }.start()
    }

    private fun showDialog(
        activity: Activity,
        title: String,
        year: Int?,
        safety: Safety?,
        proceed: () -> Unit,
    ) {
        val titleYear = if (year != null) "$title ($year)" else title
        // Scene-by-scene details never go in this dialog — kids
        // standing at the TV would read them. The dialog only
        // gives the verdict; details are saved for the parent
        // under Settings -> Player -> Kloud -> Scene details.
        saveLastCheck(activity, titleYear, safety)
        val (heading, body) = when {
            safety == null -> "⚠ Kids safety — no data" to
                "No safety data found for $titleYear.\n\n" +
                "That does not mean it is safe."
            safety.notSafe -> "⚠ Kids safety — NOT SAFE" to
                "$titleYear is not recommended to watch with kids."
            else -> "✔ Kids safety — no flagged scenes" to
                "No flagged scenes reported for $titleYear.\n\n" +
                "Community data — not a guarantee."
        }
        val pinRequired = safety?.notSafe == true && hasParentPin(activity)
        if (!pinRequired) {
            AlertDialog.Builder(activity, R.style.AlertDialogCustom)
                .setTitle(heading)
                .setMessage(body)
                .setPositiveButton("Play") { _, _ -> proceed() }
                .setNegativeButton("Cancel", null)
                .show()
            return
        }
        // NOT SAFE + parent PIN set: verdict only + PIN entry.
        // No scene details anywhere in this dialog.
        val pinInput = pinEditText(activity, "Parent PIN")
        val container = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(64, 24, 64, 8)
            addView(pinInput)
        }
        val dialog = AlertDialog.Builder(activity, R.style.AlertDialogCustom)
            .setTitle(heading)
            .setMessage(body + "\n\nEnter parent PIN to play.")
            .setView(container)
            .setPositiveButton("Play", null)
            .setNegativeButton("Cancel", null)
            .create()
        dialog.setOnShowListener {
            pinInput.requestFocus()
            dialog.getButton(AlertDialog.BUTTON_POSITIVE)
                .setOnClickListener {
                    if (verifyParentPin(activity, pinInput.text.toString())) {
                        dialog.dismiss()
                        proceed()
                    } else {
                        pinInput.error = "Wrong PIN"
                        pinInput.text.clear()
                        Toast.makeText(
                            activity, "Wrong PIN", Toast.LENGTH_SHORT
                        ).show()
                    }
                }
        }
        dialog.show()
    }

    // ------------------------------------------------------------ parent PIN

    private fun pinEditText(activity: Activity, hint: String): EditText =
        EditText(activity).apply {
            this.hint = hint
            inputType = InputType.TYPE_CLASS_NUMBER or
                InputType.TYPE_NUMBER_VARIATION_PASSWORD
            gravity = Gravity.CENTER
            textSize = 22f
            isFocusable = true
            isFocusableInTouchMode = true
            setSingleLine(true)
        }

    private fun pinHash(salt: String, pin: String): String {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
            .digest("$salt:$pin".toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    fun hasParentPin(context: Context): Boolean =
        !PreferenceManager.getDefaultSharedPreferences(context)
            .getString(PREF_PIN_HASH, null).isNullOrBlank()

    fun parentPinSummary(context: Context): String =
        if (hasParentPin(context)) {
            "Set — required to play NOT SAFE movies in kids mode"
        } else {
            "Not set — tap to set a 4-digit PIN for NOT SAFE movies"
        }

    private fun verifyParentPin(context: Context, pin: String): Boolean {
        val prefs = PreferenceManager.getDefaultSharedPreferences(context)
        val salt = prefs.getString(PREF_PIN_SALT, null) ?: return false
        val hash = prefs.getString(PREF_PIN_HASH, null) ?: return false
        return pin.length == 4 && pinHash(salt, pin) == hash
    }

    private fun storeParentPin(context: Context, pin: String) {
        val salt = java.util.UUID.randomUUID().toString()
        PreferenceManager.getDefaultSharedPreferences(context)
            .edit()
            .putString(PREF_PIN_SALT, salt)
            .putString(PREF_PIN_HASH, pinHash(salt, pin))
            .apply()
    }

    private fun removeParentPin(context: Context) {
        PreferenceManager.getDefaultSharedPreferences(context)
            .edit()
            .remove(PREF_PIN_SALT)
            .remove(PREF_PIN_HASH)
            .apply()
    }

    /**
     * Run [proceed] after parent PIN entry when a PIN is set;
     * immediately when none is. Gates custom-skip marking and
     * management so kids cannot add/remove skip ranges.
     */
    fun requireParentPin(activity: Activity, proceed: () -> Unit) {
        if (!hasParentPin(activity)) {
            proceed()
            return
        }
        val input = pinEditText(activity, "Parent PIN")
        val container = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(64, 24, 64, 8)
            addView(input)
        }
        val dialog = AlertDialog.Builder(activity, R.style.AlertDialogCustom)
            .setTitle("Parent PIN")
            .setMessage("Enter parent PIN to manage custom scene skips.")
            .setView(container)
            .setPositiveButton("Continue", null)
            .setNegativeButton("Cancel", null)
            .create()
        dialog.setOnShowListener {
            input.requestFocus()
            dialog.getButton(AlertDialog.BUTTON_POSITIVE)
                .setOnClickListener {
                    if (verifyParentPin(activity, input.text.toString())) {
                        dialog.dismiss()
                        proceed()
                    } else {
                        input.error = "Wrong PIN"
                        input.text.clear()
                    }
                }
        }
        dialog.show()
    }

    /** Set / change / remove parent PIN, from Kloud settings. */
    fun showPinSettings(activity: Activity) {
        if (!hasParentPin(activity)) {
            promptNewPin(activity)
            return
        }
        val input = pinEditText(activity, "Current PIN")
        val container = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(64, 24, 64, 8)
            addView(input)
        }
        val dialog = AlertDialog.Builder(activity, R.style.AlertDialogCustom)
            .setTitle("Parent PIN")
            .setMessage("Enter current PIN to change or remove it.")
            .setView(container)
            .setPositiveButton("Change", null)
            .setNeutralButton("Remove", null)
            .setNegativeButton("Cancel", null)
            .create()
        dialog.setOnShowListener {
            input.requestFocus()
            dialog.getButton(AlertDialog.BUTTON_POSITIVE)
                .setOnClickListener {
                    if (verifyParentPin(activity, input.text.toString())) {
                        dialog.dismiss()
                        promptNewPin(activity)
                    } else {
                        input.error = "Wrong PIN"
                        input.text.clear()
                    }
                }
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL)
                .setOnClickListener {
                    if (verifyParentPin(activity, input.text.toString())) {
                        removeParentPin(activity)
                        dialog.dismiss()
                        Toast.makeText(
                            activity, "Parent PIN removed",
                            Toast.LENGTH_SHORT
                        ).show()
                    } else {
                        input.error = "Wrong PIN"
                        input.text.clear()
                    }
                }
        }
        dialog.show()
    }

    private fun promptNewPin(activity: Activity) {
        val first = pinEditText(activity, "New 4-digit PIN")
        val confirm = pinEditText(activity, "Confirm PIN")
        val container = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(64, 24, 64, 8)
            addView(first)
            addView(confirm)
        }
        val dialog = AlertDialog.Builder(activity, R.style.AlertDialogCustom)
            .setTitle("Set parent PIN")
            .setMessage(
                "Required to play NOT SAFE movies when kids mode is on."
            )
            .setView(container)
            .setPositiveButton("Save", null)
            .setNegativeButton("Cancel", null)
            .create()
        dialog.setOnShowListener {
            first.requestFocus()
            dialog.getButton(AlertDialog.BUTTON_POSITIVE)
                .setOnClickListener {
                    val pin = first.text.toString()
                    when {
                        pin.length != 4 || !pin.all { it.isDigit() } -> {
                            first.error = "Enter 4 digits"
                        }
                        pin != confirm.text.toString() -> {
                            confirm.error = "PINs do not match"
                            confirm.text.clear()
                        }
                        else -> {
                            storeParentPin(activity, pin)
                            dialog.dismiss()
                            Toast.makeText(
                                activity, "Parent PIN set",
                                Toast.LENGTH_SHORT
                            ).show()
                        }
                    }
                }
        }
        dialog.show()
    }

    private fun sceneLines(safety: Safety): String =
        safety.scenes.joinToString("\n") { scene ->
            buildString {
                append("• ").append(scene.rangeText)
                if (scene.category.isNotBlank()) {
                    append(" · ").append(scene.category)
                }
                if (scene.intensity.isNotBlank()) {
                    append(" (").append(scene.intensity).append(")")
                }
                if (scene.description.isNotBlank()) {
                    append(" — ").append(scene.description)
                }
            }
        }

    private fun saveLastCheck(
        context: Context,
        titleYear: String,
        safety: Safety?,
    ) {
        val verdict = when {
            safety == null -> "No data"
            safety.notSafe -> "NOT SAFE"
            else -> "No flagged scenes"
        }
        val details = when {
            safety == null ->
                "No safety data found for $titleYear " +
                    "(CringeMDB / DoesItGetAwkward).\n\n" +
                    "That does not mean it is safe — most Tamil " +
                    "titles simply have no page yet."
            safety.notSafe && safety.scenes.isNotEmpty() ->
                "$titleYear has flagged scenes (${safety.source}):\n" +
                    sceneLines(safety)
            safety.notSafe ->
                "$titleYear is marked NOT SAFE on ${safety.source}, " +
                    "but no scene timestamps are listed."
            else ->
                "No flagged scenes reported for $titleYear on " +
                    "${safety.source}.\n\nCommunity data — nobody " +
                    "reporting a scene is not a guarantee."
        }
        PreferenceManager.getDefaultSharedPreferences(context)
            .edit()
            .putString(PREF_LAST_TITLE, titleYear)
            .putString(PREF_LAST_VERDICT, verdict)
            .putString(PREF_LAST_DETAILS, details)
            .apply()
    }

    /** One-line summary for the settings row. */
    fun lastCheckSummary(context: Context): String {
        val prefs = PreferenceManager.getDefaultSharedPreferences(context)
        val title = prefs.getString(PREF_LAST_TITLE, null)
        val verdict = prefs.getString(PREF_LAST_VERDICT, null)
        return if (title.isNullOrBlank()) {
            "No movie checked yet"
        } else {
            "$title — $verdict"
        }
    }

    /** Parent-only scene details, opened from Kloud settings. */
    fun showLastDetails(activity: Activity) {
        val prefs =
            PreferenceManager.getDefaultSharedPreferences(activity)
        val title = prefs.getString(PREF_LAST_TITLE, null)
        val verdict = prefs.getString(PREF_LAST_VERDICT, null)
        val details = prefs.getString(PREF_LAST_DETAILS, null)
        val heading = if (title.isNullOrBlank()) {
            "Kloud scene details"
        } else {
            "$title — $verdict"
        }
        AlertDialog.Builder(activity, R.style.AlertDialogCustom)
            .setTitle(heading)
            .setMessage(
                details ?: "Play a movie with kids mode on first; " +
                    "its scene details will appear here."
            )
            .setPositiveButton("Close", null)
            .show()
    }

    // ------------------------------------------------------------ CringeMDB

    private val userAgent = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) " +
        "AppleWebKit/537.36 (KHTML, like Gecko) " +
        "Chrome/126.0.0.0 Safari/537.36"

    private val cache = mutableMapOf<String, Safety>()

    private val dohClient = OkHttpClient.Builder()
        .connectTimeout(6, TimeUnit.SECONDS)
        .readTimeout(8, TimeUnit.SECONDS)
        .callTimeout(12, TimeUnit.SECONDS)
        .build()

    private fun dohResolve(hostname: String): List<InetAddress> {
        val endpoints = listOf(
            "https://1.1.1.1/dns-query?name=$hostname&type=A",
            "https://8.8.8.8/resolve?name=$hostname&type=A"
        )
        for (url in endpoints) {
            try {
                val req = Request.Builder().url(url)
                    .header("accept", "application/dns-json").build()
                val text = dohClient.newCall(req).execute()
                    .use { it.body?.string() }
                val ips = Regex(""""data"\s*:\s*"(\d+\.\d+\.\d+\.\d+)"""")
                    .findAll(text ?: "").map {
                        InetAddress.getByName(it.groupValues[1])
                    }.toList()
                if (ips.isNotEmpty()) return ips
            } catch (e: Exception) {
                // Fall through to the next resolver.
            }
        }
        return listOf("104.21.52.25", "172.67.194.80").map {
            InetAddress.getByName(it)
        }
    }

    private val dns = object : Dns {
        override fun lookup(hostname: String): List<InetAddress> {
            return try {
                InetAddress.getAllByName(hostname).toList()
            } catch (e: Exception) {
                dohResolve(hostname)
            }
        }
    }

    private val client by lazy {
        OkHttpClient.Builder()
            .dns(dns)
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(12, TimeUnit.SECONDS)
            .build()
    }

    private fun get(url: String): String {
        val req = Request.Builder().url(url)
            .header("User-Agent", userAgent).build()
        return client.newCall(req).execute().use { resp ->
            resp.body?.string()
                ?: throw IllegalStateException("Empty body for $url")
        }
    }

    fun cleanTitle(t: String): String =
        t.lowercase().replace(Regex("[^a-z0-9 ]"), "")
            .replace(Regex("\\s+"), " ").trim()

    private fun unescapeJsonString(s: String): String =
        s.replace("\\/", "/").replace("\\\"", "\"").replace("\\\\", "\\")

    private fun matchSlug(title: String, year: Int?): String? {
        val searchText = get(
            "https://cringemdb.com/search?term=" +
                URLEncoder.encode(title, "UTF-8")
        )
        val pairRegex = Regex(
            """"movie"\s*:\s*"((?:[^"\\]|\\.)*)"\s*,\s*"slug"\s*:\s*"([^"]+)""""
        )
        val rawPairs = pairRegex.findAll(searchText).map {
            unescapeJsonString(it.groupValues[1]) to it.groupValues[2]
        }.toList()
        if (rawPairs.isEmpty()) return null
        val cleaned = cleanTitle(title)
        val candidates = rawPairs.mapNotNull { (movie, slug) ->
            val m = Regex("""^(.*?)\s*\((\d{4})""").find(movie)
                ?: return@mapNotNull null
            Triple(
                cleanTitle(m.groupValues[1]),
                m.groupValues[2].toIntOrNull(), slug
            )
        }
        var slug = candidates.firstOrNull {
            it.first == cleaned && (year == null || it.second == year)
        }?.third
        if (slug == null && year != null) {
            val near = candidates.filter {
                it.first == cleaned && it.second != null &&
                    kotlin.math.abs(it.second!! - year) == 1
            }.map { it.third }.filter { it.isNotBlank() }.distinct()
            if (near.size == 1) slug = near[0]
        }
        return slug?.takeIf { it.isNotBlank() }
    }

    /** "1:23:45" or "23:45" to seconds, or null. */
    fun parseTimeToSec(text: String): Int? {
        val parts = text.trim().split(":").map { it.toIntOrNull() }
        if (parts.any { it == null } || parts.isEmpty()) return null
        return parts.fold(0) { acc, p -> acc * 60 + (p ?: 0) }
    }

    /** Safety result plus the title to display for it. */
    data class LookupResult(
        val safety: Safety?,
        val display: CleanedTitle,
    )

    /** Safety info for a title/year, or null when no page matches. */
    fun lookup(rawTitle: String, rawYear: Int?): Safety? =
        lookupWithTitle(rawTitle, rawYear).safety

    /**
     * Strict CringeMDB match on the cleaned title first. On no
     * match, the keyless title finder (below) tries to identify
     * the real title/year — misspellings, odd filename leftovers
     * — and the strict match re-runs with the resolved title.
     * Display title is the resolved one when resolution succeeds,
     * even if CringeMDB still has no page.
     */
    fun lookupWithTitle(rawTitle: String, rawYear: Int?): LookupResult {
        val cleaned = cleanReleaseTitle(rawTitle, rawYear)
        val key = "${cleaned.title}|${cleaned.year}"
        cache[key]?.let { return LookupResult(it, cleaned) }
        fetchSafety(cleaned.title, cleaned.year)?.let { safety ->
            cache[key] = safety
            return LookupResult(safety, cleaned)
        }
        // 3rd source verdict: DoesItGetAwkward page with timed
        // flagged scenes => NOT SAFE (see fetchDigaSafety).
        fetchDigaSafety(cleaned.title, cleaned.year)?.let { safety ->
            cache[key] = safety
            return LookupResult(safety, cleaned)
        }
        val resolved = try {
            resolveTitle(cleaned)
        } catch (e: Exception) {
            null
        } ?: return LookupResult(null, cleaned)
        val safety = fetchSafety(resolved.title, resolved.year)
            ?: fetchDigaSafety(resolved.title, resolved.year)
        if (safety != null) cache[key] = safety
        return LookupResult(safety, resolved)
    }

    private fun fetchSafety(title: String, year: Int?): Safety? {
        val slug = matchSlug(title, year) ?: return null
        val doc = Jsoup.parse(get("https://cringemdb.com/movie/$slug"))
        val verdictText = doc.selectFirst("p.help-us")?.text().orEmpty()
        val notSafe = verdictText.contains("NOT SAFE")
        val sceneEls = doc.select("article.sg-scene")
        if (!notSafe && sceneEls.isEmpty() &&
            !verdictText.contains("SAFE")
        ) {
            return null
        }
        val scenes = sceneEls.map { scene ->
            val start = scene.selectFirst(".sg-time strong")
                ?.text()?.trim().orEmpty()
            val end = scene.selectFirst(".sg-time span")?.text()?.trim()
                ?.removePrefix("to ")?.trim().orEmpty()
            val h3 = scene.selectFirst(".sg-body h3")
            Scene(
                rangeText = if (start.isNotBlank() && end.isNotBlank()) {
                    "$start–$end"
                } else {
                    start
                },
                startSec = parseTimeToSec(start),
                endSec = parseTimeToSec(end),
                category = h3?.ownText()?.trim().orEmpty(),
                intensity = h3?.selectFirst("small")
                    ?.text()?.trim().orEmpty(),
                description = scene.selectFirst(".sg-body p")
                    ?.text()?.trim().orEmpty(),
            )
        }
        return Safety(notSafe || scenes.isNotEmpty(), scenes, slug)
    }

    // ------------------------------------------------------------ title finder
    //
    // "AI title finder" fallback, keyless by design: no API key
    // in the APK, no paid service, no account. When the cleaned
    // title gets no CringeMDB match (misspelling, odd filename
    // leftovers), two keyless metadata endpoints already used in
    // this ecosystem — IMDb's suggestion API and Cinemeta
    // catalog search — propose candidate title+year pairs, scored
    // locally by edit distance / token overlap with year
    // proximity. Only a high-confidence, unambiguous resolution
    // is accepted; anything else stays honest "no data", so one
    // movie's scenes are never attached to another. This finds
    // TITLES only — it never judges safety itself, and it is not
    // scene detection.
    //
    // A true LLM would need Karthi's own API key entered in
    // Settings (never embedded) plus per-call cost/latency; the
    // fuzzy finder covers the observed failure modes without it.

    private val resolutionCache =
        mutableMapOf<String, CleanedTitle?>()

    private val finderClient by lazy {
        OkHttpClient.Builder()
            .dns(dns)
            .connectTimeout(3, TimeUnit.SECONDS)
            .readTimeout(3, TimeUnit.SECONDS)
            .callTimeout(4, TimeUnit.SECONDS)
            .build()
    }

    private fun getFinder(url: String): String {
        val req = Request.Builder().url(url)
            .header("User-Agent", userAgent).build()
        return finderClient.newCall(req).execute().use { resp ->
            resp.body?.string()
                ?: throw IllegalStateException("Empty body for $url")
        }
    }

    private data class Candidate(
        val title: String,
        val year: Int?,
        val score: Double,
    )

    private fun levenshtein(a: String, b: String): Int {
        if (a == b) return 0
        var prev = IntArray(b.length + 1) { it }
        for (i in 1..a.length) {
            val cur = IntArray(b.length + 1)
            cur[0] = i
            for (j in 1..b.length) {
                cur[j] = minOf(
                    prev[j] + 1,
                    cur[j - 1] + 1,
                    prev[j - 1] + if (a[i - 1] == b[j - 1]) 0 else 1
                )
            }
            prev = cur
        }
        return prev[b.length]
    }

    /** 1.0 exact (cleaned), else max(token Jaccard, edit ratio). */
    private fun titleScore(query: String, candidate: String): Double {
        val q = cleanTitle(query)
        val c = cleanTitle(candidate)
        if (q == c) return 1.0
        if (q.isEmpty() || c.isEmpty()) return 0.0
        val qTokens = q.split(" ").toSet()
        val cTokens = c.split(" ").toSet()
        val jaccard = qTokens.intersect(cTokens).size.toDouble() /
            qTokens.union(cTokens).size
        val editRatio = 1.0 -
            levenshtein(q, c).toDouble() / maxOf(q.length, c.length)
        return maxOf(jaccard, editRatio)
    }

    private fun imdbCandidates(query: String): List<Pair<String, Int?>> {
        val url = "https://v3.sg.media-imdb.com/suggestion/x/" +
            URLEncoder.encode(query.lowercase(), "UTF-8")
                .replace("+", "%20") + ".json"
        val items = JSONObject(getFinder(url)).optJSONArray("d")
            ?: return emptyList()
        val out = mutableListOf<Pair<String, Int?>>()
        for (i in 0 until items.length()) {
            val item = items.optJSONObject(i) ?: continue
            if (!item.optString("id").startsWith("tt")) continue
            if (item.optString("qid") != "movie") continue
            val title = item.optString("l").trim()
            if (title.isEmpty()) continue
            val year = if (item.has("y")) item.optInt("y") else null
            out.add(title to year?.takeIf { it in 1900..2100 })
        }
        return out
    }

    private fun cinemetaCandidates(
        query: String
    ): List<Pair<String, Int?>> {
        val url = "https://v3-cinemeta.strem.io/catalog/movie/top/" +
            "search=" +
            URLEncoder.encode(query, "UTF-8").replace("+", "%20") +
            ".json"
        val metas = JSONObject(getFinder(url)).optJSONArray("metas")
            ?: return emptyList()
        val out = mutableListOf<Pair<String, Int?>>()
        for (i in 0 until metas.length()) {
            val meta = metas.optJSONObject(i) ?: continue
            val title = meta.optString("name").trim()
            if (title.isEmpty()) continue
            val year = Regex("""(19|20)\d\d""")
                .find(meta.optString("releaseInfo"))
                ?.value?.toIntOrNull()
            out.add(title to year)
        }
        return out
    }

    /**
     * Resolve a cleaned title to the real title+year, or null
     * when nothing is confident enough. Both endpoints are
     * fetched in parallel with a hard ~4.5s bound so pressing
     * play is never delayed badly; results (including negative)
     * are cached for the session.
     */
    fun resolveTitle(cleaned: CleanedTitle): CleanedTitle? {
        val key = "${cleaned.title}|${cleaned.year}"
        if (resolutionCache.containsKey(key)) {
            return resolutionCache[key]
        }
        val found = java.util.Collections.synchronizedList(
            mutableListOf<Pair<String, Int?>>()
        )
        val latch = java.util.concurrent.CountDownLatch(2)
        listOf(
            { imdbCandidates(cleaned.title) },
            { cinemetaCandidates(cleaned.title) },
        ).forEach { fetch ->
            Thread {
                try {
                    found.addAll(fetch())
                } catch (e: Exception) {
                    // One endpoint down: the other may still answer.
                } finally {
                    latch.countDown()
                }
            }.start()
        }
        latch.await(4500, TimeUnit.MILLISECONDS)

        val candidates = found
            .distinctBy { cleanTitle(it.first) to it.second }
            .map { (title, year) ->
                Candidate(title, year, titleScore(cleaned.title, title))
            }
            .filter { cand ->
                // Year must be compatible when both are known;
                // a fuzzy title needs a candidate year at all.
                (cleaned.year == null || cand.year == null ||
                    kotlin.math.abs(cand.year - cleaned.year) <= 1) &&
                    (cand.score >= 1.0 || cand.year != null)
            }
            .sortedByDescending { it.score }

        val resolved = when {
            candidates.isEmpty() -> null
            candidates[0].score >= 1.0 -> {
                // Exact title: accept unless the year is unknown
                // and several same-title movies exist (remakes) —
                // guessing would attach the wrong scenes.
                val years = candidates
                    .filter { it.score >= 1.0 }
                    .mapNotNull { it.year }.distinct()
                if (cleaned.year == null && years.size > 1) {
                    null
                } else {
                    val best = candidates.firstOrNull {
                        it.score >= 1.0 && it.year != null
                    } ?: candidates[0]
                    CleanedTitle(best.title, best.year ?: cleaned.year)
                }
            }
            else -> {
                val best = candidates[0]
                val threshold =
                    if (cleaned.year != null) 0.82 else 0.90
                val runnerUp = candidates.drop(1).firstOrNull {
                    cleanTitle(it.title) != cleanTitle(best.title)
                }
                if (best.score >= threshold &&
                    (runnerUp == null ||
                        best.score - runnerUp.score >= 0.04)
                ) {
                    CleanedTitle(best.title, best.year)
                } else {
                    null
                }
            }
        }
        resolutionCache[key] = resolved
        return resolved
    }

    // ------------------------------------------------------------ scene skip

    /**
     * Timed scenes to skip for a title, in source order:
     * CringeMDB, then Filmiway, then DoesItGetAwkward. Empty
     * when no database has timestamps — never guessed.
     */
    fun armedScenes(rawTitle: String, rawYear: Int?): List<Scene> {
        val cleaned = cleanReleaseTitle(rawTitle, rawYear)
        val result = try {
            lookupWithTitle(cleaned.title, cleaned.year)
        } catch (e: Exception) {
            LookupResult(null, cleaned)
        }
        val timed = result.safety?.scenes
            ?.filter { it.startSec != null && it.endSec != null }
            .orEmpty()
        if (result.safety?.source == "CringeMDB" &&
            timed.isNotEmpty()
        ) {
            return timed.sortedBy { it.startSec }
        }
        val filmiway = try {
            // Filmiway gets the resolved title too.
            filmiwayScenes(result.display.title, result.display.year)
        } catch (e: Exception) {
            emptyList()
        }
        if (filmiway.isNotEmpty()) return filmiway
        // DoesItGetAwkward: reuse the verdict lookup's scenes
        // when it already fetched them, else fetch directly.
        if (result.safety?.source == "DoesItGetAwkward" &&
            timed.isNotEmpty()
        ) {
            return timed.sortedBy { it.startSec }
        }
        return try {
            digaScenes(result.display.title, result.display.year)
        } catch (e: Exception) {
            emptyList()
        }
    }

    /** Database scenes plus parent-marked custom ranges, merged. */
    data class ArmedRanges(
        val database: List<KloudCustomSkips.Range>,
        val custom: List<KloudCustomSkips.Range>,
    ) {
        /** All ranges merged (overlaps deduped) for seek-bar markers. */
        val merged: List<KloudCustomSkips.Range>
            get() = KloudCustomSkips.mergeRanges(database + custom)
    }

    /**
     * Armed skip ranges for a movie: CringeMDB/Filmiway timed
     * scenes merged with custom ranges (checked under both the
     * cleaned and title-finder-resolved names). Custom ranges
     * fill the gap for movies with no database data.
     */
    fun armedRanges(
        context: Context,
        rawTitle: String,
        rawYear: Int?,
    ): ArmedRanges {
        val cleaned = cleanReleaseTitle(rawTitle, rawYear)
        val database = armedScenes(rawTitle, rawYear).mapNotNull { scene ->
            val start = scene.startSec ?: return@mapNotNull null
            val end = scene.endSec ?: return@mapNotNull null
            KloudCustomSkips.Range(start, end)
        }
        var custom = KloudCustomSkips.rangesFor(
            context, cleaned.title, cleaned.year
        )
        if (custom.isEmpty()) {
            // Title finder may resolve a different display title
            // than the one ranges were marked under; try it too.
            val resolved = try {
                resolveTitle(cleaned)
            } catch (e: Exception) {
                null
            }
            if (resolved != null &&
                cleanTitle(resolved.title) != cleanTitle(cleaned.title)
            ) {
                custom = KloudCustomSkips.rangesFor(
                    context, resolved.title, resolved.year
                )
            }
        }
        return ArmedRanges(
            KloudCustomSkips.mergeRanges(database),
            KloudCustomSkips.mergeRanges(custom),
        )
    }

    private fun slugify(title: String): String =
        title.lowercase().replace(Regex("[^a-z0-9]+"), "-").trim('-')

    private var filmiwaySlugs: List<String>? = null

    /** (pageTitle, pageYear, scenes) or null. */
    private fun filmiwayPage(
        slug: String
    ): Triple<String, Int?, List<Scene>>? {
        val html = try {
            get("https://www.filmiway.com/movie/$slug/skip-timestamps")
        } catch (e: Exception) {
            return null
        }
        val data = Regex(
            """<script id="__NEXT_DATA__" type="application/json">(.*?)</script>""",
            RegexOption.DOT_MATCHES_ALL
        ).find(html)?.groupValues?.get(1) ?: return null
        val pageTitle = Regex(""""Title"\s*:\s*"((?:[^"\\]|\\.)*)"""")
            .find(data)?.groupValues?.get(1)
            ?.let { unescapeJsonString(it) } ?: return null
        val pageYear = Regex(""""year"\s*:\s*"?([0-9]{4})""")
            .find(data)?.groupValues?.get(1)?.toIntOrNull()
        val scenes = Regex(
            """"startSec"\s*:\s*([0-9]+)\s*,\s*"endSec"\s*:\s*([0-9]+)"""
        ).findAll(data).mapNotNull { m ->
            val start = m.groupValues[1].toIntOrNull()
            val end = m.groupValues[2].toIntOrNull()
            if (start == null || end == null || end <= start) {
                null
            } else {
                Scene(
                    rangeText = "$start-$end",
                    startSec = start,
                    endSec = end,
                    category = "",
                    intensity = "",
                    description = "",
                )
            }
        }.toList().sortedBy { it.startSec }
        return Triple(pageTitle, pageYear, scenes)
    }

    private fun filmiwayScenes(title: String, year: Int?): List<Scene> {
        val cleaned = cleanTitle(title)
        fun matches(page: Triple<String, Int?, List<Scene>>?): Boolean =
            page != null && cleanTitle(page.first) == cleaned &&
                (year == null || page.second == year)

        val direct = filmiwayPage(slugify(title))
        if (matches(direct)) return direct!!.third

        val slugs = filmiwaySlugs ?: try {
            Regex("""/movie/([^/<]+)/skip-timestamps""")
                .findAll(get("https://www.filmiway.com/sitemap-movies.xml"))
                .map { it.groupValues[1] }.toList()
                .also { filmiwaySlugs = it }
        } catch (e: Exception) {
            emptyList()
        }
        val candidates = slugs
            .filter { cleanTitle(it.replace("-", " ")) == cleaned }
            .mapNotNull { slug -> filmiwayPage(slug)?.let { slug to it } }
            .filter { cleanTitle(it.second.first) == cleaned }
        for ((_, page) in candidates) {
            if (year == null || page.second == year) return page.third
        }
        if (year != null) {
            val near = candidates.filter {
                it.second.second != null &&
                    kotlin.math.abs(it.second.second!! - year) == 1
            }
            if (near.size == 1) return near[0].second.third
        }
        return emptyList()
    }

    // ------------------------------------------------- DoesItGetAwkward
    //
    // 3rd source (Karthi approved 2026-12-13): exact skip
    // timestamps, same Filmiway editors/data, slug
    // /movie/<slug-title>-<year>, structured __NEXT_DATA__
    // JSON (props.pageProps.movie.resolvedSensitiveScenes
    // with startSec/endSec/category/severity). Verified live:
    // anora-2024 = 12 timed scenes, black-swan-2010 = 5,
    // coolie-2025 / paddington-2014 / toy-story-1995 = 404
    // (safe/Tamil titles simply have no page).
    //
    // Verdict rule, honest: timed flagged scenes > 0 =>
    // NOT SAFE. A page with zero timed scenes is NOT called
    // safe (no verified safe-page example exists; safetyScore
    // alone is not trusted) — it returns no data. Inclusion
    // rule for ranges: timed entries whose category is Sex /
    // Nudity / Sexual Content; untimed Violence/Profanity
    // summary entries are ignored. Strict title+year: slug is
    // built from the cleaned/resolved title+year and the
    // page's own Title/year must match exactly.

    private fun formatSec(totalSec: Int): String {
        val h = totalSec / 3600
        val m = (totalSec % 3600) / 60
        val sec = totalSec % 60
        return if (h > 0) {
            "%d:%02d:%02d".format(h, m, sec)
        } else {
            "%d:%02d".format(m, sec)
        }
    }

    private fun digaScenes(title: String, year: Int?): List<Scene> =
        fetchDigaSafety(title, year)?.scenes.orEmpty()

    private fun fetchDigaSafety(title: String, year: Int?): Safety? {
        if (year == null) return null
        val slug = slugify(title) + "-" + year
        val html = try {
            get("https://doesitgetawkward.com/movie/$slug")
        } catch (e: Exception) {
            return null
        }
        val data = Regex(
            """<script id="__NEXT_DATA__"[^>]*>(.*?)</script>""",
            RegexOption.DOT_MATCHES_ALL
        ).find(html)?.groupValues?.get(1) ?: return null
        val movie = try {
            JSONObject(data)
                .optJSONObject("props")
                ?.optJSONObject("pageProps")
                ?.optJSONObject("movie")
        } catch (e: Exception) {
            null
        } ?: return null
        // Strict verification: page must be this exact movie.
        if (cleanTitle(movie.optString("Title")) != cleanTitle(title)) {
            return null
        }
        if (movie.optInt("year", -1) != year) return null
        val entries = movie.optJSONArray("resolvedSensitiveScenes")
            ?: return null
        val scenes = mutableListOf<Scene>()
        for (i in 0 until entries.length()) {
            val entry = entries.optJSONObject(i) ?: continue
            if (!entry.has("startSec") || !entry.has("endSec") ||
                entry.isNull("startSec") || entry.isNull("endSec")
            ) {
                continue // untimed summary (violence/profanity)
            }
            val category = entry.optString("category")
            val type = entry.optString("type")
            val sexual = listOf(category, type).any {
                it.contains("sex", ignoreCase = true) ||
                    it.contains("nudity", ignoreCase = true)
            }
            if (!sexual) continue
            val start = entry.optInt("startSec", -1)
            val end = entry.optInt("endSec", -1)
            if (start < 0 || end <= start) continue
            scenes.add(
                Scene(
                    rangeText = formatSec(start) + "–" + formatSec(end),
                    startSec = start,
                    endSec = end,
                    category = type.ifBlank { category },
                    intensity = entry.optString("severity"),
                    description = entry.optString("description"),
                )
            )
        }
        if (scenes.isEmpty()) return null // never false-safe
        return Safety(
            notSafe = true,
            scenes = scenes.sortedBy { it.startSec },
            slug = slug,
            source = "DoesItGetAwkward",
        )
    }
}
