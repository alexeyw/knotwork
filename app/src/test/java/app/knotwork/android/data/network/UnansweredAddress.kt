package app.knotwork.android.data.network

import java.io.Closeable
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket

/**
 * A loopback port that never answers a connect request: a listener that accepts nothing, with its
 * queue filled, so the system drops what comes next. To a client it is what a local network
 * address is on Android 17 without the permission — silence — and it needs no network.
 */
class UnansweredAddress : Closeable {

    private val listener = ServerSocket(0, 1, InetAddress.getByName(HOST))
    private val queued = mutableListOf<Socket>()

    /** `127.0.0.1:<port>`. */
    val authority: String = "$HOST:${listener.localPort}"

    init {
        while (connects()) {
            check(queued.size < MOST_QUEUED) {
                "the listener on $authority still answers after ${queued.size} connections"
            }
        }
    }

    private fun connects(): Boolean {
        val socket = Socket()
        return try {
            socket.connect(InetSocketAddress(HOST, listener.localPort), PROBE_MS)
            queued += socket
            true
        } catch (_: IOException) {
            socket.close()
            false
        }
    }

    override fun close() {
        queued.forEach { it.close() }
        listener.close()
    }

    private companion object {
        const val HOST = "127.0.0.1"
        const val PROBE_MS = 300
        const val MOST_QUEUED = 500
    }
}
