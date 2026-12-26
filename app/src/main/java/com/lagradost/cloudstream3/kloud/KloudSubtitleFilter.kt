package com.lagradost.cloudstream3.kloud

/**
 * Kloud subtitle profanity filter: vulgar words in text
 * subtitle cues are replaced with a fixed "****".
 *
 * Word-boundary aware and case-insensitive, so innocent words
 * that merely contain a listed substring ("class", "bass",
 * "Scunthorpe", "sexton", "cocktail", "assassin") are never
 * touched. Hyphenated compounds match per part
 * ("mother-fucker" -> "mother-****").
 *
 * Text cues only: PGS/image subtitles have no text to filter.
 */
object KloudSubtitleFilter {

    private val words = listOf(
        // f-word family
        "fuck", "fucks", "fucked", "fucking", "fucker", "fuckers",
        "fuckin", "fuckface", "fuckhead", "fuckwit", "fuckboy",
        "motherfucker", "motherfuckers", "motherfucking",
        "clusterfuck", "fuckup", "fuckups",
        // s-word family
        "shit", "shits", "shitty", "shithead", "shitheads",
        "shitface", "shitbag", "bullshit", "bullshits",
        "horseshit", "dipshit", "shitless", "shitting",
        // b-words
        "bitch", "bitches", "bitchy", "bitching",
        "bastard", "bastards",
        // a-words
        "asshole", "assholes", "ass", "asses", "arse", "arsehole",
        "dumbass", "jackass", "smartass", "fatass", "badass",
        // sex / body vulgar (Karthi explicitly listed "sex")
        "sex", "sexual", "sexually", "sexy",
        "dick", "dicks", "dickhead", "dickheads",
        "cock", "cocks", "cocksucker", "cocksuckers",
        "pussy", "pussies",
        "cunt", "cunts",
        "tits", "titties", "boobs",
        "penis", "vagina",
        "orgasm", "orgasms", "masturbate", "masturbating",
        "masturbation", "erection", "boner", "hardon",
        "blowjob", "blowjobs", "handjob", "handjobs",
        "cum", "cumming", "jizz", "semen",
        "porn", "porno", "pornography",
        "rape", "raped", "rapist", "rapists", "raping",
        "molest", "molested", "molester",
        "pedophile", "paedophile",
        // slurs / insults commonly censored for kids
        "whore", "whores", "slut", "sluts", "slutty",
        "hooker", "hookers", "prostitute", "prostitutes",
        "nigger", "niggers", "nigga", "niggas",
        "faggot", "faggots", "fag", "fags",
        "retard", "retards", "retarded",
        "damn", "damned", "goddamn", "goddamned",
        "hell", // mild, but commonly filtered for kids
        "piss", "pissed", "pissing", "pissoff",
        "wanker", "wankers", "wank", "wanking",
        "tosser", "bollocks", "bugger", "buggers",
        "prick", "pricks", "twat", "twats",
        "douche", "douchebag", "douchebags",
        "scumbag", "scumbags", "sleazebag",
        "pervert", "perverts", "perverted",
        "horny", "kinky", "fetish",
        "nude", "nudes", "naked",
        // Tamil transliterated vulgar (common in subs/dialogue)
        "thevdiya", "thevidiya", "thevdiyaa",
        "otha", "ommala", "koothi", "sunni", "poolu",
        "mayiru", "punda", "baadu", "thayoli", "soothu",
        "kenachuruken", "oombuda", "oombudaa"
    )

    private val pattern: Regex = Regex(
        "\\b(?:" + words.sortedByDescending { it.length }
            .joinToString("|") { Regex.escape(it) } + ")\\b",
        RegexOption.IGNORE_CASE
    )

    /** Replace every listed vulgar word with a fixed "****". */
    fun filter(text: String): String {
        if (text.isEmpty()) return text
        return pattern.replace(text, "****")
    }

    fun containsVulgar(text: String): Boolean =
        text.isNotEmpty() && pattern.containsMatchIn(text)

    /**
     * Estimate mute windows (startMs to endMs) for vulgar
     * words inside one cue. Word timing is proportional to
     * its character position in the cue text, padded
     * -150ms/+250ms, minimum 600ms, capped to the cue.
     * Overlapping windows merge. This is an estimate —
     * subtitle timing is cue-level, not word-level — so
     * padding favors muting a little extra over leaking
     * the word.
     */
    fun muteWindows(
        cueStartMs: Long,
        cueEndMs: Long,
        text: String,
    ): List<Pair<Long, Long>> {
        if (text.isEmpty() || cueEndMs <= cueStartMs) return emptyList()
        val duration = cueEndMs - cueStartMs
        val windows = pattern.findAll(text).map { m ->
            val startFrac = m.range.first.toFloat() / text.length
            val endFrac = (m.range.last + 1).toFloat() / text.length
            var start = cueStartMs + (duration * startFrac).toLong() - 150L
            var end = cueStartMs + (duration * endFrac).toLong() + 250L
            if (end - start < 600L) {
                val mid = (start + end) / 2
                start = mid - 300L
                end = mid + 300L
            }
            start.coerceAtLeast(cueStartMs - 150L) to
                end.coerceAtMost(cueEndMs + 250L)
        }.sortedBy { it.first }.toMutableList()
        if (windows.isEmpty()) return emptyList()
        val merged = mutableListOf(windows[0])
        for (w in windows.drop(1)) {
            val last = merged.last()
            if (w.first <= last.second) {
                merged[merged.lastIndex] =
                    last.first to maxOf(last.second, w.second)
            } else {
                merged += w
            }
        }
        return merged
    }

    /** Estimated cue duration for live cues (no end known). */
    fun estimateCueDurationMs(text: String): Long =
        (text.length * 65L).coerceIn(1_200L, 6_000L)

    /**
     * Shared mute-window state: pre-scanned windows (exact
     * cue times, external subs) plus live-cue windows
     * (embedded subs, estimated). Player loop polls
     * [isMutedAt] and ramps volume. Silent: no on-screen
     * text, kid-invisible.
     */
    object MuteState {
        @Volatile var enabled: Boolean = false
        @Volatile private var prescanWindows: List<Pair<Long, Long>> =
            emptyList()
        private val liveWindows = mutableListOf<Pair<Long, Long>>()

        fun reset() {
            prescanWindows = emptyList()
            synchronized(liveWindows) { liveWindows.clear() }
        }

        fun setPrescanWindows(windows: List<Pair<Long, Long>>) {
            prescanWindows = windows
        }

        val hasPrescan: Boolean get() = prescanWindows.isNotEmpty()

        /** Live cue arrived at [positionMs] (its start). */
        fun onLiveCue(text: String?, positionMs: Long) {
            if (!enabled || text.isNullOrBlank()) return
            if (!containsVulgar(text)) return
            val end = positionMs + estimateCueDurationMs(text)
            val windows = muteWindows(positionMs, end, text)
            synchronized(liveWindows) {
                liveWindows += windows
                // Keep only recent/future windows.
                liveWindows.removeAll { it.second < positionMs - 10_000L }
            }
        }

        fun isMutedAt(positionMs: Long): Boolean {
            if (!enabled) return false
            if (prescanWindows.any {
                    positionMs in it.first..it.second
                }
            ) {
                return true
            }
            synchronized(liveWindows) {
                return liveWindows.any {
                    positionMs in it.first..it.second
                }
            }
        }
    }
}
