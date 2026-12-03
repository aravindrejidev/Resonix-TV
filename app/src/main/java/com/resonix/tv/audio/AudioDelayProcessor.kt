package com.resonix.tv.audio

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import java.nio.ByteBuffer

/**
 * "Audio delay": moves the sound a little later or earlier than the picture (soundbars and AV
 * receivers often add a delay of their own, so the voices come after the lips).
 *
 * How: the video follows the sound's clock, so
 *  - delay + : a stretch of silence is put in front of the sound, the sound is heard later;
 *  - delay - : the first part of the sound is thrown away, the sound is heard earlier.
 * That is done once after every seek, and once more whenever the setting changes while playing.
 * There is no buffer and no change while the delay is 0: the bytes are only copied.
 * Works for 16-bit and float PCM; other formats (encoded passthrough) pass through untouched.
 */
@OptIn(UnstableApi::class)
class AudioDelayProcessor : BaseAudioProcessor() {

    /** Delay in milliseconds: + plays the sound later, - earlier. May change while a movie plays. */
    @Volatile
    var delayMs: Int = 0

    private var sampleRate = 0
    private var frameSize = 0

    /** The delay that is already built into the running stream. */
    private var appliedMs = 0

    /** More than 0: silent frames still to insert. Less than 0: sound frames still to throw away. */
    private var owedFrames = 0L

    private val silence = ByteArray(16 * 1024)

    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        val floatPcm = inputAudioFormat.encoding == C.ENCODING_PCM_FLOAT
        if (!floatPcm && inputAudioFormat.encoding != C.ENCODING_PCM_16BIT) {
            return AudioProcessor.AudioFormat.NOT_SET // inactive: pass through
        }
        sampleRate = inputAudioFormat.sampleRate
        frameSize = inputAudioFormat.channelCount * if (floatPcm) 4 else 2
        return inputAudioFormat // same format in and out
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        if (!inputBuffer.hasRemaining()) return

        val wanted = delayMs
        if (wanted != appliedMs) {
            owedFrames += (wanted - appliedMs).toLong() * sampleRate / 1000L
            appliedMs = wanted
        }

        if (owedFrames < 0L) {
            // The sound has to come earlier: skip its first part (maybe over several blocks).
            val skipFrames = minOf(-owedFrames, (inputBuffer.remaining() / frameSize).toLong())
            inputBuffer.position(inputBuffer.position() + (skipFrames * frameSize).toInt())
            owedFrames += skipFrames
            if (!inputBuffer.hasRemaining()) return
        }

        if (owedFrames > 0L) {
            // The sound has to come later: silence first, then the sound.
            val silenceBytes = (owedFrames * frameSize).toInt()
            val output = replaceOutputBuffer(silenceBytes + inputBuffer.remaining())
            var left = silenceBytes
            while (left > 0) {
                val chunk = minOf(left, silence.size)
                output.put(silence, 0, chunk)
                left -= chunk
            }
            output.put(inputBuffer)
            output.flip()
            owedFrames = 0L
        } else {
            val output = replaceOutputBuffer(inputBuffer.remaining())
            output.put(inputBuffer)
            output.flip()
        }
    }

    override fun onFlush(streamMetadata: AudioProcessor.StreamMetadata) {
        // A new stretch of sound starts (seek, new file): the delay has to be built in again.
        appliedMs = 0
        owedFrames = 0L
    }

    override fun onReset() {
        appliedMs = 0
        owedFrames = 0L
        sampleRate = 0
        frameSize = 0
    }
}
