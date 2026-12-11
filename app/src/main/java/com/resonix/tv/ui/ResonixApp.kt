package com.resonix.tv.ui

import android.net.Uri
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import com.resonix.tv.data.MediaLibrary
import com.resonix.tv.data.SettingsStore
import com.resonix.tv.net.CastReceiver
import com.resonix.tv.player.PlayRequest
import com.resonix.tv.ui.browser.BrowseStart
import com.resonix.tv.ui.browser.BrowserScreen
import com.resonix.tv.ui.diagnostics.DiagnosticsScreen
import com.resonix.tv.ui.history.HistoryScreen
import com.resonix.tv.ui.network.NetworkScreen
import com.resonix.tv.ui.network.ShareFormScreen
import com.resonix.tv.ui.player.PlayerScreen
import com.resonix.tv.ui.shell.MainShell
import com.resonix.tv.ui.shell.Section
import com.resonix.tv.ui.theme.neoBackground
import com.resonix.tv.update.UpdateController

/** Full-screen pages that open on top of the main shell. BACK returns to the page below. */
sealed interface Overlay {
    data class Browser(val start: BrowseStart) : Overlay
    data object Network : Overlay
    data class ShareForm(val editId: String?) : Overlay
    data object History : Overlay
    data class Player(val request: PlayRequest) : Overlay
    data object Diagnostics : Overlay
}

@Composable
fun ResonixApp(
    incomingUri: Uri?,
    onIncomingHandled: () -> Unit,
    nativeInfo: String,
    ffmpegInfo: String,
    activityKey: String,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val updates = remember { UpdateController(context.applicationContext, scope) }
    val settings = remember { SettingsStore.get(context) }
    val systemDensity = LocalDensity.current
    // One switch for the whole interface size: dp and sp both follow this density.
    val appDensity = remember(systemDensity.density, systemDensity.fontScale, settings.uiScalePercent) {
        Density(systemDensity.density * settings.uiScalePercent / 100f, systemDensity.fontScale)
    }
    var section by remember { mutableStateOf(Section.HOME) }
    val stack = remember { mutableStateListOf<Overlay>() }

    fun push(overlay: Overlay) {
        stack.add(overlay)
    }

    fun pop() {
        if (stack.isNotEmpty()) stack.removeAt(stack.lastIndex)
    }

    // Quietly look for a newer version once per start.
    LaunchedEffect(Unit) { updates.check() }

    // "Open with ResonixTV" from a file manager or browser.
    LaunchedEffect(incomingUri) {
        if (incomingUri != null) {
            stack.clear()
            stack.add(Overlay.Player(PlayRequest(incomingUri, MediaLibrary.displayName(context, incomingUri))))
            onIncomingHandled()
        }
    }

    // A phone casts a movie to this TV (DLNA): open it in the player, in place of a movie that is open.
    LaunchedEffect(Unit) {
        CastReceiver.requests.collect { cast ->
            val request = PlayRequest(
                uri = cast.uri,
                title = cast.title,
                subtitles = cast.subtitles,
                fromCast = true,
                startPositionMs = cast.startMs,
            )
            val top = stack.lastOrNull()
            if (top is Overlay.Player) stack[stack.lastIndex] = Overlay.Player(request) else stack.add(Overlay.Player(request))
        }
    }

    // The Settings switch may be changed while the app is open.
    LaunchedEffect(settings.castReceiver) { CastReceiver.refresh(context) }

    CompositionLocalProvider(LocalDensity provides appDensity) {
        Box(Modifier.fillMaxSize().neoBackground()) {
            when (val top = stack.lastOrNull()) {
                null -> MainShell(
                    section = section,
                    onSectionChange = { section = it },
                    updates = updates,
                    onOpenBrowser = { dir -> push(Overlay.Browser(BrowseStart.Local(dir))) },
                    onOpenNetwork = { push(Overlay.Network) },
                    onOpenHistory = { push(Overlay.History) },
                    onPlay = { request -> push(Overlay.Player(request)) },
                    onOpenDiagnostics = { push(Overlay.Diagnostics) },
                )
                is Overlay.Browser -> key(top) {
                    BrowserScreen(
                        start = top.start,
                        onPlay = { request -> push(Overlay.Player(request)) },
                        onExit = { pop() },
                    )
                }
                Overlay.Network -> NetworkScreen(
                    onAddShare = { push(Overlay.ShareForm(null)) },
                    onEditShare = { id -> push(Overlay.ShareForm(id)) },
                    onOpenShare = { start -> push(Overlay.Browser(start)) },
                    onExit = { pop() },
                )
                is Overlay.ShareForm -> key(top) {
                    ShareFormScreen(editId = top.editId, onDone = { pop() })
                }
                Overlay.History -> HistoryScreen(
                    onPlay = { request -> push(Overlay.Player(request)) },
                    onExit = { pop() },
                )
                is Overlay.Player -> key(top.request.uri) {
                    PlayerScreen(
                        request = top.request,
                        onExit = { pop() },
                        // The next movie takes the place of the finished one.
                        onPlayNext = { next -> if (stack.isNotEmpty()) stack[stack.lastIndex] = Overlay.Player(next) },
                    )
                }
                Overlay.Diagnostics -> DiagnosticsScreen(
                    nativeInfo = nativeInfo,
                    ffmpegInfo = ffmpegInfo,
                    activityKey = activityKey,
                    onBack = { pop() },
                )
            }
        }
    }
}
