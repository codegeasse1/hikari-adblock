package com.codegeasse1.hikariadblock.service

import java.io.ByteArrayOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.ConcurrentHashMap
import kotlin.random.Random

/**
 * Pure-Kotlin UDP DNS resolver used by [ShizukuHttpProxyServer] so that
 * browser/proxy traffic resolves using Hikari AdBlock's configured upstream
 * DNS (bypassing Android's system Private DNS). That guarantees domains
 * whitelisted inside Hikari AdBlock still resolve even while system Private
 * DNS blocks ads across all non-proxy apps.
 */
object DirectDnsResolver {

    private const val DNS_TIMEOUT_MS = 1200
    private const val CACHE_TTL_MS = 5_000L

    private data class CacheEntry(val addresses: List<InetAddress>, val expiresAt: Long)

    private val cache = ConcurrentHashMap<String, CacheEntry>()

    fun clearCache() {
        cache.clear()
    }

    /**
     * Resolve [host] to IP addresses using [upstreamDns] (or fallback [fallbackDns])
     * directly over UDP:53, falling back to system [InetAddress.getAllByName] only
     * for local/unresolvable hosts.
     */
    fun resolve(
        host: String,
        upstreamDns: String = "1.1.1.1",
        fallbackDns: String = "8.8.8.8",
    ): List<InetAddress> {
        val clean = host.trim().trimEnd('.').lowercase()
        if (clean.isEmpty()) return emptyList()

        // Fast-path IP literals without hitting DNS
        if (isIpLiteral(clean)) {
            return InetAddress.getAllByName(clean).toList()
        }

        val now = System.currentTimeMillis()
        cache[clean]?.let { entry ->
            if (entry.expiresAt > now && entry.addresses.isNotEmpty()) {
                return entry.addresses
            }
        }

        val servers = buildList {
            val primary = sanitizeServerIp(upstreamDns)
            if (primary != null) add(primary)
            val secondary = sanitizeServerIp(fallbackDns)
            if (secondary != null && secondary !in this) add(secondary)
            if (isEmpty()) add("1.1.1.1")
        }.take(2)

        for (server in servers) {
            val v4 = queryUdp(clean, qType = 1, serverIp = server)
            if (v4.isNotEmpty()) {
                cache[clean] = CacheEntry(v4, now + CACHE_TTL_MS)
                return v4
            }
        }

        // Fast system fallback (also covers IPv6-only mobile networks where UDP:53 to IPv4 literals is restricted)
        val systemResolved = try {
            InetAddress.getAllByName(clean).toList()
        } catch (_: Exception) {
            emptyList()
        }
        if (systemResolved.isNotEmpty()) {
            cache[clean] = CacheEntry(systemResolved, now + CACHE_TTL_MS)
            return systemResolved
        }

        val v6 = queryUdp(clean, qType = 28, serverIp = servers.first())
        if (v6.isNotEmpty()) {
            cache[clean] = CacheEntry(v6, now + CACHE_TTL_MS)
            return v6
        }

        throw java.net.UnknownHostException(clean)
    }

    private fun sanitizeServerIp(raw: String): String? {
        val s = raw.trim()
        // Ignore placeholder, loopback, or AdGuard filtering IP so whitelisted sites always resolve
        if (s.isEmpty() || s == "0.0.0.0" || s == "127.0.0.1" || s == "94.140.14.14" || s == "94.140.15.15") {
            return null
        }
        return if (isIpLiteral(s)) s else null
    }

    private fun isIpLiteral(s: String): Boolean {
        if (s.contains(':')) return true
        val parts = s.split('.')
        return parts.size == 4 && parts.all { p -> p.toIntOrNull()?.let { it in 0..255 } == true }
    }

    private fun queryUdp(host: String, qType: Int, serverIp: String): List<InetAddress> {
        var sock: DatagramSocket? = null
        return try {
            val txId = Random.nextInt(1, 65535)
            val query = buildDnsQuery(txId, host, qType)
            sock = DatagramSocket().apply { soTimeout = DNS_TIMEOUT_MS }
            val serverAddr = InetSocketAddress(InetAddress.getByName(serverIp), 53)
            sock.send(DatagramPacket(query, query.size, serverAddr))

            val respBuf = ByteArray(2048)
            val respPacket = DatagramPacket(respBuf, respBuf.size)
            sock.receive(respPacket)
            parseDnsResponse(respPacket.data, respPacket.length, txId)
        } catch (_: Exception) {
            emptyList()
        } finally {
            try { sock?.close() } catch (_: Exception) {}
        }
    }

    internal fun buildDnsQuery(txId: Int, host: String, qType: Int): ByteArray {
        val out = ByteArrayOutputStream(64)
        // Header: ID, Flags (RD=1 -> 0x0100), QDCOUNT=1, AN=0, NS=0, AR=0
        out.write((txId ushr 8) and 0xFF)
        out.write(txId and 0xFF)
        out.write(0x01)
        out.write(0x00)
        out.write(0x00); out.write(0x01)
        out.write(0x00); out.write(0x00)
        out.write(0x00); out.write(0x00)
        out.write(0x00); out.write(0x00)

        for (label in host.split('.')) {
            if (label.isEmpty()) continue
            val bytes = label.toByteArray(Charsets.US_ASCII)
            out.write(bytes.size and 0x3F)
            out.write(bytes)
        }
        out.write(0)
        out.write((qType ushr 8) and 0xFF)
        out.write(qType and 0xFF)
        out.write(0x00); out.write(0x01) // QCLASS = IN
        return out.toByteArray()
    }

    internal fun parseDnsResponse(buf: ByteArray, length: Int, expectedTxId: Int): List<InetAddress> {
        if (length < 12) return emptyList()
        val id = ((buf[0].toInt() and 0xFF) shl 8) or (buf[1].toInt() and 0xFF)
        if (id != expectedTxId) return emptyList()
        val flagsHigh = buf[2].toInt() and 0xFF
        if ((flagsHigh and 0x80) == 0) return emptyList()
        val rcode = buf[3].toInt() and 0x0F
        if (rcode != 0) return emptyList()

        val qdCount = ((buf[4].toInt() and 0xFF) shl 8) or (buf[5].toInt() and 0xFF)
        val anCount = ((buf[6].toInt() and 0xFF) shl 8) or (buf[7].toInt() and 0xFF)
        if (anCount == 0) return emptyList()

        var pos = 12
        for (i in 0 until qdCount) {
            pos = skipName(buf, pos, length)
            if (pos < 0 || pos + 4 > length) return emptyList()
            pos += 4
        }

        val results = mutableListOf<InetAddress>()
        for (i in 0 until anCount) {
            pos = skipName(buf, pos, length)
            if (pos < 0 || pos + 10 > length) break
            val type = ((buf[pos].toInt() and 0xFF) shl 8) or (buf[pos + 1].toInt() and 0xFF)
            val rdLength = ((buf[pos + 8].toInt() and 0xFF) shl 8) or (buf[pos + 9].toInt() and 0xFF)
            val rdataOffset = pos + 10
            if (rdataOffset + rdLength > length) break

            if ((type == 1 && rdLength == 4) || (type == 28 && rdLength == 16)) {
                val raw = buf.copyOfRange(rdataOffset, rdataOffset + rdLength)
                try {
                    val addr = InetAddress.getByAddress(raw)
                    // Skip sinkhole zero addresses
                    if (!addr.isAnyLocalAddress) {
                        results.add(addr)
                    }
                } catch (_: Exception) {}
            }
            pos = rdataOffset + rdLength
        }
        return results.sortedBy { if (it is Inet4Address) 0 else 1 }
    }

    private fun skipName(buf: ByteArray, start: Int, limit: Int): Int {
        var pos = start
        var steps = 0
        while (pos < limit && steps < 128) {
            val len = buf[pos].toInt() and 0xFF
            if (len == 0) return pos + 1
            if ((len and 0xC0) == 0xC0) return if (pos + 2 <= limit) pos + 2 else -1
            if ((len and 0xC0) != 0) return -1
            pos += 1 + len
            steps++
        }
        return -1
    }
}
