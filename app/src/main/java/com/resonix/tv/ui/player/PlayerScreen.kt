package com.resonix.tv.ui.player

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.view.ViewGroup
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.CaptionStyleCompat
import androidx.media3.ui.PlayerView
import androidx.media3.ui.SubtitleView
import com.resonix.tv.audio.AudioPipeline
import com.resonix.tv.diag.AppLog
import com.resonix.tv.data.FileBrowser
import com.resonix.tv.data.HistoryStore
import com.resonix.tv.data.SettingsStore
import com.resonix.tv.input.KeyRouter
import com.resonix.tv.input.RemoteKey
import com.resonix.tv.player.FrameRateMatcher
import com.resonix.tv.player.PlayRequest
import com.resonix.tv.net.CastReceiver
import com.resonix.tv.net.DlnaRegistry
import com.resonix.tv.net.DlnaRenderer
import com.resonix.tv.net.SmbUri
import com.resonix.tv.player.PlaybackStats
import com.resonix.tv.player.PlayerTuning
import com.resonix.tv.player.PlayerLifecycle
import com.resonix.tv.player.PlayerFactory
import com.resonix.tv.player.hdrName
import com.resonix.tv.player.selectedVideoFormat
import com.resonix.tv.player.videoCodecName
import com.resonix.tv.ui.channelLayoutName
import com.resonix.tv.ui.components.NeoText
import com.resonix.tv.ui.panel.AudioPanel
import com.resonix.tv.ui.panel.AudioPanelController
import com.resonix.tv.ui.panel.PanelState
import com.resonix.tv.ui.panel.PanelTab
import com.resonix.tv.ui.panel.TrackItem
import com.resonix.tv.ui.panel.buildTrackItems
import com.resonix.tv.ui.panel.codecName
import com.resonix.tv.ui.panel.selectedAudioFormat
import com.resonix.tv.ui.theme.NeoColors
import com.resonix.tv.ui.theme.neuRaised
import kotlin.math.abs
import kotlin.math.log10
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/** One tap = the step from Settings; while the key is held, every 5th repeat jumps three steps. */
private fun seekStep(repeat: Int, baseMs: Long): Long = when {
    repeat == 0 -> baseMs
    repeat % 5 == 0 -> baseMs * 3
    else -> 0L
}

private fun seekBy(player: Player, deltaMs: Long) {
    if (deltaMs == 0L) return
    val duration = player.duration
    val limit = if (duration == C.TIME_UNSET || duration <= 0) Long.MAX_VALUE else duration
    player.seekTo((player.currentPosition + deltaMs).coerceIn(0L, limit))
}

/** Subtitles in [textColor] with a black outline and no box behind them. */
private fun outlineStyle(textColor: Int): CaptionStyleCompat = CaptionStyleCompat(
    textColor,
    android.graphics.Color.TRANSPARENT,
    android.graphics.Color.TRANSPARENT,
    CaptionStyleCompat.EDGE_TYPE_OUTLINE,
    android.graphics.Color.BLACK,
    null,
)

/** Remembers how many times a failed movie was restarted by itself. */
private class RecoveryTracker {
    var attempts = 0
    var lastPositionMs = 0L
}

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}

/** Notes the language of a track the viewer picked, so the next movie starts with it. */
private fun rememberChoice(settings: SettingsStore, choice: TrackItem.Choice) {
    val group = choice.group
    val language = group?.getTrackFormat(choice.trackIndex)?.language
    val usable = !language.isNullOrBlank() && language != "und"
    if (choice.isText) {
        if (group == null) {
            settings.rememberSubtitleLanguage("off")
        } else if (usable && language != null) {
            settings.rememberSubtitleLanguage(language)
        }
    } else if (usable && language != null) {
        settings.rememberAudioLanguage(language)
    }
}

/** Switches the audio track / subtitle on the fly. */
fun selectTrack(player: Player, choice: TrackItem.Choice) {
    val group = choice.group
    val builder = player.trackSelectionParameters.buildUpon()
    if (choice.isText) {
        if (group == null) {
            builder.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
        } else {
            builder.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
            builder.setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup, choice.trackIndex))
        }
    } else if (group != null) {
        builder.setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup, choice.trackIndex))
    }
    player.trackSelectionParameters = builder.build()
}

/**
 * Full-screen playback with an auto-hiding OSD and the sliding audio panel.
 *   OK / Play-Pause: play or pause     LEFT / RIGHT: seek      UP: show or hide the OSD
 *   DOWN or MENU: audio panel          BACK: close panel, hide OSD, then leave
 */
@Composable
fun PlayerScreen(request: PlayRequest, onExit: () -> Unit, onPlayNext: (PlayRequest) -> Unit) {
    val context = LocalContext.current
    val title = request.title
    val uriKey = request.uri.toString()
    val settings = remember { SettingsStore.get(context) }
    val history = remember { HistoryStore.get(context) }
    val dsp = remember { AudioPipeline.controller(context) } // restores saved EQ/channel settings first
    // A network movie (SMB share, media server or web link): keep the Wi-Fi awake while it plays.
    val networkMovie = SmbUri.isSmb(request.uri) || request.uri.scheme == "http" || request.uri.scheme == "https"
    val exo = remember { PlayerFactory.create(context, networkMovie) }
    val ui = remember(exo) { PlayerUiState(exo) }
    val stats = remember(exo) {
        PlaybackStats().also {
            it.sourceNote = when {
                SmbUri.isSmb(request.uri) -> "Network share (SMB)"
                DlnaRegistry.placeOf(request.uri.toString()) != null -> "Media server (DLNA)"
                request.uri.scheme == "http" || request.uri.scheme == "https" -> "Web link"
                else -> "Local file"
            }
        }
    }
    val recovery = remember { RecoveryTracker() }
    var recovering by remember { mutableStateOf(false) }
    var connecting by remember { mutableStateOf(false) }
    val videoFormat = remember(ui.tracks) { selectedVideoFormat(ui.tracks) }
    val audioFormat = remember(ui.tracks) { selectedAudioFormat(ui.tracks) }
    val panel = remember { PanelState() }
    val streamFormat by AudioPipeline.engine.format.collectAsState()
    val currentOnExit by rememberUpdatedState(onExit)
    val currentOnPlayNext by rememberUpdatedState(onPlayNext)

    var osdVisible by remember { mutableStateOf(true) }
    var osdTick by remember { mutableIntStateOf(0) }
    // The episodes before and after this one (found in the background): Previous / Next buttons.
    var previousRequest by remember { mutableStateOf<PlayRequest?>(null) }
    var nextRequest by remember { mutableStateOf<PlayRequest?>(null) }
    // Which button of the on-screen display the cursor is on: -1 = none, 0 = Previous, 1 = Next.
    var skipFocus by remember { mutableIntStateOf(-1) }
    // A short message at the top ("There is no next episode").
    var notice by remember { mutableStateOf<String?>(null) }
    val meters = remember { mutableStateListOf(0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f) }

    fun poke() {
        osdVisible = true
        osdTick++
    }

    /** Remembers how far you got (Home > Recently Watched). Reads the player directly. */
    fun saveProgress() {
        if (request.fromCast) return
        val duration = exo.duration
        val position = exo.currentPosition
        if (duration != C.TIME_UNSET && duration > 0 && position > 3_000) {
            history.record(uriKey, title, position, duration)
        }
    }

    /** Plays again after an error (a decoder hiccup, a USB drive that woke up late ...). */
    fun retryAfterError() {
        ui.clearError()
        exo.prepare()
        exo.play()
        poke()
    }

    /** Goes to the previous / next episode now (the same screen change as "autoplay next"). */
    fun skipTo(target: PlayRequest?, missing: String) {
        if (target == null) {
            notice = missing
            return
        }
        saveProgress()
        currentOnPlayNext(target)
    }

    // Speed, subtitle delay, audio delay and picture zoom: adjusted from the Sync / Picture tabs.
    val tuning = remember(exo) { PlayerTuning(exo, settings) }

    val panelController = remember(exo) {
        AudioPanelController(
            state = panel,
            dsp = dsp,
            channelCount = { AudioPipeline.engine.format.value.channelCount },
            trackItems = { buildTrackItems(ui.tracks) },
            onChoose = { choice ->
                selectTrack(exo, choice)
                if (settings.rememberTracks) rememberChoice(settings, choice)
            },
            pictureMode = { settings.pictureMode },
            onPictureMode = { mode -> settings.selectPictureMode(mode) },
            tuning = tuning,
        )
    }

    DisposableEffect(exo) {
        ui.attach()
        exo.addAnalyticsListener(stats)
        // HOME button, TV sleep, screen saver: pause the movie (it must not keep playing in the
        // background) and remember where it stopped.
        val stopHandler: () -> Unit = {
            exo.pause()
            saveProgress()
        }
        PlayerLifecycle.onAppStopped = stopHandler
        onDispose {
            if (PlayerLifecycle.onAppStopped === stopHandler) PlayerLifecycle.onAppStopped = null
            if (request.fromCast) CastReceiver.reportStopped(request.uri.toString())
            saveProgress()
            ui.detach()
            exo.removeAnalyticsListener(stats)
            exo.release()
        }
    }

    // Remember how far you got, every 5 seconds.
    LaunchedEffect(exo) {
        while (true) {
            delay(5000)
            saveProgress()
        }
    }

    // The movie is over: note it as watched and go back to the list instead of freezing on the last frame.
    LaunchedEffect(ui.playbackState) {
        if (ui.playbackState == Player.STATE_ENDED) {
            saveProgress()
            delay(1500)
            val next = if (settings.autoplayNext) {
                withContext(Dispatchers.IO) { FileBrowser.findNextFor(context, request.uri) }
            } else {
                null
            }
            if (next != null) currentOnPlayNext(next) else currentOnExit()
        }
    }

    // A hiccup (a USB drive waking up, a decoder that stumbled): try again by itself, up to twice,
    // before the error message asks you to do it.
    LaunchedEffect(ui.error) {
        if (ui.error == null) return@LaunchedEffect
        val position = exo.currentPosition
        if (abs(position - recovery.lastPositionMs) > 15_000L) recovery.attempts = 0
        recovery.lastPositionMs = position
        if (ui.errorRetryable && recovery.attempts < 2) {
            recovery.attempts++
            AppLog.log("RECOVER", "automatic retry ${recovery.attempts} of 2 at ${position / 1000} s")
            recovering = true
            try {
                delay(1500)
                retryAfterError()
            } finally {
                recovering = false
            }
        }
    }

    // One line in the log per movie: what is being played (helps when something goes wrong).
    LaunchedEffect(videoFormat, audioFormat) {
        if (videoFormat == null && audioFormat == null) return@LaunchedEffect
        val video = videoFormat?.let { "${videoCodecName(it.sampleMimeType)} ${it.width}x${it.height} ${hdrName(it)}" } ?: "-"
        val audio = audioFormat?.let { "${codecName(it.sampleMimeType)} ${it.channelCount} ch" } ?: "-"
        AppLog.log("PLAY", "$title | video: $video | audio: $audio")
    }

    LaunchedEffect(request) {
        val saved = if (request.fromCast) null else history.find(uriKey)
        val startMs = if (request.fromCast) {
            request.startPositionMs
        } else if (settings.resumePlayback && saved != null && saved.positionMs > 5_000 && saved.progress < 0.95f) {
            saved.positionMs
        } else {
            0L
        }
        // A network share: the list of subtitle files is asked for here, so the screen is already
        // open ("Connecting ...") while a slow or switched-off server is tried.
        val sidecar = if (request.lookUpSubtitles) {
            connecting = true
            try {
                withContext(Dispatchers.IO) { FileBrowser.findSubtitlesFor(context, request.uri) }
            } finally {
                connecting = false
            }
        } else {
            request.subtitles
        }
        val subtitles = sidecar.mapIndexed { index, source ->
            MediaItem.SubtitleConfiguration.Builder(source.uri)
                .setMimeType(source.mimeType)
                .setLabel(source.label)
                .setLanguage(source.language)
                .setSelectionFlags(if (index == 0 && settings.autoSubtitles) C.SELECTION_FLAG_DEFAULT else 0)
                .build()
        }
        if (settings.rememberTracks) {
            val params = exo.trackSelectionParameters.buildUpon()
            if (settings.preferredAudioLanguage.isNotEmpty()) {
                params.setPreferredAudioLanguage(settings.preferredAudioLanguage)
            }
            when (val subtitleLanguage = settings.preferredSubtitleLanguage) {
                "" -> Unit
                "off" -> params.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
                else -> params.setPreferredTextLanguage(subtitleLanguage)
            }
            exo.trackSelectionParameters = params.build()
        }
        exo.setMediaItem(
            MediaItem.Builder().setUri(request.uri).setSubtitleConfigurations(subtitles).build(),
            startMs,
        )
        exo.prepare()
        exo.playWhenReady = true
    }

    LaunchedEffect(exo) {
        while (true) {
            ui.poll()
            delay(400)
        }
    }

    // Cast to TV: a phone steers this movie (play, pause, seek, stop).
    LaunchedEffect(exo) {
        if (!request.fromCast) return@LaunchedEffect
        CastReceiver.commands.collect { command ->
            when (command) {
                CastReceiver.Command.Play -> exo.play()
                CastReceiver.Command.Pause -> exo.pause()
                CastReceiver.Command.Stop -> currentOnExit()
                is CastReceiver.Command.Seek -> exo.seekTo(command.positionMs)
            }
        }
    }

    // Cast to TV: tell the phone how far the movie is, twice a second.
    LaunchedEffect(exo) {
        if (!request.fromCast) return@LaunchedEffect
        val address = request.uri.toString()
        while (true) {
            val length = exo.duration
            val state = when {
                exo.playbackState == Player.STATE_ENDED -> DlnaRenderer.STATE_STOPPED
                exo.playbackState == Player.STATE_IDLE ->
                    if (ui.error != null) DlnaRenderer.STATE_STOPPED else DlnaRenderer.STATE_TRANSITIONING
                exo.playbackState == Player.STATE_BUFFERING -> DlnaRenderer.STATE_TRANSITIONING
                exo.playWhenReady -> DlnaRenderer.STATE_PLAYING
                else -> DlnaRenderer.STATE_PAUSED
            }
            CastReceiver.reportPlayback(address, state, exo.currentPosition, if (length == C.TIME_UNSET) 0L else length)
            val seek = CastReceiver.takePendingSeek()
            if (seek >= 0) exo.seekTo(seek)
            delay(500)
        }
    }

    // Cast to TV: the phone's volume slider and mute button.
    LaunchedEffect(exo, CastReceiver.outputVolume) {
        if (request.fromCast) exo.volume = CastReceiver.outputVolume
    }

    val view = LocalView.current
    DisposableEffect(view) {
        view.keepScreenOn = true
        onDispose { view.keepScreenOn = false }
    }

    // "Match frame rate": switch the TV to the movie's frame rate (24p ...), see FrameRateMatcher.
    val activity = remember(view) { view.context.findActivity() }
    val movieFps = videoFormat?.frameRate ?: -1f
    LaunchedEffect(settings.matchFrameRate, movieFps) {
        val host = activity
        val display = view.display
        when {
            host == null || display == null -> stats.frameRateNote = "Not available"
            !settings.matchFrameRate -> {
                FrameRateMatcher.apply(host, null)
                stats.frameRateNote = "Off (Settings > Match frame rate)"
            }
            movieFps <= 0f -> stats.frameRateNote = "Waiting for the movie"
            else -> {
                val mode = FrameRateMatcher.choose(display, movieFps)
                if (mode == null) {
                    stats.frameRateNote = "This TV has no mode for $movieFps fps"
                    AppLog.log("FRAME_RATE", "no matching display mode for $movieFps fps")
                } else if (mode.modeId == display.mode.modeId) {
                    stats.frameRateNote = "Matched: ${FrameRateMatcher.describe(mode)}"
                } else {
                    FrameRateMatcher.apply(host, mode)
                    stats.frameRateNote = "Switched to ${FrameRateMatcher.describe(mode)}"
                    AppLog.log("FRAME_RATE", "movie $movieFps fps -> ${FrameRateMatcher.describe(mode)}")
                }
            }
        }
    }
    // Leaving the movie: give the TV its normal mode back.
    DisposableEffect(activity) {
        onDispose { activity?.let { FrameRateMatcher.apply(it, null) } }
    }

    // Look for the episodes before and after this one. A network folder is listed once for both.
    LaunchedEffect(request.uri) {
        val found = withContext(Dispatchers.IO) { FileBrowser.neighboursFor(context, request.uri) }
        previousRequest = found.previous
        nextRequest = found.next
    }

    LaunchedEffect(notice) {
        if (notice != null) {
            delay(2500)
            notice = null
        }
    }

    // When the display goes away the cursor leaves the buttons.
    LaunchedEffect(osdVisible) { if (!osdVisible) skipFocus = -1 }

    // OSD hides itself 4 s after the last key press while playing.
    LaunchedEffect(osdTick, osdVisible, ui.isPlaying, panel.open) {
        if (osdVisible && ui.isPlaying && !panel.open) {
            delay(settings.osdSeconds * 1000L)
            osdVisible = false
        }
    }

    // Live channel meters, only while the mixer tab is on screen.
    LaunchedEffect(panel.open, panel.tab) {
        val peaks = FloatArray(8)
        while (panel.open && panel.tab == PanelTab.CHANNELS) {
            val count = AudioPipeline.engine.readPeaks(peaks)
            for (i in 0 until 8) {
                val peak = if (i < count) peaks[i] else 0f
                val db = if (peak > 0.0001f) 20f * log10(peak) else -80f
                val level = ((db + 60f) / 60f).coerceIn(0f, 1f)
                meters[i] = maxOf(level, meters[i] - 0.07f)
            }
            delay(60)
        }
        for (i in 0 until 8) meters[i] = 0f
    }

    DisposableEffect(exo) {
        val handler: (RemoteKey, Int) -> Boolean = handler@{ key, repeat ->
            if (ui.error != null && (key == RemoteKey.SELECT || key == RemoteKey.PLAY_PAUSE || key == RemoteKey.PLAY)) {
                retryAfterError()
                return@handler true
            }
            if (panelController.handleKey(key, repeat)) return@handler true
            // The cursor is on the Previous / Next buttons: LEFT / RIGHT choose, OK goes, DOWN steps back.
            if (skipFocus >= 0 && osdVisible) {
                when (key) {
                    RemoteKey.LEFT -> {
                        if (previousRequest != null) skipFocus = 0
                        poke()
                        return@handler true
                    }
                    RemoteKey.RIGHT -> {
                        if (nextRequest != null) skipFocus = 1
                        poke()
                        return@handler true
                    }
                    RemoteKey.SELECT -> {
                        if (skipFocus == 0) {
                            skipTo(previousRequest, "There is no previous episode")
                        } else {
                            skipTo(nextRequest, "There is no next episode")
                        }
                        return@handler true
                    }
                    RemoteKey.DOWN -> {
                        skipFocus = -1
                        poke()
                        return@handler true
                    }
                    else -> Unit
                }
            }
            when (key) {
                RemoteKey.SELECT, RemoteKey.PLAY_PAUSE -> {
                    if (exo.isPlaying) exo.pause() else exo.play()
                    poke()
                    true
                }
                RemoteKey.PLAY -> {
                    exo.play()
                    poke()
                    true
                }
                RemoteKey.PAUSE -> {
                    exo.pause()
                    poke()
                    true
                }
                RemoteKey.LEFT, RemoteKey.REWIND -> {
                    seekBy(exo, -seekStep(repeat, settings.seekStepSec * 1000L))
                    poke()
                    true
                }
                RemoteKey.RIGHT, RemoteKey.FAST_FORWARD -> {
                    seekBy(exo, seekStep(repeat, settings.seekStepSec * 1000L))
                    poke()
                    true
                }
                RemoteKey.UP -> {
                    when {
                        !osdVisible -> poke()
                        // Second press: the cursor moves onto the Previous / Next buttons (when there are any).
                        skipFocus < 0 && (previousRequest != null || nextRequest != null) -> {
                            skipFocus = if (nextRequest != null) 1 else 0
                            poke()
                        }
                        else -> osdVisible = false
                    }
                    true
                }
                // The remote's own "next" / "previous" (or channel +/-) key.
                RemoteKey.NEXT, RemoteKey.CHANNEL_UP -> {
                    skipTo(nextRequest, "There is no next episode")
                    true
                }
                RemoteKey.PREVIOUS, RemoteKey.CHANNEL_DOWN -> {
                    skipTo(previousRequest, "There is no previous episode")
                    true
                }
                RemoteKey.DOWN, RemoteKey.MENU -> {
                    osdVisible = false
                    panel.show()
                    true
                }
                RemoteKey.STOP -> {
                    currentOnExit()
                    true
                }
                else -> false
            }
        }
        KeyRouter.handler = handler
        onDispose { if (KeyRouter.handler === handler) KeyRouter.handler = null }
    }

    BackHandler {
        when {
            panel.open -> panel.back()
            osdVisible -> osdVisible = false
            else -> currentOnExit()
        }
    }

    val audioInfo = run {
        val format = selectedAudioFormat(ui.tracks)
        val stream = if (format != null) {
            listOf(
                codecName(format.sampleMimeType),
                if (format.channelCount > 0) channelLayoutName(format.channelCount) else "",
            ).filter { it.isNotEmpty() }.joinToString(" ")
        } else {
            ""
        }
        val dspPart = if (streamFormat.channelCount > 0) "DSP ${channelLayoutName(streamFormat.channelCount)}" else ""
        listOf(stream, dspPart).filter { it.isNotEmpty() }.joinToString("   ")
    }

    val formatInfo = if (streamFormat.channelCount > 0) {
        "${channelLayoutName(streamFormat.channelCount)}  |  ${streamFormat.sampleRate / 1000} kHz  |  " +
            if (streamFormat.floatPcm) "float" else "16-bit"
    } else {
        "waiting for audio"
    }

    val subtitleSizePercent = settings.subtitleSizePercent
    val subtitleStyle = settings.subtitleStyle
    val subtitleBottomPadding = SettingsStore.SUBTITLE_BOTTOM_PADDING.getOrElse(settings.subtitleHeight) { 0.08f }
    val pictureMode = settings.pictureMode
    val zoomFactor = settings.zoomPercent / 100f
    val verticalFactor = settings.verticalPercent / 100f

    Box(Modifier.fillMaxSize().background(Color.Black)) {
        AndroidView(
            modifier = Modifier.fillMaxSize(),
            factory = { ctx ->
                PlayerView(ctx).apply {
                    useController = false
                    resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
                    isFocusable = false
                    isFocusableInTouchMode = false
                    // Our size setting wins over font sizes written inside .ass / .srt files.
                    subtitleView?.setApplyEmbeddedFontSizes(false)
                    player = exo
                }
            },
            // Subtitle size from Settings (100 % = Media3's normal size).
            update = { view ->
                view.resizeMode = when (pictureMode) {
                    1 -> AspectRatioFrameLayout.RESIZE_MODE_ZOOM
                    2 -> AspectRatioFrameLayout.RESIZE_MODE_FILL
                    else -> AspectRatioFrameLayout.RESIZE_MODE_FIT
                }
                // Zoom level and vertical scale: only the video picture is scaled, the subtitles stay where they are.
                val surface = view.videoSurfaceView
                if (surface != null) {
                    var parent = surface.parent
                    while (parent is ViewGroup) {
                        parent.clipChildren = false // the enlarged picture may reach beyond its frame
                        if (parent === view) break
                        parent = parent.parent
                    }
                    surface.scaleX = zoomFactor
                    surface.scaleY = zoomFactor * verticalFactor
                }
                val subtitles = view.subtitleView
                if (subtitles != null) {
                    subtitles.setFractionalTextSize(SubtitleView.DEFAULT_TEXT_SIZE_FRACTION * subtitleSizePercent / 100f)
                    subtitles.setBottomPaddingFraction(subtitleBottomPadding)
                    when (subtitleStyle) {
                        1 -> subtitles.setStyle(outlineStyle(android.graphics.Color.WHITE))
                        2 -> subtitles.setStyle(outlineStyle(0xFFFFEB3B.toInt()))
                        else -> subtitles.setUserDefaultStyle()
                    }
                }
            },
        )

        // A reminder while the movie does not play at normal speed.
        if (tuning.speed != 1f) {
            NeoText(
                text = tuning.speedLabel(),
                size = 22.sp,
                color = NeoColors.Cyan,
                modifier = Modifier.align(Alignment.TopEnd).padding(36.dp),
            )
        }

        val noticeText = notice
        if (noticeText != null) {
            NeoText(
                text = noticeText,
                size = 22.sp,
                color = NeoColors.Cyan,
                modifier = Modifier.align(Alignment.TopCenter).padding(36.dp),
            )
        }

        val errorText = ui.error
        if (errorText != null) {
            Column(
                modifier = Modifier
                    .align(Alignment.Center)
                    .padding(48.dp)
                    .neuRaised(20.dp, 8.dp)
                    .padding(28.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                NeoText(if (recovering) "Playback problem" else "Cannot play this file", size = 24.sp, color = NeoColors.Danger)
                NeoText(errorText, size = 16.sp, color = NeoColors.TextSecondary, maxLines = 4)
                NeoText(
                    text = if (recovering) "Trying again by itself..." else "Press OK to try again   |   BACK to return",
                    size = 14.sp,
                    color = NeoColors.TextDim,
                )
            }
        } else if (connecting) {
            NeoText("Connecting to the network share...", size = 22.sp, color = NeoColors.TextSecondary, modifier = Modifier.align(Alignment.Center))
        } else if (ui.playbackState == Player.STATE_BUFFERING) {
            NeoText("Buffering...", size = 22.sp, color = NeoColors.TextSecondary, modifier = Modifier.align(Alignment.Center))
        }

        AnimatedVisibility(
            visible = osdVisible && !panel.open,
            modifier = Modifier.align(Alignment.BottomCenter),
            enter = fadeIn() + slideInVertically(initialOffsetY = { it / 2 }),
            exit = fadeOut() + slideOutVertically(targetOffsetY = { it / 2 }),
        ) {
            PlayerOsd(
                title = title,
                audioInfo = audioInfo,
                positionMs = ui.positionMs,
                durationMs = ui.durationMs,
                bufferedMs = ui.bufferedMs,
                isPlaying = ui.isPlaying,
                hasPrevious = previousRequest != null,
                hasNext = nextRequest != null,
                skipFocus = skipFocus,
            )
        }

        AnimatedVisibility(
            visible = panel.open,
            modifier = Modifier.align(Alignment.BottomCenter),
            enter = fadeIn() + slideInVertically(initialOffsetY = { it }),
            exit = fadeOut() + slideOutVertically(targetOffsetY = { it }),
        ) {
            AudioPanel(
                controller = panelController,
                dsp = dsp,
                tracks = buildTrackItems(ui.tracks),
                channelCount = streamFormat.channelCount,
                formatInfo = formatInfo,
                meters = meters,
                sampleRate = streamFormat.sampleRate,
                pictureMode = pictureMode,
                tuning = tuning,
                stats = stats,
                videoFormat = videoFormat,
                audioFormat = audioFormat,
                bufferAheadMs = ui.bufferedMs - ui.positionMs,
            )
        }
    }
}
