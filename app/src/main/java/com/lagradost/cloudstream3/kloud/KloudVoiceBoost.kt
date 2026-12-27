package com.lagradost.cloudstream3.kloud

import kotlin.math.abs
import kotlin.math.tanh

/**
 * Kloud Dialogue Boost v2: voice up, music/background down.
 *
 * Before this, "dialogue boost" was only a voice-band
 * Equalizer (+7.5dB speech band) — it lifted everything in
 * that band, music included, and could not reduce the
 * background. This adds real separation on PCM audio:
 *
 * - Stereo: mid-side. Dialogue usually sits in the center
 *   (mid = (L+R)/2); music/effects spread to the sides
 *   (side = (L-R)/2). Boost mid, attenuate side, plus a
 *   voice-band (300Hz-3.4kHz) emphasis on the mid.
 * - 5.1/7.1 PCM: dialogue is mostly the center channel.
 *   Center gain up, L/R/surrounds (music) down, LFE down
 *   more, voice-band emphasis on center.
 * - Mono: voice-band emphasis only.
 *
 * Soft limiter keeps peaks below full scale so combining
 * with volume boost / night compressor / dialogue EQ does
 * not clip harshly. Strength ramps over ~250ms on change.
 *
 * PCM only: Dolby/DTS bitstream passthrough bypasses
 * AudioProcessors entirely (same limit as song detection);
 * switch audio track/output to stereo/PCM to use it.
 */
object KloudVoiceBoost {

    /** Live state read by the audio processor each buffer. */
    object State {
        @Volatile var targetStrength: Float = 0f
        @Volatile var pcmActive: Boolean = false
        // Diagnostic for the player toast: what audio format
        // actually reaches the processor. formatKnown stays
        // false until configure() runs; if playback is running
        // and pcmActive is false, audio is bitstream
        // passthrough (processors bypassed entirely).
        @Volatile var formatKnown: Boolean = false
        @Volatile var channelCount: Int = 0
        @Volatile var encodingLabel: String = ""

        /** e.g. "Stereo PCM", "5.1 PCM", "Passthrough". */
        fun audioStateLabel(): String = when {
            pcmActive -> when (channelCount) {
                1 -> "Mono PCM"
                2 -> "Stereo PCM"
                6 -> "5.1 PCM"
                8 -> "7.1 PCM"
                else -> "$channelCount.0 PCM"
            }
            formatKnown -> "Passthrough — switch to PCM/stereo"
            else -> "Passthrough — switch to PCM/stereo"
        }
    }

    fun strengthForLevel(level: String): Float = when (level) {
        "low" -> 0.45f
        "medium" -> 0.75f
        "high" -> 1f
        else -> 0f // off
    }

    data class Gains(
        val midGain: Float,
        val sideGain: Float,
        val centerGain: Float,
        val otherGain: Float,
        val lfeGain: Float,
        val voiceBandGain: Float,
        val normalize: Float,
    )

    fun gains(strength: Float): Gains {
        val s = strength.coerceIn(0f, 1f)
        // v2.1 (Karthi: "I didn't see different"): the old
        // curve normalized overall level down so much that
        // voice rose only ~+2dB at High — inaudible when the
        // BGM is also center-heavy (common in Tamil mixes).
        // Now voice rises in absolute terms at High
        // (mid 2.6 x normalize 0.8 = +6.4dB before the
        // voice-band add) and wide music drops ~-20dB; the
        // soft limiter absorbs peaks instead of normalize.
        return Gains(
            // Stereo center image up, wide music/effects down.
            midGain = 1f + 1.6f * s,
            sideGain = 1f - 0.88f * s,
            // Multichannel: center (dialogue) up, rest down.
            centerGain = 1f + 1.8f * s,
            otherGain = 1f - 0.72f * s,
            lfeGain = 1f - 0.85f * s,
            // Extra voice-band emphasis on mid/center.
            voiceBandGain = 0.9f * s,
            // Mild headroom only — must not cancel the boost.
            normalize = 1f / (1f + 0.25f * s),
        )
    }

    /** Soft limiter: linear to 0.85, then tanh knee to <1. */
    fun softLimit(x: Float): Float {
        val a = abs(x)
        if (a <= 0.85f) return x
        val over = (a - 0.85f) / 0.15f
        val y = 0.85f + 0.15f * tanh(over.toDouble()).toFloat()
        return if (x < 0f) -y else y
    }

    /**
     * Stateful per-stream DSP. One instance per processor;
     * call [reset] on flush/format change.
     */
    class Dsp(private val sampleRate: Int) {
        private var low300 = 0f
        private var low3400 = 0f
        private val alpha300 = alpha(300.0)
        private val alpha3400 = alpha(3400.0)

        private fun alpha(freqHz: Double): Float =
            (1.0 - kotlin.math.exp(
                -2.0 * Math.PI * freqHz / sampleRate
            )).toFloat()

        fun reset() {
            low300 = 0f
            low3400 = 0f
        }

        /** Voice-band (300Hz-3.4kHz) component of [x]. */
        private fun voiceBand(x: Float): Float {
            low300 += alpha300 * (x - low300)
            low3400 += alpha3400 * (x - low3400)
            return low3400 - low300
        }

        /**
         * Dialogue emphasis: boost [x], add its voice band,
         * and cut its low-frequency (BGM bass) component —
         * center-heavy BGM lives under 300Hz, dialogue
         * intelligibility lives above it.
         */
        private fun emphasize(
            x: Float,
            gain: Float,
            g: Gains,
            strength: Float,
        ): Float {
            val band = voiceBand(x)
            val bassCut = 0.55f * strength * low300
            return (x * gain + g.voiceBandGain * band - bassCut) *
                g.normalize
        }

        /**
         * Process one frame in place. [frame] length =
         * channel count. Channel order assumed standard
         * PCM: FL FR FC LFE BL BR [SL SR].
         */
        fun processFrame(frame: FloatArray, strength: Float) {
            if (strength <= 0.001f) return
            val g = gains(strength)
            when {
                frame.size == 1 -> {
                    frame[0] = softLimit(
                        emphasize(frame[0], g.midGain, g, strength)
                    )
                }
                frame.size == 2 -> {
                    val mid = (frame[0] + frame[1]) / 2f
                    val side = (frame[0] - frame[1]) / 2f
                    val midOut = emphasize(
                        mid, g.midGain, g, strength
                    )
                    val sideOut = side * g.sideGain * g.normalize
                    frame[0] = softLimit(midOut + sideOut)
                    frame[1] = softLimit(midOut - sideOut)
                }
                else -> {
                    for (ch in frame.indices) {
                        frame[ch] = when (ch) {
                            2 -> softLimit( // center = dialogue
                                emphasize(
                                    frame[ch], g.centerGain, g,
                                    strength
                                )
                            )
                            3 -> softLimit(
                                frame[ch] * g.lfeGain * g.normalize
                            )
                            else -> softLimit(
                                frame[ch] * g.otherGain *
                                    g.normalize
                            )
                        }
                    }
                }
            }
        }
    }
}
