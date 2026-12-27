package com.lagradost.cloudstream3.ui.player

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.AudioProcessor.AudioFormat
import androidx.media3.common.util.UnstableApi
import com.lagradost.cloudstream3.kloud.KloudVoiceBoost
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs

/**
 * Kloud Dialogue Boost v2 processor: voice up, music/
 * background down (mid-side for stereo, center-channel
 * for 5.1/7.1 PCM). See [KloudVoiceBoost] for the DSP.
 *
 * Always in the PCM chain; strength 0 = plain copy, so
 * changing the level takes effect on the next buffer with
 * a ~250ms ramp (no clicks). Bitstream passthrough
 * (Dolby/DTS raw) bypasses processors entirely — then
 * [KloudVoiceBoost.State.pcmActive] stays false.
 */
@OptIn(UnstableApi::class)
class KloudVoiceBoostProcessor : AudioProcessor {

    private var format = AudioFormat.NOT_SET
    private var isFloat = false
    private var sampleRate = 48000
    private var channelCount = 2
    private var outputBuffer: ByteBuffer = AudioProcessor.EMPTY_BUFFER
    private var inputEnded = false

    private var dsp = KloudVoiceBoost.Dsp(sampleRate)
    private var currentStrength = 0f

    override fun configure(inputAudioFormat: AudioFormat): AudioFormat {
        format = inputAudioFormat
        if (inputAudioFormat.encoding == C.ENCODING_PCM_16BIT ||
            inputAudioFormat.encoding == C.ENCODING_PCM_FLOAT
        ) {
            isFloat = inputAudioFormat.encoding == C.ENCODING_PCM_FLOAT
            sampleRate = inputAudioFormat.sampleRate
            channelCount = inputAudioFormat.channelCount.coerceAtLeast(1)
            dsp = KloudVoiceBoost.Dsp(sampleRate)
            KloudVoiceBoost.State.pcmActive = true
        } else {
            KloudVoiceBoost.State.pcmActive = false
        }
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
        val target = KloudVoiceBoost.State.targetStrength
        if (target <= 0.001f && currentStrength <= 0.001f) {
            out.put(inputBuffer)
            out.flip()
            return
        }
        try {
            process(
                inputBuffer.duplicate().order(ByteOrder.nativeOrder()),
                out, target
            )
            inputBuffer.position(inputBuffer.limit())
        } catch (e: Exception) {
            // DSP must never break playback: plain copy.
            out.clear()
            out.put(inputBuffer)
        }
        out.flip()
    }

    private fun process(input: ByteBuffer, out: ByteBuffer, target: Float) {
        val bytesPerSample = if (isFloat) 4 else 2
        val frameCount = input.remaining() /
            (channelCount * bytesPerSample)
        val frame = FloatArray(channelCount)
        // ~250ms ramp toward target strength.
        val step = 1f / (sampleRate * 0.25f)
        repeat(frameCount) {
            for (ch in 0 until channelCount) {
                frame[ch] = if (isFloat) {
                    input.getFloat()
                } else {
                    input.getShort() / 32768f
                }
            }
            if (abs(currentStrength - target) > step) {
                currentStrength +=
                    if (target > currentStrength) step else -step
            } else {
                currentStrength = target
            }
            dsp.processFrame(frame, currentStrength)
            for (ch in 0 until channelCount) {
                if (isFloat) {
                    out.putFloat(frame[ch])
                } else {
                    val v = (frame[ch] * 32767f)
                        .toInt().coerceIn(-32768, 32767)
                    out.putShort(v.toShort())
                }
            }
        }
        // Trailing partial frame bytes, if any: copy raw.
        while (input.hasRemaining()) out.put(input.get())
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
        dsp.reset()
        outputBuffer = AudioProcessor.EMPTY_BUFFER
        inputEnded = false
    }

    override fun reset() {
        flush()
        format = AudioFormat.NOT_SET
        currentStrength = 0f
        KloudVoiceBoost.State.pcmActive = false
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
