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
    private var encoding = C.ENCODING_INVALID
    private var sampleRate = 48000
    private var channelCount = 2
    private var outputBuffer: ByteBuffer = AudioProcessor.EMPTY_BUFFER
    private var inputEnded = false

    private var dsp = KloudVoiceBoost.Dsp(sampleRate)
    private var currentStrength = 0f

    override fun configure(inputAudioFormat: AudioFormat): AudioFormat {
        format = inputAudioFormat
        encoding = inputAudioFormat.encoding
        // All PCM depths, not just 16-bit/float: FFmpeg-decoded
        // DTS/TrueHD/FLAC can arrive as 24/32-bit, which used
        // to be a silent no-op (isActive false, no processing,
        // no hint). Bitstream encodings (AC3/DTS raw) still
        // bypass processors entirely in passthrough.
        if (isPcm(encoding)) {
            sampleRate = inputAudioFormat.sampleRate
            channelCount = inputAudioFormat.channelCount.coerceAtLeast(1)
            dsp = KloudVoiceBoost.Dsp(sampleRate)
            KloudVoiceBoost.State.pcmActive = true
            KloudVoiceBoost.State.formatKnown = true
            KloudVoiceBoost.State.channelCount = channelCount
            KloudVoiceBoost.State.encodingLabel =
                encodingLabel(encoding)
        } else {
            KloudVoiceBoost.State.pcmActive = false
            KloudVoiceBoost.State.formatKnown = true
            KloudVoiceBoost.State.channelCount =
                inputAudioFormat.channelCount
            KloudVoiceBoost.State.encodingLabel =
                encodingLabel(encoding)
        }
        return inputAudioFormat
    }

    override fun isActive(): Boolean =
        format != AudioFormat.NOT_SET && isPcm(format.encoding)

    private fun isPcm(enc: Int): Boolean =
        enc == C.ENCODING_PCM_8BIT ||
            enc == C.ENCODING_PCM_16BIT ||
            enc == C.ENCODING_PCM_24BIT ||
            enc == C.ENCODING_PCM_32BIT ||
            enc == C.ENCODING_PCM_FLOAT

    private fun encodingLabel(enc: Int): String = when (enc) {
        C.ENCODING_PCM_8BIT -> "PCM 8-bit"
        C.ENCODING_PCM_16BIT -> "PCM 16-bit"
        C.ENCODING_PCM_24BIT -> "PCM 24-bit"
        C.ENCODING_PCM_32BIT -> "PCM 32-bit"
        C.ENCODING_PCM_FLOAT -> "PCM float"
        else -> "bitstream"
    }

    private val bytesPerSample: Int
        get() = when (encoding) {
            C.ENCODING_PCM_8BIT -> 1
            C.ENCODING_PCM_24BIT -> 3
            C.ENCODING_PCM_32BIT,
            C.ENCODING_PCM_FLOAT -> 4
            else -> 2
        }

    private fun readSample(input: ByteBuffer): Float =
        when (encoding) {
            C.ENCODING_PCM_FLOAT -> input.getFloat()
            C.ENCODING_PCM_8BIT ->
                ((input.get().toInt() and 0xFF) - 128) / 128f
            C.ENCODING_PCM_24BIT -> {
                val b0 = input.get().toInt() and 0xFF
                val b1 = input.get().toInt() and 0xFF
                val b2 = input.get().toInt() // sign byte
                ((b2 shl 16) or (b1 shl 8) or b0) / 8388608f
            }
            C.ENCODING_PCM_32BIT -> input.getInt() / 2147483648f
            else -> input.getShort() / 32768f
        }

    private fun writeSample(out: ByteBuffer, v: Float) {
        when (encoding) {
            C.ENCODING_PCM_FLOAT -> out.putFloat(v)
            C.ENCODING_PCM_8BIT -> out.put(
                ((v * 127f).toInt().coerceIn(-128, 127) + 128)
                    .toByte()
            )
            C.ENCODING_PCM_24BIT -> {
                val i = (v * 8388607f).toInt()
                    .coerceIn(-8388608, 8388607)
                out.put((i and 0xFF).toByte())
                out.put(((i shr 8) and 0xFF).toByte())
                out.put(((i shr 16) and 0xFF).toByte())
            }
            C.ENCODING_PCM_32BIT -> out.putInt(
                (v * 2147483647f).toLong()
                    .coerceIn(-2147483648L, 2147483647L).toInt()
            )
            else -> out.putShort(
                (v * 32767f).toInt()
                    .coerceIn(-32768, 32767).toShort()
            )
        }
    }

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
        val frameCount = input.remaining() /
            (channelCount * bytesPerSample)
        val frame = FloatArray(channelCount)
        // ~250ms ramp toward target strength.
        val step = 1f / (sampleRate * 0.25f)
        repeat(frameCount) {
            for (ch in 0 until channelCount) {
                frame[ch] = readSample(input)
            }
            if (abs(currentStrength - target) > step) {
                currentStrength +=
                    if (target > currentStrength) step else -step
            } else {
                currentStrength = target
            }
            dsp.processFrame(frame, currentStrength)
            for (ch in 0 until channelCount) {
                writeSample(out, frame[ch])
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
        encoding = C.ENCODING_INVALID
        currentStrength = 0f
        KloudVoiceBoost.State.pcmActive = false
        KloudVoiceBoost.State.formatKnown = false
        KloudVoiceBoost.State.channelCount = 0
        KloudVoiceBoost.State.encodingLabel = ""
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
