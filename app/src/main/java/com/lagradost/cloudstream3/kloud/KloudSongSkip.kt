package com.lagradost.cloudstream3.kloud

import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Kloud song detection: find when a song starts while streaming
 * (Tamil/Indian movies especially) and suggest skipping it.
 *
 * Three signals, strongest first:
 * 1. Subtitle timeline pre-scan (external SRT/VTT): explicit
 *    song cues (♪, [music], [singing]...) clustered into exact
 *    ranges — skip lands exactly at song end, purple segments
 *    on the seek bar.
 * 2. Live subtitle cues (embedded subs): same markers seen as
 *    they play — song start known, end unknown, skip in +30s
 *    steps while cues keep coming.
 * 3. Audio-only heuristic (NO subtitles needed): PCM tap
 *    features (sustained energy, bass, stereo width, beat
 *    periodicity, few silence gaps) scored over a rolling
 *    ~20s window. Dialogue has pauses, center image and
 *    little bass; film songs are sustained, bass-heavy, wide
 *    and beat-periodic. Action scenes are the main false-
 *    positive risk, so audio-only needs a sustained high
 *    score before suggesting, and a higher score for auto.
 *
 * Honest limits: bitstream passthrough (Dolby/DTS sent raw to
 * a receiver) has no PCM to analyze — detection then relies
 * on subtitles or the manual bookmark mark. Audio analysis
 * runs slightly ahead of the audible output (sink buffer), so
 * a suggestion can appear a moment before the song is heard.
 */
object KloudSongSkip {

    data class SongRange(val startMs: Long, val endMs: Long)

    enum class CueKind { SONG, DIALOGUE, OTHER }

    private val songBracket = Regex(
        """[\[(]\s*(music|song|singing|sings|melody|instrumental|background music|theme music|vocal\w*|chorus|lyrics?)\b""",
        RegexOption.IGNORE_CASE,
    )
    private val otherBracket = Regex(
        """^\s*[\[(][^\])]*[\])]\s*$""",
    )

    /** Classify one subtitle cue's text. */
    fun classifyCue(raw: String?): CueKind {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty()) return CueKind.OTHER
        if (text.contains('♪') || text.contains('♫') ||
            text.contains('🎵') || text.contains('🎶')
        ) {
            return CueKind.SONG
        }
        if (songBracket.containsMatchIn(text)) return CueKind.SONG
        // Pure sound-effect / SDH bracket cue, e.g. [door slams]
        if (otherBracket.matches(text)) return CueKind.OTHER
        // Strip leading speaker label "RAVI:" then require letters
        val body = text.replace(Regex("""^[A-Z][A-Z .'-]{1,30}:\s*"""), "")
        return if (body.any { it.isLetter() }) {
            CueKind.DIALOGUE
        } else {
            CueKind.OTHER
        }
    }

    // ------------------------------------------------ subtitle timeline

    private data class Cue(
        val startMs: Long,
        val endMs: Long,
        val text: String,
    )

    private fun parseTimestamp(s: String): Long? {
        // 00:01:23,456 or 01:23.456
        val parts = s.trim().replace(',', '.').split(':')
        return try {
            val sec = parts.last().toDouble()
            var total = sec
            if (parts.size >= 2) total += parts[parts.size - 2].toInt() * 60
            if (parts.size >= 3) total += parts[parts.size - 3].toInt() * 3600
            (total * 1000).toLong()
        } catch (e: Exception) {
            null
        }
    }

    /** Parse SRT or VTT text into cues (tags stripped). */
    fun parseCues(content: String): List<Cue> {
        val cues = mutableListOf<Cue>()
        val timing = Regex(
            """(\d{1,2}:\d{2}(?::\d{2})?[.,]\d{1,3})\s*-->\s*(\d{1,2}:\d{2}(?::\d{2})?[.,]\d{1,3})"""
        )
        val lines = content.replace("\r\n", "\n").split('\n')
        var i = 0
        while (i < lines.size) {
            val m = timing.find(lines[i])
            if (m == null) {
                i++
                continue
            }
            val start = parseTimestamp(m.groupValues[1])
            val end = parseTimestamp(m.groupValues[2])
            val textLines = mutableListOf<String>()
            i++
            while (i < lines.size && lines[i].isNotBlank() &&
                !timing.containsMatchIn(lines[i])
            ) {
                textLines += lines[i]
                i++
            }
            if (start != null && end != null && end > start) {
                val text = textLines.joinToString(" ")
                    .replace(Regex("""<[^>]+>"""), "")
                    .replace(Regex("""\{\\[^}]*\}"""), "")
                    .trim()
                if (text.isNotEmpty()) cues += Cue(start, end, text)
            }
        }
        return cues.sortedBy { it.startMs }
    }

    /**
     * Cluster explicit song cues into song ranges. A cluster
     * becomes a range when it has >=3 song cues or spans
     * >=30s — a single ♪ sting is not a song. Dialogue cues
     * inside a cluster (song with a spoken line) don't break
     * it unless the gap is large. Range end = last song cue
     * end (lyrics usually run to the song's end).
     */
    fun songRangesFromSubtitle(content: String): List<SongRange> {
        val cues = parseCues(content)
        val songCues = cues.filter { classifyCue(it.text) == CueKind.SONG }
        if (songCues.isEmpty()) return emptyList()
        val ranges = mutableListOf<SongRange>()
        var clusterStart = songCues[0].startMs
        var clusterEnd = songCues[0].endMs
        var clusterCount = 1
        fun flush() {
            if (clusterCount >= 3 || clusterEnd - clusterStart >= 30_000L) {
                ranges += SongRange(clusterStart, clusterEnd)
            }
        }
        for (cue in songCues.drop(1)) {
            if (cue.startMs - clusterEnd <= 20_000L) {
                clusterEnd = maxOf(clusterEnd, cue.endMs)
                clusterCount++
            } else {
                flush()
                clusterStart = cue.startMs
                clusterEnd = cue.endMs
                clusterCount = 1
            }
        }
        flush()
        return ranges
    }

    // ------------------------------------------------ live cue tracker

    /**
     * Live cue state, fed from the player's text output.
     * Song is "confirmed" after 2 song cues within 45s (one
     * ♪ could be a sting) and ends after 15s without a song
     * cue or 2 dialogue cues in a row.
     */
    object LiveCues {
        @Volatile var songStartMs: Long = -1L
            private set
        @Volatile var lastSongCueMs: Long = -1L
            private set
        @Volatile var lastDialogueCueMs: Long = -1L
            private set
        @Volatile private var songCueCount: Int = 0
        @Volatile private var dialogueStreak: Int = 0

        fun reset() {
            songStartMs = -1L
            lastSongCueMs = -1L
            lastDialogueCueMs = -1L
            songCueCount = 0
            dialogueStreak = 0
        }

        fun onCue(text: String?, positionMs: Long) {
            when (classifyCue(text)) {
                CueKind.SONG -> {
                    if (lastSongCueMs < 0 ||
                        positionMs - lastSongCueMs > 45_000L ||
                        positionMs < lastSongCueMs
                    ) {
                        songStartMs = positionMs
                        songCueCount = 1
                    } else {
                        songCueCount++
                    }
                    lastSongCueMs = positionMs
                    dialogueStreak = 0
                }
                CueKind.DIALOGUE -> {
                    lastDialogueCueMs = positionMs
                    dialogueStreak++
                }
                CueKind.OTHER -> Unit
            }
        }

        /** Confirmed song playing at [positionMs]? */
        fun inSong(positionMs: Long): Boolean {
            if (songCueCount < 2 || lastSongCueMs < 0) return false
            if (positionMs - lastSongCueMs > 15_000L) return false
            if (dialogueStreak >= 2 &&
                lastDialogueCueMs > lastSongCueMs
            ) {
                return false
            }
            return positionMs >= songStartMs - 2_000L
        }
    }

    // ------------------------------------------------ audio heuristic

    /** One 250ms block of PCM features from the audio tap. */
    data class AudioFeature(
        val rms: Float,          // 0..1
        val bassRatio: Float,    // low-band energy / total, 0..1
        val stereoWidth: Float,  // side / total energy, 0..1
        val zeroCrossRate: Float // 0..1
    )

    /**
     * Rolling music-vs-dialogue scorer. Feed 250ms features;
     * [score] is 0..1 over the last ~20s. Pure and unit
     * tested with synthetic music/dialogue feature streams.
     */
    class MusicScorer(private val windowBlocks: Int = 80) {
        private val blocks = ArrayDeque<AudioFeature>()

        @Volatile var score: Float = 0f
            private set

        fun reset() {
            blocks.clear()
            score = 0f
        }

        fun add(f: AudioFeature): Float {
            blocks.addLast(f)
            while (blocks.size > windowBlocks) blocks.removeFirst()
            score = compute()
            return score
        }

        /** Seconds of audio currently in the window. */
        val windowSeconds: Float get() = blocks.size * 0.25f

        private fun compute(): Float {
            if (blocks.size < 16) return 0f // need >=4s
            val list = blocks.toList()
            val active = list.filter { it.rms > 0.02f }
            if (active.isEmpty()) return 0f
            // Songs: almost no silence. Dialogue: frequent pauses.
            val sustained = active.size.toFloat() / list.size
            // Bass: songs have kick/bass; dialogue very little.
            val bass = active.map { it.bassRatio }.average().toFloat()
            // Width: songs wide; dialogue center (width ~0).
            val width = active.map { it.stereoWidth }.average().toFloat()
            // Beat periodicity: autocorrelation of the energy
            // envelope at lags 0.5s..1.5s (40..120 BPM eighths/
            // quarters). Dialogue/action envelopes are aperiodic.
            val beat = beatPeriodicity(list.map { it.rms })
            // Level stability: songs stay loud; dialogue swings.
            val mean = active.map { it.rms }.average().toFloat()
            val variance = active.map {
                (it.rms - mean) * (it.rms - mean)
            }.average().toFloat()
            val stability = if (mean > 0f) {
                (1f - (sqrt(variance) / mean)).coerceIn(0f, 1f)
            } else {
                0f
            }
            val s = 0.30f * sustained +
                0.20f * (bass / 0.45f).coerceIn(0f, 1f) +
                0.15f * (width / 0.35f).coerceIn(0f, 1f) +
                0.25f * beat +
                0.10f * stability
            // Hard gates: silence-heavy or bass-free audio is
            // not a film song no matter the other features.
            return when {
                sustained < 0.55f -> minOf(s, 0.35f)
                bass < 0.08f -> minOf(s, 0.45f)
                else -> s.coerceIn(0f, 1f)
            }
        }

        private fun beatPeriodicity(env: List<Float>): Float {
            if (env.size < 24) return 0f
            val mean = env.average().toFloat()
            val centered = env.map { it - mean }
            val denom = centered.sumOf { (it * it).toDouble() }
            if (denom <= 1e-9) return 0f
            var best = 0f
            // Lag 2..6 blocks = 0.5s..1.5s
            for (lag in 2..6) {
                var num = 0.0
                for (i in 0 until centered.size - lag) {
                    num += centered[i] * centered[i + lag]
                }
                val corr = (num / denom).toFloat()
                if (corr > best) best = corr
            }
            return (best / 0.55f).coerceIn(0f, 1f)
        }
    }

    /**
     * Shared detector state between the audio tap (writer)
     * and the player UI loop (reader).
     */
    object AudioState {
        @Volatile var enabled: Boolean = false
        @Volatile var pcmActive: Boolean = false
        @Volatile var score: Float = 0f
        @Volatile var updatedAtWallMs: Long = 0L

        fun reset() {
            score = 0f
            pcmActive = false
            updatedAtWallMs = 0L
        }

        /** Score is fresh (tap running, not stale after seek). */
        fun freshScore(nowWallMs: Long): Float =
            if (pcmActive && nowWallMs - updatedAtWallMs < 3_000L) {
                score
            } else {
                0f
            }
    }

    /** Sensitivity presets: (suggest score, auto score, sustain sec). */
    fun thresholds(sensitivity: String?): Triple<Float, Float, Int> =
        when (sensitivity) {
            "high" -> Triple(0.55f, 0.72f, 10)
            "low" -> Triple(0.72f, 0.85f, 20)
            else -> Triple(0.63f, 0.78f, 15)
        }

    /** Absolute difference helper kept for tests/readability. */
    internal fun nearly(a: Float, b: Float): Boolean = abs(a - b) < 0.001f
}
