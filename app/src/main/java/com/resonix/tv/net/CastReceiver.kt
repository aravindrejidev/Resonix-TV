package com.resonix.tv.net

import android.content.Context
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Build
import android.provider.Settings
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.media3.common.MimeTypes
import com.resonix.tv.data.SettingsStore
import com.resonix.tv.diag.AppLog
import com.resonix.tv.player.SubtitleSource
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.flow.MutableSharedFlow

/**
 * "Cast to TV": makes this app a DLNA media renderer, so a phone app (BubbleUPnP, VLC, Windows
 * "Cast to device" ...) can send a movie to the TV and steer it.
 *
 * The protocol work is in DlnaRenderer / DlnaRendererSsdp (plain Java, tested on a computer). This
 * object connects it to the app:
 *  - it runs while ResonixTV is on the screen and the Settings switch is on (MainActivity tells it);
 *  - a movie sent by a phone arrives as a [Request] (ResonixApp opens the player), later calls as
 *    [Command]s (the open player obeys them);
 *  - the open player reports how far it is ([reportPlayback], [reportStopped]), which is what the
 *    phone shows.
 */
object CastReceiver {

    /** What a phone asks of the movie that is open. */
    sealed interface Command {
        data object Play : Command
        data object Pause : Command
        data object Stop : Command
        data class Seek(val positionMs: Long) : Command
    }

    /** A movie to open in the player. */
    class Request(val uri: Uri, val title: String, val subtitles: List<SubtitleSource>, val startMs: Long)

    val requests = MutableSharedFlow<Request>(extraBufferCapacity = 4)
    val commands = MutableSharedFlow<Command>(extraBufferCapacity = 16)

    /** One line for the Settings screen: what the receiver is doing. */
    var status by mutableStateOf("")
        private set

    /** 0 ... 1: the volume a phone asked for (0 while muted). Used only while a cast movie plays. */
    var outputVolume by mutableFloatStateOf(1f)
        private set

    private const val LOG = "CAST"
    private const val PREFERRED_PORT = 49494

    private class Running(val renderer: DlnaRenderer, val ssdp: DlnaRendererSsdp?, val lock: WifiManager.MulticastLock?)

    @Volatile
    private var running: Running? = null
    private var starting = false
    private var generation = 0
    private var foreground = false

    /** The address of the cast movie that is open in the player right now (null = none). */
    @Volatile
    private var activeUri: String? = null

    /** A seek that arrived before the player was ready. */
    @Volatile
    private var pendingSeekMs = -1L

    @Volatile
    private var volumePercent = 100

    @Volatile
    private var muted = false

    // ------------------------------------------------------------------------------------------
    // Start and stop
    // ------------------------------------------------------------------------------------------

    /** The app is on the screen (true) or not (false): the receiver runs only while it is. */
    fun setForeground(context: Context, value: Boolean) {
        synchronized(this) { foreground = value }
        refresh(context)
    }

    /** Starts or stops the receiver to match "app on screen" and the Settings switch. */
    fun refresh(context: Context) {
        val app = context.applicationContext
        val wanted = synchronized(this) { foreground } && SettingsStore.get(app).castReceiver
        if (wanted) start(app) else stop()
    }

    private fun start(app: Context) {
        var token = 0
        synchronized(this) {
            if (running != null || starting) return
            starting = true
            generation++
            token = generation
        }
        status = "Starting..."
        Thread({ begin(app, token) }, "resonix-cast-start").start()
    }

    private fun begin(app: Context, token: Int) {
        var lock: WifiManager.MulticastLock? = null
        var renderer: DlnaRenderer? = null
        var ssdp: DlnaRendererSsdp? = null
        try {
            lock = DlnaDiscovery.acquireMulticastLock(app)
            val card = DlnaDiscovery.activeInterface(app) ?: DlnaRendererSsdp.pickInterface()
                ?: throw IOException("no network connection")
            val udn = udn(app)
            val name = friendlyName(app)
            val made = DlnaRenderer(udn, name, serverHeader(), host)
            renderer = made
            val port = made.start(null, PREFERRED_PORT)
            ssdp = DlnaRendererSsdp.forNetwork(udn, serverHeader(), card, port)

            var keep = false
            synchronized(this) {
                if (generation == token) {
                    running = Running(made, ssdp, lock)
                    keep = true
                }
                starting = false
            }
            if (keep) {
                status = "On: phones see this TV as \"$name\""
                AppLog.log(LOG, "cast receiver on (port $port)")
            } else {
                closeAll(made, ssdp, lock)
            }
        } catch (e: Exception) {
            AppLog.log(LOG, "cast receiver could not start: ${e.javaClass.simpleName}")
            closeAll(renderer, ssdp, lock)
            synchronized(this) { starting = false }
            status = "Could not start (${e.message ?: e.javaClass.simpleName})"
        }
    }

    /** Stops the receiver (the network goodbye is sent in the background). */
    fun stop() {
        var old: Running? = null
        synchronized(this) {
            generation++
            old = running
            running = null
        }
        activeUri = null
        status = ""
        val closing = old ?: return
        Thread({
            closeAll(closing.renderer, closing.ssdp, closing.lock)
            AppLog.log(LOG, "cast receiver off")
        }, "resonix-cast-stop").start()
    }

    private fun closeAll(renderer: DlnaRenderer?, ssdp: DlnaRendererSsdp?, lock: WifiManager.MulticastLock?) {
        try {
            ssdp?.close()
        } catch (e: Exception) {
            // already closed
        }
        try {
            renderer?.close()
        } catch (e: Exception) {
            // already closed
        }
        try {
            lock?.release()
        } catch (e: Exception) {
            // already released
        }
    }

    // ------------------------------------------------------------------------------------------
    // From the phone to the app
    // ------------------------------------------------------------------------------------------

    private val host = object : DlnaRenderer.Host {
        override fun onSetUri(uri: String, metadata: String) {
            // Nothing to do yet: the phone sends Play next.
        }

        override fun onPlay(uri: String, metadata: String, startMs: Long) {
            if (activeUri == uri) {
                commands.tryEmit(Command.Play)
                return
            }
            val entry = runCatching { DlnaProtocol.parseEntries(metadata).firstOrNull() }.getOrNull()
            val title = entry?.title?.takeIf { it.isNotBlank() } ?: titleFromAddress(uri)
            val subtitles = entry?.subtitles.orEmpty().map { subtitle ->
                SubtitleSource(Uri.parse(subtitle.url), subtitleMime(subtitle.kind), subtitle.label, null)
            }
            AppLog.log(LOG, "a phone sent a movie: $title")
            requests.tryEmit(Request(Uri.parse(uri), title, subtitles, startMs))
        }

        override fun onPause() {
            commands.tryEmit(Command.Pause)
        }

        override fun onStop() {
            commands.tryEmit(Command.Stop)
        }

        override fun onSeek(positionMs: Long) {
            if (activeUri != null) commands.tryEmit(Command.Seek(positionMs)) else pendingSeekMs = positionMs
        }

        override fun onVolume(percent: Int) {
            volumePercent = percent
            updateOutputVolume()
        }

        override fun onMute(muted: Boolean) {
            this@CastReceiver.muted = muted
            updateOutputVolume()
        }
    }

    private fun updateOutputVolume() {
        outputVolume = if (muted) 0f else volumePercent / 100f
    }

    private fun subtitleMime(kind: String): String = when (kind) {
        DlnaSubtitle.VTT -> MimeTypes.TEXT_VTT
        DlnaSubtitle.SSA -> MimeTypes.TEXT_SSA
        else -> MimeTypes.APPLICATION_SUBRIP
    }

    private fun titleFromAddress(uri: String): String {
        val name = Uri.parse(uri).lastPathSegment?.substringBeforeLast('.')
        return if (name.isNullOrBlank()) "Cast video" else name
    }

    // ------------------------------------------------------------------------------------------
    // From the player to the phone
    // ------------------------------------------------------------------------------------------

    /** The open cast movie tells how it is going. [state] is one of the DlnaRenderer.STATE_ values. */
    fun reportPlayback(uri: String, state: String, positionMs: Long, durationMs: Long) {
        activeUri = uri
        running?.renderer?.reportPlayback(uri, state, positionMs, durationMs)
    }

    /** The cast movie was closed (finished, BACK, or stopped by the phone). */
    fun reportStopped(uri: String) {
        if (activeUri == uri) activeUri = null
        running?.renderer?.reportStopped(uri)
    }

    /** A seek that came before the player was ready, or -1. */
    fun takePendingSeek(): Long {
        val value = pendingSeekMs
        pendingSeekMs = -1L
        return value
    }

    // ------------------------------------------------------------------------------------------

    private fun udn(app: Context): String {
        val prefs = app.getSharedPreferences("resonix_cast", Context.MODE_PRIVATE)
        val saved = prefs.getString("udn", null)
        if (saved != null) return saved
        val created = "uuid:" + UUID.randomUUID()
        prefs.edit().putString("udn", created).apply()
        return created
    }

    private fun friendlyName(app: Context): String {
        val device = runCatching { Settings.Global.getString(app.contentResolver, "device_name") }.getOrNull()
        val label = if (!device.isNullOrBlank()) device else Build.MODEL
        // A test build installed next to the real app gets its own name.
        val kind = if (app.packageName.endsWith(".debug")) "ResonixTV debug" else "ResonixTV"
        return "$kind ($label)"
    }

    private fun serverHeader(): String = "Android/${Build.VERSION.RELEASE} UPnP/1.0 ResonixTV/1.0"
}
