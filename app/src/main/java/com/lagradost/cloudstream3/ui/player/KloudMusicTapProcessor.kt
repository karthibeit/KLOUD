package com.lagradost.cloudstream3.ui.player

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.AudioProcessor.AudioFormat
import androidx.media3.common.util.UnstableApi
import com.lagradost.cloudstream3.kloud.KloudSongSkip
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Kloud song detection audio tap. Passthrough AudioProcessor:
 * samples are copied unchanged; a downmixed copy is analyzed
 * in 250ms blocks (RMS, bass ratio via one-pole lowpass,
 * stereo width, zero-crossing rate) and fed to the music
 * scorer. This is what makes song detection work with NO
 * subtitles.
 *
 * Only PCM reaches an AudioProcessor. Bitstream passthrough
 * (Dolby/DTS raw to a receiver) bypasses the sink processors
 * entirely — then [KloudSongSkip.AudioState.pcmActive] stays
 * false and detection falls back to subtitles/manual mark.
 * When song skip is off, analysis is skipped (plain copy).
 */
@OptIn(UnstableApi::class)
class KloudMusicTapProcessor : AudioProcessor {

    private var format = AudioFormat.NOT_SET
    private var isFloat = false
    private var sampleRate = 48000
    private var channelCount = 2
    private var outputBuffer: ByteBuffer = AudioProcessor.EMPTY_BUFFER
    private var inputEnded = false

    private val scorer = KloudSongSkip.MusicScorer()

    // Per-block accumulators (250ms of frames)
    private var blockFrames = 0
    private var sumSq = 0.0
    private var sumSqLow = 0.0
    private var sumSqSide = 0.0
    private var zeroCrossings = 0
    private var prevMono = 0f
    private var lowState = 0f

    override fun configure(inputAudioFormat: AudioFormat): AudioFormat {
        format = inputAudioFormat
        if (inputAudioFormat.encoding == C.ENCODING_PCM_16BIT ||
            inputAudioFormat.encoding == C.ENCODING_PCM_FLOAT
        ) {
            isFloat = inputAudioFormat.encoding == C.ENCODING_PCM_FLOAT
            sampleRate = inputAudioFormat.sampleRate
            channelCount = inputAudioFormat.channelCount.coerceAtLeast(1)
            KloudSongSkip.AudioState.pcmActive = true
        } else {
            KloudSongSkip.AudioState.pcmActive = false
        }
        scorer.reset()
        resetBlock()
        return inputAudioFormat
    }

    override fun isActive(): Boolean =
        format != AudioFormat.NOT_SET &&
            (format.encoding == C.ENCODING_PCM_16BIT ||
                format.encoding == C.ENCODING_PCM_FLOAT)

    override fun queueInput(inputBuffer: ByteBuffer) {
        if (!inputBuffer.hasRemaining()) return
        val remaining = inputBuffer.remaining()
        val out = replaceOutputBuffer(remaining)
        if (!KloudSongSkip.AudioState.enabled) {
            out.put(inputBuffer)
            out.flip()
            return
        }
        // Analyze from a duplicate so the copy stays trivial.
        try {
            analyze(inputBuffer.duplicate().order(ByteOrder.nativeOrder()))
        } catch (e: Exception) {
            // Analysis must never break playback.
        }
        out.put(inputBuffer)
        out.flip()
    }

    private fun analyze(buf: ByteBuffer) {
        val bytesPerSample = if (isFloat) 4 else 2
        val frameCount = buf.remaining() / (channelCount * bytesPerSample)
        // One-pole lowpass ~150Hz for bass energy.
        val alpha = (1.0 - kotlin.math.exp(
            -2.0 * Math.PI * 150.0 / sampleRate
        )).toFloat()
        val blockTarget = sampleRate / 4 // 250ms
        repeat(frameCount) {
            var mono = 0f
            var left = 0f
            var right = 0f
            for (ch in 0 until channelCount) {
                val s = if (isFloat) buf.getFloat() else buf.getShort() / 32768f
                mono += s
                if (ch == 0) left = s
                if (ch == 1) right = s
            }
            mono /= channelCount
            lowState += alpha * (mono - lowState)
            sumSq += (mono * mono).toDouble()
            sumSqLow += (lowState * lowState).toDouble()
            if (channelCount >= 2) {
                val side = (left - right) / 2f
                sumSqSide += (side * side).toDouble()
            }
            if ((prevMono < 0f && mono >= 0f) ||
                (prevMono >= 0f && mono < 0f)
            ) {
                zeroCrossings++
            }
            prevMono = mono
            blockFrames++
            if (blockFrames >= blockTarget) emitBlock()
        }
    }

    private fun emitBlock() {
        if (blockFrames == 0) return
        val rms = sqrt(sumSq / blockFrames).toFloat()
        val bassRatio = if (sumSq > 1e-12) {
            (sumSqLow / sumSq).toFloat().coerceIn(0f, 1f)
        } else {
            0f
        }
        val width = if (sumSq > 1e-12 && channelCount >= 2) {
            (sumSqSide / sumSq).toFloat().coerceIn(0f, 1f)
        } else {
            0f
        }
        val zcr = (zeroCrossings.toFloat() / blockFrames).coerceIn(0f, 1f)
        val score = scorer.add(
            KloudSongSkip.AudioFeature(
                rms = rms.coerceIn(0f, 1f),
                bassRatio = bassRatio,
                stereoWidth = width,
                zeroCrossRate = zcr,
            )
        )
        KloudSongSkip.AudioState.score = score
        KloudSongSkip.AudioState.updatedAtWallMs =
            System.currentTimeMillis()
        resetBlock()
    }

    private fun resetBlock() {
        blockFrames = 0
        sumSq = 0.0
        sumSqLow = 0.0
        sumSqSide = 0.0
        zeroCrossings = 0
        // keep lowState/prevMono for continuity
        if (abs(lowState) > 1f) lowState = 0f
    }

    override fun queueEndOfStream() {
        inputEnded = true
    }

    override fun getOutput(): ByteBuffer {
        val out = outputBuffer
        outputBuffer = AudioProcessor.EMPTY_BUFFER
        return out
    }

    override fun isEnded(): Boolean =
        inputEnded && outputBuffer === AudioProcessor.EMPTY_BUFFER

    @Suppress("OVERRIDE_DEPRECATION")
    override fun flush() {
        // Seek: stale music state must not trigger a suggestion
        // at the new position.
        scorer.reset()
        resetBlock()
        lowState = 0f
        prevMono = 0f
        KloudSongSkip.AudioState.score = 0f
        outputBuffer = AudioProcessor.EMPTY_BUFFER
        inputEnded = false
    }

    override fun reset() {
        flush()
        format = AudioFormat.NOT_SET
        KloudSongSkip.AudioState.pcmActive = false
    }

    private fun replaceOutputBuffer(size: Int): ByteBuffer {
        if (outputBuffer.capacity() < size) {
            outputBuffer = ByteBuffer.allocateDirect(size)
                .order(ByteOrder.nativeOrder())
        } else {
            outputBuffer.clear()
        }
        return outputBuffer
    }
}
