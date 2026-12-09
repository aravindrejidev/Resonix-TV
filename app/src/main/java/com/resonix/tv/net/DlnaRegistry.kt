package com.resonix.tv.net

import java.util.concurrent.ConcurrentHashMap

/**
 * How the browser names a folder of a media server. A media server has no paths, only ids, so a
 * "path" here is the chain of folder ids, joined by an invisible separator. "" = the top folder.
 */
object DlnaPath {
    const val SEP = '\u001F'

    /** The id every media server uses for its top folder. */
    const val ROOT_ID = "0"

    /** The server's own id of the folder at the end of [dir]. */
    fun objectId(dir: String): String = if (dir.isEmpty()) ROOT_ID else dir.substringAfterLast(SEP)

    fun child(dir: String, id: String): String = if (dir.isEmpty()) id else dir + SEP + id

    /** The folder above [dir]; null for the top folder. */
    fun parent(dir: String): String? = if (dir.isEmpty()) null else dir.substringBeforeLast(SEP, "")
}

/**
 * What the app remembers about media servers while it runs (nothing is saved to disk):
 * the servers found by the search, the folder names seen on the way (for the heading), and where
 * each movie address was listed (so "next episode" and subtitles also work from Recently Watched).
 */
object DlnaRegistry {
    private const val MAX_ADDRESSES = 4000

    private val servers = ConcurrentHashMap<String, DlnaServer>()
    private val titles = ConcurrentHashMap<String, String>()

    /** Where a movie address was listed: the server, the folder (see [DlnaPath]) and the line's name there. */
    class Place(val serverId: String, val dir: String, val name: String)

    private val places = object : LinkedHashMap<String, Place>(256, 0.75f, false) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Place>?): Boolean =
            size > MAX_ADDRESSES
    }

    fun put(server: DlnaServer) {
        servers[server.id] = server
    }

    fun find(id: String): DlnaServer? = servers[id]

    /** All servers found since the app started, by name. */
    fun all(): List<DlnaServer> = servers.values.sortedBy { it.name.lowercase() }

    fun rememberTitle(serverId: String, dir: String, title: String) {
        titles[serverId + "|" + dir] = title
    }

    fun titleOf(serverId: String, dir: String): String? = titles[serverId + "|" + dir]

    fun rememberAddress(url: String, serverId: String, dir: String, name: String) {
        synchronized(places) { places[url] = Place(serverId, dir, name) }
    }

    fun placeOf(url: String): Place? = synchronized(places) { places[url] }
}
