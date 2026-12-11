package com.resonix.tv.player

import android.net.Uri

/** A subtitle file that sits next to the video (found by the file browser). */
data class SubtitleSource(
    val uri: Uri,
    val mimeType: String,
    val label: String,
    /** Two-letter language code guessed from the file name ("Film.en.srt" -> "en"), or null. */
    val language: String? = null,
)

/** Everything the player needs to start: what to play and which side-car subtitles to offer. */
data class PlayRequest(
    val uri: Uri,
    val title: String,
    val subtitles: List<SubtitleSource> = emptyList(),
    /** True: the player screen looks for the subtitle files itself (used for network shares, where asking can be slow). */
    val lookUpSubtitles: Boolean = false,
    /** True: a phone sent this movie to the TV (DLNA "cast"). It is steered from the phone and kept out of the watch history. */
    val fromCast: Boolean = false,
    /** Where a cast movie starts (the phone may ask for a position before it says Play). */
    val startPositionMs: Long = 0L,
)
