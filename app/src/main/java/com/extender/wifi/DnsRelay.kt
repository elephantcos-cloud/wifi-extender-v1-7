package com.extender.wifi

import android.net.ConnectivityManager
import android.net.Network
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException

/**
 * Small DNS forwarder (UDP) with a short-lived cache. The client phones' VPN sends
 * DNS queries here; answers are fetched through the router's Wi-Fi network.
 */
class DnsRelay(
    private val cm: ConnectivityManager,
    private val selector: UpstreamSelector
) {

    private class CacheEntry(val response: ByteArray, val expiresAt: Long)

    private val pool = Executors.newCachedThreadPool(RelayThreadFactory("dns"))
    private val cache = object : LinkedHashMap<String, CacheEntry>(256, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CacheEntry>?): Boolean =
            size > MAX_CACHE
    }

    @Volatile
    private var running = false
    private var socket: DatagramSocket? = null

    @Throws(IOException::class)
    fun start(bindAddress: InetAddress, port: Int) {
        val s = DatagramSocket(InetSocketAddress(bindAddress, port))
        socket = s
        running = true
        pool.execute { loop(s) }
    }

    fun stop() {
        running = false
        try {
            socket?.close()
        } catch (_: Exception) {
        }
        pool.shutdownNow()
    }

    private fun loop(s: DatagramSocket) {
        val buf = ByteArray(4096)
        while (running) {
            val packet = DatagramPacket(buf, buf.size)
            try {
                s.receive(packet)
            } catch (e: IOException) {
                break
            }
            val query = buf.copyOfRange(packet.offset, packet.offset + packet.length)
            val from = packet.address
            val fromPort = packet.port
            try {
                pool.execute {
                    try {
                        answer(s, query, from, fromPort)
                    } catch (_: Exception) {
                        // one bad query must never take the worker (or the app) down
                    }
                }
            } catch (e: RejectedExecutionException) {
                break
            }
        }
    }

    private fun answer(s: DatagramSocket, query: ByteArray, to: InetAddress, port: Int) {
        if (query.size < 12) return
        val key = String(query, 2, query.size - 2, Charsets.ISO_8859_1)
        val now = System.currentTimeMillis()

        val hit = synchronized(cache) { cache[key] }
        if (hit != null && hit.expiresAt > now) {
            val response = hit.response.copyOf()
            response[0] = query[0]
            response[1] = query[1]
            try {
                s.send(DatagramPacket(response, response.size, to, port))
            } catch (_: IOException) {
            }
            return
        }

        val network = selector.pick()
        val reply = if (network != null) queryUpstream(network, query) else null
        val response = when {
            reply != null -> reply
            // Upstream did not answer: a recently expired answer is better than none.
            hit != null && now - hit.expiresAt < STALE_MS -> hit.response.copyOf().also {
                it[0] = query[0]
                it[1] = query[1]
            }
            else -> return
        }
        try {
            s.send(DatagramPacket(response, response.size, to, port))
        } catch (_: IOException) {
            return
        }
        if (reply != null && cacheable(reply, reply.size)) {
            synchronized(cache) { cache[key] = CacheEntry(reply, System.currentTimeMillis() + CACHE_TTL_MS) }
        }
    }

    /**
     * Asks the router's DNS first; if it is slow, asks all servers at once and takes the first
     * good answer, then repeats once more in case a packet was lost.
     */
    private fun queryUpstream(network: Network, query: ByteArray): ByteArray? {
        var socket: DatagramSocket? = null
        var errorReply: ByteArray? = null
        try {
            val servers = upstreamServers(network).distinct()
            val sock = DatagramSocket()
            socket = sock
            network.bindSocket(sock)
            val buf = ByteArray(4096)
            val rounds = listOf(Pair(1, 350L), Pair(servers.size, 900L), Pair(servers.size, 1800L))
            for ((count, wait) in rounds) {
                for (server in servers.take(count)) {
                    try {
                        sock.send(DatagramPacket(query, query.size, server, 53))
                    } catch (_: IOException) {
                        // this server is unreachable, the others may still work
                    }
                }
                val deadline = System.currentTimeMillis() + wait
                while (true) {
                    val left = deadline - System.currentTimeMillis()
                    if (left <= 0L) break
                    sock.soTimeout = left.toInt()
                    val packet = DatagramPacket(buf, buf.size)
                    try {
                        sock.receive(packet)
                    } catch (e: SocketTimeoutException) {
                        break
                    }
                    if (packet.port != 53 || packet.address !in servers || packet.length < 12 ||
                        buf[0] != query[0] || buf[1] != query[1]
                    ) continue
                    val reply = buf.copyOf(packet.length)
                    val rcode = reply[3].toInt() and 0x0F
                    if (rcode == 2 || rcode == 5) {
                        errorReply = reply // server failure / refused: wait for another server
                        continue
                    }
                    return reply
                }
            }
        } catch (_: IOException) {
            // network changed or went away
        } finally {
            socket?.close()
        }
        return errorReply
    }

    private fun cacheable(reply: ByteArray, length: Int): Boolean {
        if (length < 12) return false
        val truncated = (reply[2].toInt() and 0x02) != 0
        val rcode = reply[3].toInt() and 0x0F
        val answers = ((reply[6].toInt() and 0xFF) shl 8) or (reply[7].toInt() and 0xFF)
        return !truncated && rcode == 0 && answers > 0
    }

    private fun upstreamServers(network: Network): List<InetAddress> {
        val list = ArrayList<InetAddress>()
        val servers = cm.getLinkProperties(network)?.dnsServers
        if (servers != null) {
            for (server in servers) if (server is Inet4Address) list.add(server)
        }
        list.add(InetAddress.getByName("8.8.8.8"))
        list.add(InetAddress.getByName("1.1.1.1"))
        return list
    }

    companion object {
        private const val MAX_CACHE = 512
        private const val CACHE_TTL_MS = 30_000L
        private const val STALE_MS = 300_000L
    }
}
