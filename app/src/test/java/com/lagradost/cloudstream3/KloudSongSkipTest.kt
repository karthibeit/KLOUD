package com.lagradost.cloudstream3

import com.lagradost.cloudstream3.kloud.KloudSongSkip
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
