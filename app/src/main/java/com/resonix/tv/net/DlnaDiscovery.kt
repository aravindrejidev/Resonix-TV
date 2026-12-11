package com.resonix.tv.net

import android.content.Context
import android.net.ConnectivityManager
import android.net.wifi.WifiManager
import com.resonix.tv.diag.AppLog
import java.io.IOException
import java.net.NetworkInterface
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

/**
 * Finds media servers (DLNA / UPnP) on the network by itself: the TV calls out on the multicast
 * address (SSDP, see [DlnaSsdp]) a few times and every media server answers with the address of its
 * description, which is then read ([DlnaProtocol.fetchServer]). Each server is reported once.
 *
 * The flow does not end by itself (late answers still count): stop collecting when you have waited
 * long enough. Closing it releases the Wi-Fi multicast lock and the socket.
 */
object DlnaDiscovery {
    private const val SEARCH_ROUNDS = 4
    private const val ROUND_MS = 2500L
    private const val DESCRIPTION_TIMEOUT_MS = 4000
    private const val PARALLEL_FETCHES = 4
    private const val LOG = "DLNA_DISCOVERY"

    fun discover(context: Context): Flow<DlnaServer> = callbackFlow {
        val app = context.applicationContext
        val lock = acquireMulticastLock(app)
        val ssdp: DlnaSsdp? = try {
            DlnaSsdp(activeInterface(app), DlnaSsdp.MULTICAST_ADDRESS, DlnaSsdp.PORT)
        } catch (e: Exception) {
            AppLog.log(LOG, "search could not start: ${e.javaClass.simpleName}")
            null
        }

        if (ssdp == null) {
            close()
        } else {
            val seenLocations = ConcurrentHashMap<String, Boolean>()
            val reported = ConcurrentHashMap<String, Boolean>()
            val gate = Semaphore(PARALLEL_FETCHES)

            // Listening: every answer names the address of a description; each address is read once.
            launch(Dispatchers.IO) {
                try {
                    while (isActive) {
                        val location = ssdp.receiveLocation() ?: continue
                        if (seenLocations.putIfAbsent(location, true) != null) continue
                        launch(Dispatchers.IO) {
                            gate.withPermit {
                                val server = DlnaProtocol.fetchServer(location, DESCRIPTION_TIMEOUT_MS)
                                if (server != null && reported.putIfAbsent(server.id, true) == null) {
                                    AppLog.log(LOG, "found a media server (${server.host})")
                                    trySend(server)
                                }
                            }
                        }
                    }
                } catch (e: IOException) {
                    if (isActive) AppLog.log(LOG, "listening stopped: ${e.javaClass.simpleName}")
                }
            }

            // Calling out: a few times, because UDP may lose a packet.
            launch(Dispatchers.IO) {
                try {
                    repeat(SEARCH_ROUNDS) {
                        ssdp.sendSearches()
                        delay(ROUND_MS)
                    }
                } catch (e: IOException) {
                    if (isActive) AppLog.log(LOG, "search could not be sent: ${e.javaClass.simpleName}")
                }
            }
        }

        awaitClose {
            ssdp?.close()
            try {
                lock?.release()
            } catch (e: Exception) {
                // already released
            }
        }
    }

    /** Wi-Fi chips drop multicast packets to save power unless an app asks for them. */
    internal fun acquireMulticastLock(context: Context): WifiManager.MulticastLock? {
        return try {
            val wifi = context.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            val lock = wifi?.createMulticastLock("resonix-dlna")
            lock?.setReferenceCounted(false)
            lock?.acquire()
            lock
        } catch (e: Exception) {
            AppLog.log(LOG, "multicast lock not available: ${e.javaClass.simpleName}")
            null
        }
    }

    /** The network card of the connection in use (Wi-Fi or cable), so the call goes out the right way. */
    internal fun activeInterface(context: Context): NetworkInterface? {
        return try {
            val connectivity = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return null
            val network = connectivity.activeNetwork ?: return null
            val name = connectivity.getLinkProperties(network)?.interfaceName ?: return null
            val card = NetworkInterface.getByName(name)
            if (card != null && card.isUp) card else null
        } catch (e: Exception) {
            null
        }
    }
}
