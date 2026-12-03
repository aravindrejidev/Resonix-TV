package com.resonix.tv.player

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.media3.exoplayer.ExoPlayer
import com.resonix.tv.audio.AudioPipeline
import com.resonix.tv.data.SettingsStore
import kotlin.math.abs

/** Playback speeds the Sync tab steps through. */
private val SPEEDS = listOf(0.5f, 0.75f, 1f, 1.25f, 1.5f, 1.75f, 2f)

/**
 * The fine adjustments of one movie, changed from the audio panel while it plays:
 *  - playback speed        (this movie only; the next one starts at 1x)
 *  - subtitle delay        (this movie only: every subtitle file is timed differently)
 *  - audio delay           (remembered: it belongs to the TV and its speakers)
 *  - picture zoom and vertical scale (remembered, like Fit / Zoom / Stretch)
 * Compose reads the values, so the panel and the picture update at once.
 */
@Stable
class PlayerTuning(private val exo: ExoPlayer, private val settings: SettingsStore) {

    var speed by mutableFloatStateOf(1f)
        private set

    /** + shows the subtitles later, - earlier. */
    var subtitleDelayMs by mutableIntStateOf(0)
        private set

    val audioDelayMs: Int get() = settings.audioDelayMs
    val zoomPercent: Int get() = settings.zoomPercent
    val verticalPercent: Int get() = settings.verticalPercent

    init {
        // A new movie: subtitles in time, the remembered sound delay is put to work.
        SubtitleTiming.delayMs = 0
        AudioPipeline.audioDelay.delayMs = settings.audioDelayMs
    }

    // ---------------------------------------------------------------- speed

    fun stepSpeed(direction: Int) {
        val current = SPEEDS.indexOfFirst { abs(it - speed) < 0.01f }.let { if (it < 0) SPEEDS.indexOf(1f) else it }
        applySpeed(SPEEDS[(current + direction).coerceIn(0, SPEEDS.lastIndex)])
    }

    fun resetSpeed() = applySpeed(1f)

    private fun applySpeed(value: Float) {
        speed = value
        exo.setPlaybackSpeed(value) // the pitch stays the same: Media3 stretches the sound
    }

    // ---------------------------------------------------------------- subtitle delay

    fun stepSubtitleDelay(direction: Int, fast: Boolean) {
        applySubtitleDelay(subtitleDelayMs + direction * if (fast) 500 else 100)
    }

    fun resetSubtitleDelay() = applySubtitleDelay(0)

    private fun applySubtitleDelay(milliseconds: Int) {
        subtitleDelayMs = milliseconds.coerceIn(-SUBTITLE_DELAY_LIMIT_MS, SUBTITLE_DELAY_LIMIT_MS)
        SubtitleTiming.delayMs = subtitleDelayMs
    }

    // ---------------------------------------------------------------- audio delay

    fun stepAudioDelay(direction: Int, fast: Boolean) {
        applyAudioDelay(settings.audioDelayMs + direction * if (fast) 100 else 20)
    }

    fun resetAudioDelay() = applyAudioDelay(0)

    private fun applyAudioDelay(milliseconds: Int) {
        settings.selectAudioDelayMs(milliseconds)
        AudioPipeline.audioDelay.delayMs = settings.audioDelayMs
    }

    // ---------------------------------------------------------------- picture

    fun stepZoom(direction: Int, fast: Boolean) {
        settings.selectZoomPercent(settings.zoomPercent + direction * if (fast) 5 else 1)
    }

    fun resetZoom() = settings.selectZoomPercent(100)

    fun stepVertical(direction: Int, fast: Boolean) {
        settings.selectVerticalPercent(settings.verticalPercent + direction * if (fast) 5 else 1)
    }

    fun resetVertical() = settings.selectVerticalPercent(100)

    // ---------------------------------------------------------------- text for the screen

    /** "1x", "1.25x", "0.5x". */
    fun speedLabel(): String = (if (speed % 1f == 0f) speed.toInt().toString() else speed.toString()) + "x"

    private companion object {
        const val SUBTITLE_DELAY_LIMIT_MS = 30_000
    }
}

/** "0 ms", "+120 ms", "-0.40 s" ... (a delay in milliseconds, written so it is easy to read). */
fun formatDelay(milliseconds: Int): String {
    if (milliseconds == 0) return "0 ms"
    val sign = if (milliseconds > 0) "+" else "-"
    val size = abs(milliseconds)
    return if (size < 1000) {
        "$sign$size ms"
    } else {
        sign + String.format(java.util.Locale.US, "%.2f", size / 1000.0) + " s"
    }
}
