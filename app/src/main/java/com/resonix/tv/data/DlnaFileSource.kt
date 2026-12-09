package com.resonix.tv.data

import android.net.Uri
import androidx.media3.common.MimeTypes
import com.resonix.tv.net.DlnaEntry
import com.resonix.tv.net.DlnaPath
import com.resonix.tv.net.DlnaProtocol
import com.resonix.tv.net.DlnaRegistry
import com.resonix.tv.net.DlnaServer
import com.resonix.tv.net.DlnaSubtitle
import com.resonix.tv.player.SubtitleSource
import java.util.concurrent.ConcurrentHashMap

/**
 * A media server (DLNA / UPnP) as a [FileSource], so the same browser, sorting, resume and
 * next-episode code that serves USB drives and network shares serves it too.
 *
 * A folder "path" is the chain of the server's folder ids (see [DlnaPath]); the file browser only
 * ever hands back names it got from [listRaw], and this class remembers which id and address each
 * name stands for. Movies on a media server often have no file extension in their title, so one is
 * added (from the address or the type the server gives), because the browser lists by extension.
 * All calls ask the server: use them from a background thread.
 */
class DlnaFileSource(private val server: DlnaServer) : FileSource {

    /** One line of a listed folder: the name the browser shows, and what the server told about it. */
    private class Line(val name: String, val entry: DlnaEntry)

    /** Folder path -> its lines by name, from the last time the folder was listed. */
    private val folders = ConcurrentHashMap<String, Map<String, Line>>()

    override fun listRaw(dir: String): List<SourceItem> {
        val entries = DlnaProtocol.browse(server, DlnaPath.objectId(dir))
        val taken = HashSet<String>()
        val lines = LinkedHashMap<String, Line>()
        val items = ArrayList<SourceItem>(entries.size)
        for (entry in entries) {
            val wanted = if (entry.folder) entry.title else withExtension(entry)
            val name = uniqueName(wanted, entry.folder, taken)
            lines[name] = Line(name, entry)
            items.add(SourceItem(name, entry.folder, entry.sizeBytes))
            if (entry.folder) {
                DlnaRegistry.rememberTitle(server.id, DlnaPath.child(dir, entry.id), entry.title)
            } else {
                DlnaRegistry.rememberAddress(entry.url, server.id, dir, name)
            }
        }
        folders[dir] = lines
        return items
    }

    override fun join(dir: String, name: String): String {
        val id = folders[dir]?.get(name)?.entry?.id ?: name
        return DlnaPath.child(dir, id)
    }

    override fun parent(dir: String): String? = DlnaPath.parent(dir)

    override fun uriOf(dir: String, name: String): Uri {
        val url = folders[dir]?.get(name)?.entry?.url
        return if (url.isNullOrEmpty()) Uri.EMPTY else Uri.parse(url)
    }

    override fun displayPath(dir: String): String {
        if (dir.isEmpty()) return ""
        val names = ArrayList<String>()
        var path = ""
        for (id in dir.split(DlnaPath.SEP)) {
            path = DlnaPath.child(path, id)
            names.add(DlnaRegistry.titleOf(server.id, path) ?: "...")
        }
        return names.joinToString(" / ")
    }

    /** The subtitle files the server lists with the movie (they are not separate files on a media server). */
    override fun attachedSubtitles(dir: String, name: String): List<SubtitleSource>? {
        val lines = folders[dir] ?: run {
            runCatching { listRaw(dir) }
            folders[dir]
        } ?: return null
        val line = lines[name] ?: return null
        return line.entry.subtitles.map { subtitle ->
            SubtitleSource(Uri.parse(subtitle.url), subtitleMime(subtitle.kind), subtitle.label, null)
        }
    }

    private fun subtitleMime(kind: String): String = when (kind) {
        DlnaSubtitle.VTT -> MimeTypes.TEXT_VTT
        DlnaSubtitle.SSA -> MimeTypes.TEXT_SSA
        else -> MimeTypes.APPLICATION_SUBRIP
    }

    private fun withExtension(entry: DlnaEntry): String {
        if (FileBrowser.isMediaName(entry.title)) return entry.title
        val extension = extensionFromAddress(entry.url)
            ?: extensionFromMime(entry.mimeType)
            ?: if (entry.audio) "mp3" else "mkv"
        return entry.title + "." + extension
    }

    private fun extensionFromAddress(url: String): String? {
        val last = Uri.parse(url).lastPathSegment ?: return null
        val extension = last.substringAfterLast('.', "").lowercase()
        return if (extension.isNotEmpty() && FileBrowser.isMediaName("x.$extension")) extension else null
    }

    private fun extensionFromMime(mime: String): String? = when (mime) {
        "video/x-matroska", "video/matroska" -> "mkv"
        "video/mp4", "video/x-m4v" -> "mp4"
        "video/mpeg", "video/mpg", "video/x-mpeg" -> "mpg"
        "video/x-msvideo", "video/avi", "video/msvideo" -> "avi"
        "video/quicktime" -> "mov"
        "video/x-ms-wmv", "video/x-ms-asf" -> "wmv"
        "video/mp2t", "video/vnd.dlna.mpeg-tts" -> "ts"
        "video/webm" -> "webm"
        "video/x-flv" -> "flv"
        "video/3gpp" -> "3gp"
        "audio/mpeg", "audio/mp3" -> "mp3"
        "audio/flac", "audio/x-flac" -> "flac"
        "audio/mp4", "audio/x-m4a", "audio/m4a" -> "m4a"
        "audio/ogg", "application/ogg" -> "ogg"
        "audio/wav", "audio/x-wav", "audio/vnd.wave" -> "wav"
        "audio/aac", "audio/x-aac" -> "aac"
        "audio/x-ms-wma" -> "wma"
        "audio/opus" -> "opus"
        else -> null
    }

    /** Two lines with the same title get "(2)", "(3)" ... (before the extension), so every name stays unique. */
    private fun uniqueName(wanted: String, folder: Boolean, taken: MutableSet<String>): String {
        if (taken.add(wanted)) return wanted
        val dot = if (folder) -1 else wanted.lastIndexOf('.')
        val stem = if (dot > 0) wanted.substring(0, dot) else wanted
        val tail = if (dot > 0) wanted.substring(dot) else ""
        var number = 2
        var candidate = "$stem ($number)$tail"
        while (!taken.add(candidate)) {
            number++
            candidate = "$stem ($number)$tail"
        }
        return candidate
    }
}
