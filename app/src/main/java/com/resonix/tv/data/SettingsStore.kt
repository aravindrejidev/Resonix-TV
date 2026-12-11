package com.resonix.tv.data

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/** App settings. Values are Compose state, so screens update the moment something changes. */
class SettingsStore private constructor(private val prefs: SharedPreferences) {

    var seekStepSec by mutableIntStateOf(prefs.getInt("seek_step", 10))
        private set
    /** Size of the whole interface in percent (75 = everything 25 % smaller than the design size). */
    var uiScalePercent by mutableIntStateOf(loadUiScale())
        private set
    var osdSeconds by mutableIntStateOf(prefs.getInt("osd_seconds", 4))
        private set
    /** Subtitle text size in percent of the normal size. */
    var subtitleSizePercent by mutableIntStateOf(prefs.getInt("subtitle_size", 100))
        private set
    /** Ask the TV to switch to the movie's frame rate (24p, 25p ...). The screen blinks once. */
    var matchFrameRate by mutableStateOf(prefs.getBoolean("match_fps", false))
        private set
    /** 0 = the TV's own caption style, 1 = white with a black outline, 2 = yellow with a black outline. */
    var subtitleStyle by mutableIntStateOf(prefs.getInt("subtitle_style", 0))
        private set

    /** 0 = low, 1 = normal, 2 = high (how far subtitles sit above the bottom edge). */
    var subtitleHeight by mutableIntStateOf(prefs.getInt("subtitle_height", 1))
        private set

    /** 0 = fit (black bars), 1 = zoom (crop), 2 = stretch. Changed in the Picture tab while watching. */
    var pictureMode by mutableIntStateOf(prefs.getInt("picture_mode", 0))
        private set

    /** Extra enlargement of the whole picture on top of Fit / Zoom / Stretch, in percent (100 = off). Remembered. */
    var zoomPercent by mutableIntStateOf(prefs.getInt("zoom_percent", 100))
        private set

    /** Makes the picture taller or shorter only, in percent (100 = off). Pushes baked-in black bars out. Remembered. */
    var verticalPercent by mutableIntStateOf(prefs.getInt("vertical_percent", 100))
        private set

    /** Sound delay in milliseconds: + plays the sound later, - earlier. Remembered (it belongs to the TV and its speakers). */
    var audioDelayMs by mutableIntStateOf(prefs.getInt("audio_delay_ms", 0))
        private set

    /** Start the next movie with the audio and subtitle language chosen last time. */
    var rememberTracks by mutableStateOf(prefs.getBoolean("remember_tracks", true))
        private set
    var preferredAudioLanguage by mutableStateOf(prefs.getString("pref_audio", "") ?: "")
        private set

    /** "" = no choice yet, "off" = subtitles off, otherwise a language code. */
    var preferredSubtitleLanguage by mutableStateOf(prefs.getString("pref_sub", "") ?: "")
        private set

    /** When a movie ends, play the next file of the same folder. */
    var autoplayNext by mutableStateOf(prefs.getBoolean("autoplay_next", false))
        private set
    var resumePlayback by mutableStateOf(prefs.getBoolean("resume", true))
        private set
    var autoSubtitles by mutableStateOf(prefs.getBoolean("auto_subtitles", true))
        private set

    /** Let a phone send a movie to this TV (DLNA "cast"). Works while ResonixTV is on the screen. */
    var castReceiver by mutableStateOf(prefs.getBoolean("cast_receiver", true))
        private set

    /**
     * Size history: 80 % was a bit too big, 70 % a bit too small, so the default is now 75 %.
     * The first start of this version moves everybody to 75 %, unless a size other than the
     * old defaults was picked on purpose in Settings (that choice is kept).
     */
    private fun loadUiScale(): Int {
        if (prefs.contains(KEY_UI_SCALE)) return prefs.getInt(KEY_UI_SCALE, DEFAULT_UI_SCALE)
        val previous = prefs.getInt("ui_scale_v2", -1)
        val chosen = if (previous > 0 && previous != 70) previous else DEFAULT_UI_SCALE
        prefs.edit().putInt(KEY_UI_SCALE, chosen).apply()
        return chosen
    }

    fun stepUiScale(delta: Int) {
        val current = UI_SCALES.indexOf(uiScalePercent).let { if (it < 0) UI_SCALES.indexOf(DEFAULT_UI_SCALE) else it }
        uiScalePercent = UI_SCALES[(current + delta).coerceIn(0, UI_SCALES.lastIndex)]
        prefs.edit().putInt(KEY_UI_SCALE, uiScalePercent).apply()
    }

    fun cycleUiScale() {
        uiScalePercent = next(UI_SCALES, uiScalePercent)
        prefs.edit().putInt(KEY_UI_SCALE, uiScalePercent).apply()
    }

    val subtitleStyleName: String
        get() = SUBTITLE_STYLES.getOrElse(subtitleStyle) { SUBTITLE_STYLES[0] }

    val subtitleHeightName: String
        get() = SUBTITLE_HEIGHTS.getOrElse(subtitleHeight) { SUBTITLE_HEIGHTS[1] }

    fun cycleSubtitleStyle() {
        subtitleStyle = (subtitleStyle + 1) % SUBTITLE_STYLES.size
        prefs.edit().putInt("subtitle_style", subtitleStyle).apply()
    }

    fun cycleSubtitleHeight() {
        subtitleHeight = (subtitleHeight + 1) % SUBTITLE_HEIGHTS.size
        prefs.edit().putInt("subtitle_height", subtitleHeight).apply()
    }

    fun selectPictureMode(mode: Int) {
        pictureMode = mode.coerceIn(0, 2)
        prefs.edit().putInt("picture_mode", pictureMode).apply()
    }

    fun selectZoomPercent(percent: Int) {
        zoomPercent = percent.coerceIn(ZOOM_MIN, ZOOM_MAX)
        prefs.edit().putInt("zoom_percent", zoomPercent).apply()
    }

    fun selectVerticalPercent(percent: Int) {
        verticalPercent = percent.coerceIn(VERTICAL_MIN, VERTICAL_MAX)
        prefs.edit().putInt("vertical_percent", verticalPercent).apply()
    }

    fun selectAudioDelayMs(milliseconds: Int) {
        audioDelayMs = milliseconds.coerceIn(-AUDIO_DELAY_LIMIT_MS, AUDIO_DELAY_LIMIT_MS)
        prefs.edit().putInt("audio_delay_ms", audioDelayMs).apply()
    }

    fun toggleRememberTracks() {
        rememberTracks = !rememberTracks
        prefs.edit().putBoolean("remember_tracks", rememberTracks).apply()
    }

    fun rememberAudioLanguage(language: String) {
        preferredAudioLanguage = language
        prefs.edit().putString("pref_audio", language).apply()
    }

    fun rememberSubtitleLanguage(language: String) {
        preferredSubtitleLanguage = language
        prefs.edit().putString("pref_sub", language).apply()
    }

    fun toggleAutoplayNext() {
        autoplayNext = !autoplayNext
        prefs.edit().putBoolean("autoplay_next", autoplayNext).apply()
    }

    fun toggleMatchFrameRate() {
        matchFrameRate = !matchFrameRate
        prefs.edit().putBoolean("match_fps", matchFrameRate).apply()
    }

    fun stepSubtitleSize(delta: Int) {
        val current = SUBTITLE_SIZES.indexOf(subtitleSizePercent).let { if (it < 0) SUBTITLE_SIZES.indexOf(100) else it }
        subtitleSizePercent = SUBTITLE_SIZES[(current + delta).coerceIn(0, SUBTITLE_SIZES.lastIndex)]
        prefs.edit().putInt("subtitle_size", subtitleSizePercent).apply()
    }

    fun cycleSubtitleSize() {
        subtitleSizePercent = next(SUBTITLE_SIZES, subtitleSizePercent)
        prefs.edit().putInt("subtitle_size", subtitleSizePercent).apply()
    }

    fun cycleSeekStep() {
        seekStepSec = next(SEEK_STEPS, seekStepSec)
        prefs.edit().putInt("seek_step", seekStepSec).apply()
    }

    fun cycleOsdSeconds() {
        osdSeconds = next(OSD_SECONDS, osdSeconds)
        prefs.edit().putInt("osd_seconds", osdSeconds).apply()
    }

    fun toggleResume() {
        resumePlayback = !resumePlayback
        prefs.edit().putBoolean("resume", resumePlayback).apply()
    }

    fun toggleCastReceiver() {
        castReceiver = !castReceiver
        prefs.edit().putBoolean("cast_receiver", castReceiver).apply()
    }

    fun toggleAutoSubtitles() {
        autoSubtitles = !autoSubtitles
        prefs.edit().putBoolean("auto_subtitles", autoSubtitles).apply()
    }

    private fun next(values: List<Int>, current: Int): Int {
        val index = values.indexOf(current)
        return values[(index + 1).mod(values.size)]
    }

    companion object {
        private const val KEY_UI_SCALE = "ui_scale_v3"
        const val DEFAULT_UI_SCALE = 75

        val SUBTITLE_STYLES: List<String> = listOf("TV default", "White outline", "Yellow outline")
        val SUBTITLE_HEIGHTS: List<String> = listOf("Low", "Normal", "High")

        /** Space under the subtitles as a fraction of the picture height, for the three heights above. */
        val SUBTITLE_BOTTOM_PADDING: List<Float> = listOf(0.04f, 0.08f, 0.14f)

        /** Subtitle size choices in percent of the normal size. */
        val SUBTITLE_SIZES: List<Int> = listOf(75, 100, 125, 150, 175, 200)

        /** 50 % ... 120 % in 5 % steps. */
        val UI_SCALES: List<Int> = (50..120 step 5).toList()
        val SEEK_STEPS = listOf(5, 10, 15, 30)

        /** Picture enlargement limits in percent. */
        const val ZOOM_MIN = 100
        const val ZOOM_MAX = 150
        const val VERTICAL_MIN = 80
        const val VERTICAL_MAX = 150

        /** Audio delay limit: plus or minus one second. */
        const val AUDIO_DELAY_LIMIT_MS = 1000
        val OSD_SECONDS = listOf(3, 4, 6, 8, 12)

        @Volatile
        private var instance: SettingsStore? = null

        fun get(context: Context): SettingsStore =
            instance ?: synchronized(this) {
                instance ?: SettingsStore(
                    context.applicationContext.getSharedPreferences("resonix_settings", Context.MODE_PRIVATE),
                ).also { instance = it }
            }
    }
}
