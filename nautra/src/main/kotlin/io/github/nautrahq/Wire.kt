// SPDX-License-Identifier: Apache-2.0
package io.github.nautrahq

import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants.IPPROTO_TCP
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import org.json.JSONObject

/**
 * Joins the box's connections to the network, to the allowed endpoints only.
 * The page asks with {op: open | send | recv | close, ...}.
 */
internal class Wire(private val allowed: Set<Network.Endpoint>, private val onRefusal: (Refusal) -> Unit) {
    private val open = ConcurrentHashMap<Int, Socket>()
    private val next = AtomicInteger(1)
    @Volatile private var isOver = false

    /** Answers on another thread, with a value or with what went wrong. */
    fun ask(a: JSONObject, answer: (Any?, String?) -> Unit) {
        threads.execute { try { answer(handle(a), null) } catch (e: Exception) { answer(null, e.message ?: "failed") } }
    }

    private fun handle(a: JSONObject): Any {
        val id = a.optInt("id")
        when (a.getString("op")) {
            "open" -> {
                val name = a.getString("name").lowercase()
                val port = a.getInt("port")
                val endpoint = allowed.firstOrNull { it.host == name && it.port == port }
                if (endpoint == null) {
                    onRefusal(Refusal(Refusal.Kind.PORT, name, port))
                    throw IOException("not allowed")
                }
                val socket = connect(endpoint)
                val new = next.getAndIncrement()
                open[new] = socket
                if (isOver) close() // it may have ended in between
                return new
            }
            "send" -> {
                (open[id] ?: throw IOException("closed")).getOutputStream().write(decode(a.getString("data")))
                return true
            }
            "recv" -> {
                val socket = open[id] ?: return ""
                val buffer = ByteArray(MOST_READ)
                val n = try { socket.getInputStream().read(buffer) } catch (_: IOException) { -1 }
                return if (n > 0) encode(buffer.copyOf(n)) else "" // empty is the end
            }
            "close" -> {
                open.remove(id)?.close()
                return true
            }
            else -> throw IOException("not a request")
        }
    }

    /** Connects to an address that was checked, never to the name again: it could lead elsewhere the second time. */
    fun connect(to: Network.Endpoint): Socket {
        val written = Addresses.parse(to.address ?: to.host) // written out, so meant
        val addresses = if (written != null) listOf(written) else {
            val found = InetAddress.getAllByName(to.host).toList()
            found.filter(Addresses::isPublic).ifEmpty {
                onRefusal(Refusal(Refusal.Kind.ADDRESS, to.host, to.port, found.first().hostAddress))
                throw IOException("not allowed")
            }
        }
        var last = IOException("no connection")
        for ((k, address) in addresses.withIndex()) {
            if (isOver) break
            val socket = Socket()
            try {
                // An address that does not answer is given up sooner while there is another to try.
                socket.connect(InetSocketAddress(address, to.port), if (k == addresses.lastIndex) OPEN_MS else NEXT_MS)
                notice(socket)
                return socket
            } catch (e: IOException) {
                socket.close()
                last = e
            }
        }
        throw last
    }

    /** Notices a peer that is gone without a word, as after the app was stopped for a while. */
    private fun notice(socket: Socket) {
        socket.keepAlive = true
        try {
            ParcelFileDescriptor.fromSocket(socket).use { for ((option, value) in KEEP_ALIVE) Os.setsockoptInt(it.fileDescriptor, IPPROTO_TCP, option, value) }
        } catch (_: Exception) {} // the system's own times, then
    }

    fun close() {
        isOver = true
        for (id in open.keys) open.remove(id)?.let { threads.execute { it.close() } }
    }

    private companion object {
        const val MOST_READ = 256 * 1024
        const val OPEN_MS = 20_000
        const val NEXT_MS = 3_000
        val KEEP_ALIVE = mapOf(4 to 15, 5 to 5, 6 to 3) // TCP_KEEPIDLE, TCP_KEEPINTVL, TCP_KEEPCNT
        val threads = Executors.newCachedThreadPool { Thread(it, "nautra-wire").apply { isDaemon = true } } // each may wait for long
    }
}
