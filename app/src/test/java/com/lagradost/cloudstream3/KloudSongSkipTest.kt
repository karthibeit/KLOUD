package com.lagradost.cloudstream3

import com.lagradost.cloudstream3.kloud.KloudSongSkip
import com.lagradost.cloudstream3.kloud.KloudSubtitleFilter
import com.lagradost.cloudstream3.kloud.KloudVoiceBoost
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.sin

class KloudSongSkipTest {

    @Test
    fun `classify song cues`() {
        assertEquals(
            KloudSongSkip.CueKind.SONG,
            KloudSongSkip.classifyCue("♪ Nee partha vizhi ♪")
        )
        assertEquals(
            KloudSongSkip.CueKind.SONG,
            KloudSongSkip.classifyCue("[music playing]")
        )
        assertEquals(
            KloudSongSkip.CueKind.SONG,
            KloudSongSkip.classifyCue("(singing in Tamil)")
        )
        assertEquals(
            KloudSongSkip.CueKind.DIALOGUE,
            KloudSongSkip.classifyCue("RAVI: Where are you going?")
        )
        assertEquals(
            KloudSongSkip.CueKind.OTHER,
            KloudSongSkip.classifyCue("[door slams]")
        )
        assertEquals(
            KloudSongSkip.CueKind.OTHER,
            KloudSongSkip.classifyCue("")
        )
    }

    @Test
    fun `subtitle timeline clusters song ranges`() {
        val srt = """
            1
            00:01:00,000 --> 00:01:03,000
            Hello, how are you?

            2
            00:05:00,000 --> 00:05:04,000
            ♪ First lyric line ♪

            3
            00:05:05,000 --> 00:05:09,000
            ♪ Second lyric line ♪

            4
            00:05:20,000 --> 00:05:24,000
            ♪ Third lyric line ♪

            5
            00:09:00,000 --> 00:09:03,000
            ♪ Short sting ♪

            6
            00:10:00,000 --> 00:10:03,000
            Back to dialogue.
        """.trimIndent()
        val ranges = KloudSongSkip.songRangesFromSubtitle(srt)
        assertEquals(1, ranges.size)
        assertEquals(300_000L, ranges[0].startMs)
        assertEquals(324_000L, ranges[0].endMs)
    }

    @Test
    fun `vtt timeline parses`() {
        val vtt = """
            WEBVTT

            00:02:00.000 --> 00:02:04.000
            [song starts]

            00:02:05.000 --> 00:02:09.000
            ♪ lyric ♪

            00:02:40.000 --> 00:02:44.000
            ♪ more lyric ♪
        """.trimIndent()
        val ranges = KloudSongSkip.songRangesFromSubtitle(vtt)
        assertEquals(1, ranges.size)
        assertEquals(120_000L, ranges[0].startMs)
    }

    @Test
    fun `live cues need two song cues`() {
        KloudSongSkip.LiveCues.reset()
        KloudSongSkip.LiveCues.onCue("♪ lyric ♪", 100_000L)
        assertFalse(KloudSongSkip.LiveCues.inSong(101_000L))
        KloudSongSkip.LiveCues.onCue("♪ lyric two ♪", 105_000L)
        assertTrue(KloudSongSkip.LiveCues.inSong(106_000L))
        // Dialogue resumes: song over.
        KloudSongSkip.LiveCues.onCue("Hello there", 120_000L)
        KloudSongSkip.LiveCues.onCue("How are you", 122_000L)
        assertFalse(KloudSongSkip.LiveCues.inSong(123_000L))
        KloudSongSkip.LiveCues.reset()
    }

    /** Synthetic film-song features: sustained, bass, wide, beat. */
    private fun musicFeatures(blocks: Int): List<KloudSongSkip.AudioFeature> =
        (0 until blocks).map { i ->
            val beat = 0.5f + 0.5f * sin(2 * PI * i / 4.0).toFloat()
            KloudSongSkip.AudioFeature(
                rms = 0.25f + 0.20f * beat,
                bassRatio = 0.45f,
                stereoWidth = 0.35f,
                zeroCrossRate = 0.08f,
            )
        }

    /** Synthetic dialogue: center, no bass, pauses between lines. */
    private fun dialogueFeatures(blocks: Int): List<KloudSongSkip.AudioFeature> =
        (0 until blocks).map { i ->
            val talking = (i % 12) < 7
            KloudSongSkip.AudioFeature(
                rms = if (talking) 0.12f + 0.05f * sin(i * 1.7).toFloat() else 0.005f,
                bassRatio = 0.04f,
                stereoWidth = 0.01f,
                zeroCrossRate = 0.15f,
            )
        }

    @Test
    fun `music scores high dialogue scores low`() {
        val music = KloudSongSkip.MusicScorer()
        musicFeatures(80).forEach { music.add(it) }
        assertTrue(
            "music score ${music.score}",
            music.score >= KloudSongSkip.thresholds("normal").first
        )

        val dialogue = KloudSongSkip.MusicScorer()
        dialogueFeatures(80).forEach { dialogue.add(it) }
        assertTrue(
            "dialogue score ${dialogue.score}",
            dialogue.score < 0.45f
        )
    }

    @Test
    fun `mute window estimates word position in cue`() {
        // Word near the end of a 4s cue starting at 10s.
        val text = "I told you already, that is bullshit man"
        val windows = KloudSubtitleFilter.muteWindows(
            10_000L, 14_000L, text
        )
        assertEquals(1, windows.size)
        val (start, end) = windows[0]
        // Proportional: word starts ~72% through the cue.
        assertTrue(start in 12_500L..13_200L)
        assertTrue(end - start >= 600L)
        assertTrue(end <= 14_250L)
        // Clean cue: no windows. Innocent substring: none.
        assertTrue(
            KloudSubtitleFilter.muteWindows(
                0L, 3_000L, "This class is classic"
            ).isEmpty()
        )
        // Tamil transliterated word mutes too.
        assertEquals(
            1,
            KloudSubtitleFilter.muteWindows(
                0L, 3_000L, "dei thevdiya paiya"
            ).size
        )
    }

    @Test
    fun `expanded vulgar list filters and spares innocent`() {
        val f = KloudSubtitleFilter
        // New English / mild kept / evasions.
        assertEquals("****", f.filter("shitshow"))
        assertEquals("****", f.filter("goddammit"))
        assertEquals("****", f.filter("sexy"))
        assertEquals("****", f.filter("hell"))
        assertEquals("**** off", f.filter("f*** off"))
        assertEquals("**** happens", f.filter("sh*t happens"))
        assertEquals("****", f.filter("a**hole"))
        assertEquals("****", f.filter("f.u.c.k"))
        assertEquals("mother-****", f.filter("mother-fucker"))
        // Indian transliterated: Tamil/Hindi/Malayalam/
        // Telugu/Kannada.
        assertEquals(
            "dei **** paiya", f.filter("dei thevudiya paiya")
        )
        assertEquals("****", f.filter("lavada"))
        assertEquals("****", f.filter("chutiya"))
        assertEquals("****", f.filter("madarchod"))
        assertEquals("****", f.filter("myre"))
        assertEquals("****", f.filter("lanjakoduka"))
        assertEquals("****", f.filter("sulemaga"))
        // Innocent words containing listed substrings.
        val innocent = listOf(
            "class", "classic", "bass", "Scunthorpe",
            "sexton", "cocktail", "assassin", "analysis",
            "therapist", "peacock", "hello", "shell",
            "damnation", "Essex", "embarrassment",
            "grasshopper", "shellfish"
        )
        innocent.forEach {
            assertEquals(it, f.filter(it))
            assertTrue(!f.containsVulgar(it))
        }
    }

    @Test
    fun `voice boost gains and limiter`() {
        // v2.1 strong curve: voice must rise in absolute
        // terms at High (old normalize cancelled the boost).
        val g = KloudVoiceBoost.gains(1f)
        assertTrue(g.midGain > 2.5f)
        assertTrue(g.sideGain < 0.15f)
        assertTrue(g.centerGain > 2.7f)
        assertTrue(g.otherGain < 0.3f)
        assertTrue(g.lfeGain < g.otherGain)
        assertTrue(g.normalize > 0.75f)
        assertTrue(g.midGain * g.normalize > 2f)
        val off = KloudVoiceBoost.gains(0f)
        assertEquals(1f, off.midGain, 0.001f)
        assertEquals(1f, off.sideGain, 0.001f)
        assertEquals(0f, KloudVoiceBoost.strengthForLevel("off"), 0.001f)
        assertTrue(
            KloudVoiceBoost.strengthForLevel("high") >
                KloudVoiceBoost.strengthForLevel("medium")
        )
        assertTrue(
            KloudVoiceBoost.strengthForLevel("medium") >
                KloudVoiceBoost.strengthForLevel("low")
        )
        // Soft limiter: linear below knee, capped below 1.
        assertEquals(0.5f, KloudVoiceBoost.softLimit(0.5f), 0.001f)
        assertTrue(KloudVoiceBoost.softLimit(3f) < 1f)
        assertTrue(KloudVoiceBoost.softLimit(-3f) > -1f)
    }

    @Test
    fun `voice boost stereo center up side down`() {
        val dsp = KloudVoiceBoost.Dsp(48000)
        // Pure center dialogue (L == R): boosted.
        var centerOut = 0f
        repeat(4800) {
            val frame = floatArrayOf(0.3f, 0.3f)
            dsp.processFrame(frame, 1f)
            centerOut = frame[0]
        }
        assertTrue("center $centerOut", centerOut > 0.3f)
        // Pure side music (L == -R): attenuated hard.
        dsp.reset()
        var sideOut = 0f
        repeat(4800) {
            val frame = floatArrayOf(0.3f, -0.3f)
            dsp.processFrame(frame, 1f)
            sideOut = frame[0]
        }
        assertTrue("side $sideOut", sideOut < 0.15f)
        // Strength 0: untouched.
        val frame = floatArrayOf(0.3f, -0.2f)
        dsp.processFrame(frame, 0f)
        assertEquals(0.3f, frame[0], 0.001f)
        assertEquals(-0.2f, frame[1], 0.001f)
    }

    @Test
    fun `voice boost 5-1 center up others down`() {
        val dsp = KloudVoiceBoost.Dsp(48000)
        var center = 0f
        var front = 0f
        var lfe = 0f
        repeat(4800) {
            // FL FR FC LFE BL BR all at 0.3
            val frame = floatArrayOf(0.3f, 0.3f, 0.3f, 0.3f, 0.3f, 0.3f)
            dsp.processFrame(frame, 1f)
            front = frame[0]
            center = frame[2]
            lfe = frame[3]
        }
        assertTrue("center $center", center > 0.3f)
        assertTrue("front $front", front < 0.3f)
        assertTrue("lfe $lfe", lfe < front)
        assertTrue(center > front * 2f)
    }

    @Test
    fun `voice boost high audible db change`() {
        // Synthetic: center voice 1kHz vs wide music
        // (L=-R 180Hz). High must lift voice >+6dB RMS and
        // drop wide music <-15dB RMS (mirror-measured
        // +8.4dB / -20.4dB).
        fun rmsDb(mode: String): Double {
            val dsp = KloudVoiceBoost.Dsp(48000)
            var ein = 0.0
            var eout = 0.0
            for (i in 0 until 96000) {
                val t = i / 48000.0
                val frame = if (mode == "voice") {
                    val v = (0.25 * sin(2 * PI * 1000 * t))
                        .toFloat()
                    floatArrayOf(v, v)
                } else {
                    val m = (0.35 * sin(2 * PI * 180 * t))
                        .toFloat()
                    floatArrayOf(m, -m)
                }
                val inL = frame[0]
                dsp.processFrame(frame, 1f)
                if (i > 24000) {
                    ein += inL * inL
                    eout += frame[0] * frame[0]
                }
            }
            return 10 * kotlin.math.log10(eout / ein)
        }
        assertTrue("voice ${rmsDb("voice")}", rmsDb("voice") > 6.0)
        assertTrue("music ${rmsDb("music")}", rmsDb("music") < -15.0)
        // Diagnostic label for the player toast.
        KloudVoiceBoost.State.pcmActive = true
        KloudVoiceBoost.State.channelCount = 2
        assertEquals(
            "Stereo PCM",
            KloudVoiceBoost.State.audioStateLabel()
        )
        KloudVoiceBoost.State.channelCount = 6
        assertEquals(
            "5.1 PCM",
            KloudVoiceBoost.State.audioStateLabel()
        )
        KloudVoiceBoost.State.pcmActive = false
        assertTrue(
            KloudVoiceBoost.State.audioStateLabel()
                .startsWith("Passthrough")
        )
    }

    @Test
    fun `silence scores zero`() {
        val scorer = KloudSongSkip.MusicScorer()
        repeat(80) {
            scorer.add(
                KloudSongSkip.AudioFeature(0.001f, 0f, 0f, 0f)
            )
        }
        assertEquals(0f, scorer.score, 0.001f)
    }
}
