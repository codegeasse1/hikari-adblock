package com.codegeasse1.hikariadblock.service

import timber.log.Timber
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Lightweight local DNS frontend listening on [listenPort] (15353) and
 * forwarding to the Go standalone DNS engine on [upstreamPort] (15354).
 *
 * Purpose:
 * 1. Rewrites DNS response TTLs via [DnsPacketTtlRewriter] (blocked -> 1s,
 *    allowed -> max 5s) so Android `resolv` and browser DNS caches update
 *    within 1 second on Off / Whitelist / Blacklist.
 * 2. Preserves the original client source port in [proxyPortToClientPort] so
 *    [GoTunnelAdapter]'s `AppResolver` still attributes queries to the real
 *    originating app (for Logs + Firewall) even though packets hop locally.
 */
class LocalDnsFrontendProxy(
    private val listenPort: Int = 15353,
    private val upstreamPort: Int = 15354,
) {
    private val running = AtomicBoolean(false)
    private var executor: ExecutorService? = null

    private var udp4Socket: DatagramSocket? = null
    private var udp6Socket: DatagramSocket? = null
    private var tcp4Server: ServerSocket? = null
    private var tcp6Server: ServerSocket? = null

    /** Maps local forwarder ephemeral source port -> original client source port. */
    private val proxyPortToClientPort = ConcurrentHashMap<Int, Int>()

    fun resolveOriginalClientPort(forwarderSourcePort: Int): Int =
        proxyPortToClientPort[forwarderSourcePort] ?: forwarderSourcePort

    fun start(): Boolean {
        if (!running.compareAndSet(false, true)) return true
        return try {
            val pool = Executors.newCachedThreadPool { r ->
                Thread(r, "hikari-dns-frontend").apply { isDaemon = true }
            }
            executor = pool

            val loopback4 = InetAddress.getByName("127.0.0.1")
            udp4Socket = DatagramSocket(null).apply {
                reuseAddress = true
                bind(InetSocketAddress(loopback4, listenPort))
            }
            tcp4Server = ServerSocket().apply {
                reuseAddress = true
                bind(InetSocketAddress(loopback4, listenPort))
            }

            // Best-effort IPv6 loopback bind so ip6tables REDIRECT works cleanly too.
            try {
                val loopback6 = InetAddress.getByName("::1")
                udp6Socket = DatagramSocket(null).apply {
                    reuseAddress = true
                    bind(InetSocketAddress(loopback6, listenPort))
                }
                tcp6Server = ServerSocket().apply {
                    reuseAddress = true
                    bind(InetSocketAddress(loopback6, listenPort))
                }
            } catch (e: Exception) {
                Timber.d("IPv6 loopback bind skipped: ${e.message}")
            }

            udp4Socket?.let { sock -> pool.execute { runUdpLoop(sock, pool, loopback4) } }
            udp6Socket?.let { sock -> pool.execute { runUdpLoop(sock, pool, loopback4) } }
            tcp4Server?.let { srv -> pool.execute { runTcpLoop(srv, pool, loopback4) } }
            tcp6Server?.let { srv -> pool.execute { runTcpLoop(srv, pool, loopback4) } }

            Timber.d("LocalDnsFrontendProxy started on :$listenPort -> :$upstreamPort")
            true
        } catch (e: Exception) {
            Timber.e(e, "Failed to start LocalDnsFrontendProxy on :$listenPort")
            stop()
            false
        }
    }

    fun stop() {
        if (!running.compareAndSet(true, false) &&
            udp4Socket == null && udp6Socket == null &&
            tcp4Server == null && tcp6Server == null
        ) {
            return
        }
        try { udp4Socket?.close() } catch (_: Exception) {}
        try { udp6Socket?.close() } catch (_: Exception) {}
        try { tcp4Server?.close() } catch (_: Exception) {}
        try { tcp6Server?.close() } catch (_: Exception) {}
        udp4Socket = null
        udp6Socket = null
        tcp4Server = null
        tcp6Server = null
        proxyPortToClientPort.clear()
        try { executor?.shutdownNow() } catch (_: Exception) {}
        executor = null
        Timber.d("LocalDnsFrontendProxy stopped")
    }

    private fun runUdpLoop(serverSocket: DatagramSocket, pool: ExecutorService, upstreamHost: InetAddress) {
        while (running.get() && !serverSocket.isClosed) {
            try {
                val buf = ByteArray(4096)
                val packet = DatagramPacket(buf, buf.size)
                serverSocket.receive(packet)
                val queryCopy = packet.data.copyOf(packet.length)
                val clientAddr = packet.address
                val clientPort = packet.port
                pool.execute {
                    handleUdpQuery(serverSocket, queryCopy, clientAddr, clientPort, upstreamHost)
                }
            } catch (e: Exception) {
                if (running.get() && !serverSocket.isClosed) {
                    Timber.w(e, "UDP DNS loop error")
                }
            }
        }
    }

    private fun handleUdpQuery(
        serverSocket: DatagramSocket,
        query: ByteArray,
        clientAddr: InetAddress,
        clientPort: Int,
        upstreamHost: InetAddress,
    ) {
        var forwardSocket: DatagramSocket? = null
        var mappedPort = -1
        try {
            forwardSocket = DatagramSocket(0, upstreamHost).apply {
                soTimeout = UPSTREAM_TIMEOUT_MS
            }
            mappedPort = forwardSocket.localPort
            proxyPortToClientPort[mappedPort] = clientPort

            forwardSocket.send(DatagramPacket(query, query.size, upstreamHost, upstreamPort))

            val respBuf = ByteArray(4096)
            val respPacket = DatagramPacket(respBuf, respBuf.size)
            forwardSocket.receive(respPacket)

            DnsPacketTtlRewriter.rewriteResponseTtl(respPacket.data, respPacket.length)
            if (!serverSocket.isClosed) {
                serverSocket.send(
                    DatagramPacket(respPacket.data, respPacket.length, clientAddr, clientPort)
                )
            }
        } catch (e: Exception) {
            if (running.get()) {
                Timber.d("UDP DNS forward failed: ${e.message}")
            }
        } finally {
            if (mappedPort > 0) proxyPortToClientPort.remove(mappedPort)
            try { forwardSocket?.close() } catch (_: Exception) {}
        }
    }

    private fun runTcpLoop(server: ServerSocket, pool: ExecutorService, upstreamHost: InetAddress) {
        while (running.get() && !server.isClosed) {
            try {
                val client = server.accept()
                pool.execute { handleTcpClient(client, upstreamHost) }
            } catch (e: Exception) {
                if (running.get() && !server.isClosed) {
                    Timber.w(e, "TCP DNS accept error")
                }
            }
        }
    }

    private fun handleTcpClient(client: Socket, upstreamHost: InetAddress) {
        var upstream: Socket? = null
        var mappedPort = -1
        try {
            client.soTimeout = UPSTREAM_TIMEOUT_MS
            val clientIn = DataInputStream(client.getInputStream())
            val clientOut = DataOutputStream(client.getOutputStream())
            val queryLen = clientIn.readUnsignedShort()
            if (queryLen <= 0 || queryLen > 65535) return
            val query = ByteArray(queryLen)
            clientIn.readFully(query)

            upstream = Socket().apply {
                bind(InetSocketAddress(upstreamHost, 0))
                soTimeout = UPSTREAM_TIMEOUT_MS
            }
            mappedPort = upstream.localPort
            proxyPortToClientPort[mappedPort] = client.port
            upstream.connect(InetSocketAddress(upstreamHost, upstreamPort), UPSTREAM_TIMEOUT_MS)

            val upOut = DataOutputStream(upstream.getOutputStream())
            val upIn = DataInputStream(upstream.getInputStream())
            upOut.writeShort(queryLen)
            upOut.write(query)
            upOut.flush()

            val respLen = upIn.readUnsignedShort()
            if (respLen <= 0 || respLen > 65535) return
            val resp = ByteArray(respLen)
            upIn.readFully(resp)

            DnsPacketTtlRewriter.rewriteResponseTtl(resp, resp.size)
            clientOut.writeShort(respLen)
            clientOut.write(resp)
            clientOut.flush()
        } catch (e: Exception) {
            if (running.get()) {
                Timber.d("TCP DNS forward failed: ${e.message}")
            }
        } finally {
            if (mappedPort > 0) proxyPortToClientPort.remove(mappedPort)
            try { upstream?.close() } catch (_: Exception) {}
            try { client.close() } catch (_: Exception) {}
        }
    }

    companion object {
        private const val UPSTREAM_TIMEOUT_MS = 5_000
    }
}
