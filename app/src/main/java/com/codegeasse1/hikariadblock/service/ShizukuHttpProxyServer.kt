package com.codegeasse1.hikariadblock.service

import android.content.Context
import android.net.ConnectivityManager
import android.os.Build
import android.system.OsConstants
import com.codegeasse1.hikariadblock.data.dao.DnsLogDao
import com.codegeasse1.hikariadblock.data.entities.DnsLogEntry
import com.codegeasse1.hikariadblock.data.repository.FilterListRepository
import com.codegeasse1.hikariadblock.utils.DomainSanitizer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import timber.log.Timber
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Parsed HTTP proxy request header block (pure Kotlin for unit testing).
 */
data class ParsedProxyRequest(
    val isConnect: Boolean,
    val host: String,
    val port: Int,
    val forwardedHeaderBytes: ByteArray,
    val initialBodyBytes: ByteArray,
)

object HttpProxyRequestParser {

    /**
     * Read and parse an HTTP/1.x proxy request (`CONNECT host:port` or absolute-URI HTTP).
     * Returns null on EOF or malformed input.
     */
    fun readAndParse(input: InputStream): ParsedProxyRequest? {
        val headerOut = ByteArrayOutputStream(1024)
        val buf = ByteArray(1)
        var prev3 = 0
        var prev2 = 0
        var prev1 = 0
        var total = 0
        var foundEnd = false

        while (total < MAX_HEADER_BYTES) {
            val read = input.read(buf)
            if (read == -1) return null
            val b = buf[0].toInt() and 0xFF
            headerOut.write(b)
            total++
            if (prev3 == '\r'.code && prev2 == '\n'.code && prev1 == '\r'.code && b == '\n'.code) {
                foundEnd = true
                break
            }
            // Also tolerate bare LF LF
            if (prev1 == '\n'.code && b == '\n'.code) {
                foundEnd = true
                break
            }
            prev3 = prev2
            prev2 = prev1
            prev1 = b
        }
        if (!foundEnd) return null

        val raw = headerOut.toString(Charsets.ISO_8859_1.name())
        return parseHeaderText(raw)
    }

    fun parseHeaderText(headerText: String): ParsedProxyRequest? {
        val lines = headerText.replace("\r\n", "\n").split('\n')
        val requestLine = lines.firstOrNull { it.isNotBlank() } ?: return null
        val parts = requestLine.trim().split(Regex("\\s+"), limit = 3)
        if (parts.size < 2) return null

        val method = parts[0].uppercase()
        val target = parts[1]
        val version = if (parts.size >= 3) parts[2] else "HTTP/1.1"

        val headers = mutableListOf<Pair<String, String>>()
        var hostHeaderValue: String? = null
        for (i in 1 until lines.size) {
            val line = lines[i]
            if (line.isBlank()) continue
            val colon = line.indexOf(':')
            if (colon <= 0) continue
            val name = line.substring(0, colon).trim()
            val value = line.substring(colon + 1).trim()
            if (name.equals("Host", ignoreCase = true)) {
                hostHeaderValue = value
            }
            headers.add(name to value)
        }

        if (method == "CONNECT") {
            val (host, port) = parseHostPort(target, defaultPort = 443) ?: return null
            return ParsedProxyRequest(
                isConnect = true,
                host = host,
                port = port,
                forwardedHeaderBytes = ByteArray(0),
                initialBodyBytes = ByteArray(0),
            )
        }

        // Plain HTTP: absolute-URI (http://host[:port]/path?q) or origin-form (/path) + Host header
        val (host, port, originTarget) = parseHttpTarget(target, hostHeaderValue) ?: return null

        var rebuilt = StringBuilder()
        rebuilt.append(method).append(' ').append(originTarget).append(' ').append(version).append("\r\n")
        for ((name, value) in headers) {
            if (name.equals("Proxy-Connection", ignoreCase = true) ||
                name.equals("Proxy-Authorization", ignoreCase = true) ||
                name.equals("Connection", ignoreCase = true)
            ) {
                continue
            }
            rebuilt.append(name).append(": ").append(value).append("\r\n")
        }
        // Force Connection: close for plain HTTP so the client never reuses this
        // single-host upstream socket for a different host via proxy keep-alive.
        rebuilt.append("Connection: close\r\n\r\n")

        return ParsedProxyRequest(
            isConnect = false,
            host = host,
            port = port,
            forwardedHeaderBytes = rebuilt.toString().toByteArray(Charsets.ISO_8859_1),
            initialBodyBytes = ByteArray(0),
        )
    }

    private fun parseHttpTarget(target: String, hostHeader: String?): Triple<String, Int, String>? {
        val lower = target.lowercase()
        if (lower.startsWith("http://") || lower.startsWith("https://")) {
            val defaultPort = if (lower.startsWith("https://")) 443 else 80
            val afterScheme = target.substring(target.indexOf("://") + 3)
            val pathIdx = afterScheme.indexOf('/')
            val authority = if (pathIdx >= 0) afterScheme.substring(0, pathIdx) else afterScheme
            val originPath = if (pathIdx >= 0) afterScheme.substring(pathIdx) else "/"
            val (host, port) = parseHostPort(authority, defaultPort) ?: return null
            return Triple(host, port, originPath)
        }
        val (host, port) = hostHeader?.let { parseHostPort(it, 80) } ?: return null
        val originPath = if (target.startsWith("/")) target else "/$target"
        return Triple(host, port, originPath)
    }

    fun parseHostPort(authority: String, defaultPort: Int): Pair<String, Int>? {
        val trimmed = authority.trim().substringAfterLast('@')
        if (trimmed.isEmpty()) return null
        return if (trimmed.startsWith("[")) {
            val closeIdx = trimmed.indexOf(']')
            if (closeIdx <= 1) return null
            val host = trimmed.substring(1, closeIdx).trimEnd('.').lowercase()
            val portPart = trimmed.substring(closeIdx + 1)
            val port = if (portPart.startsWith(":")) {
                portPart.substring(1).toIntOrNull() ?: return null
            } else defaultPort
            host to port
        } else {
            val colonIdx = trimmed.lastIndexOf(':')
            if (colonIdx > 0) {
                val host = trimmed.substring(0, colonIdx).trimEnd('.').lowercase()
                val port = trimmed.substring(colonIdx + 1).toIntOrNull() ?: return null
                host to port
            } else {
                trimmed.trimEnd('.').lowercase() to defaultPort
            }
        }
    }

    private const val MAX_HEADER_BYTES = 32 * 1024
}

/**
 * Local HTTP/HTTPS CONNECT proxy server used by Shizuku Mode on non-root
 * devices (via `settings put global http_proxy 127.0.0.1:<port>`).
 *
 * - Runs completely in userspace with NO root and NO VpnService (so no VPN
 *   status-bar icon and no VPN slot conflict).
 * - Checks every host against [FilterListRepository] (whitelist, blocklist,
 *   custom rules, YouTube ad domains, and all enabled filter list tries/blooms).
 * - Resolves calling app UID on Android 10+ via
 *   [ConnectivityManager.getConnectionOwnerUid] so whitelisted apps, firewall
 *   rules, and per-app log attribution work seamlessly.
 * - Tracks open relayed sockets by domain and package so blacklisting a domain
 *   or blocking an app tears down existing connections immediately.
 */
class ShizukuHttpProxyServer(
    private val context: Context,
    private val filterRepo: FilterListRepository,
    private val dnsLogDao: DnsLogDao,
    private val scope: CoroutineScope,
    private val whitelistedAppsProvider: () -> Set<String>,
    private val firewallManagerProvider: () -> FirewallManager?,
    private val recordLogProvider: () -> Boolean,
    private val safeSearchProvider: () -> Boolean,
    private val upstreamDnsProvider: () -> String = { "1.1.1.1" },
    private val fallbackDnsProvider: () -> String = { "8.8.8.8" },
    private val procTcpUidProvider: ((Int) -> Int)? = null,
) {
    private val ownUid = context.applicationInfo.uid
    private val running = AtomicBoolean(false)
    private var serverSocket: ServerSocket? = null
    private var executor: ExecutorService? = null

    @Volatile
    var boundPort: Int = 0
        private set

    private class ActiveSession(
        val domain: String,
        val packageName: String,
        val clientSocket: Socket,
        @Volatile var upstreamSocket: Socket? = null,
    ) {
        fun closeQuietly() {
            try { upstreamSocket?.close() } catch (_: Exception) {}
            try { clientSocket.close() } catch (_: Exception) {}
        }
    }

    private val activeSessions = ConcurrentHashMap.newKeySet<ActiveSession>()

    fun start(preferredPort: Int = DEFAULT_PORT): Int {
        if (running.get() && serverSocket?.isClosed == false && boundPort > 0) {
            return boundPort
        }
        stop()

        val server = try {
            ServerSocket().apply {
                reuseAddress = true
                bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), preferredPort))
            }
        } catch (_: Exception) {
            // Fall back to any ephemeral port on 127.0.0.1 if preferredPort is busy
            ServerSocket().apply {
                reuseAddress = true
                bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0))
            }
        }

        serverSocket = server
        boundPort = server.localPort
        running.set(true)

        val pool = Executors.newCachedThreadPool { r ->
            Thread(r, "hikari-shizuku-proxy").apply { isDaemon = true }
        }
        executor = pool

        pool.execute {
            try {
                while (running.get() && !server.isClosed) {
                    try {
                        val client = server.accept()
                        try {
                            pool.execute { handleClient(client, pool) }
                        } catch (_: Throwable) {
                            try { client.close() } catch (_: Exception) {}
                        }
                    } catch (e: Exception) {
                        if (running.get() && !server.isClosed) {
                            Timber.w(e, "ShizukuHttpProxyServer accept error")
                        }
                    }
                }
            } catch (t: Throwable) {
                if (running.get()) {
                    Timber.e(t, "ShizukuHttpProxyServer accept loop terminated unexpectedly")
                }
            } finally {
                // Mark dead on exit so ShizukuProxyService watchdog detects & restarts immediately
                running.set(false)
            }
        }

        Timber.d("ShizukuHttpProxyServer listening on 127.0.0.1:$boundPort")
        return boundPort
    }

    fun isAlive(): Boolean = running.get() && serverSocket?.isClosed == false && boundPort > 0

    fun closeConnectionsForNewlyBlockedDomains() {
        for (session in activeSessions) {
            val (blocked, _) = filterRepo.evaluateDomainForProxy(session.domain)
            if (blocked) {
                session.closeQuietly()
                activeSessions.remove(session)
            }
        }
    }

    fun closeConnectionsForFirewallChange() {
        val fw = firewallManagerProvider() ?: return
        val whitelisted = whitelistedAppsProvider()
        for (session in activeSessions) {
            if (session.packageName.isNotEmpty() &&
                session.packageName !in whitelisted &&
                fw.shouldBlock(session.packageName)
            ) {
                session.closeQuietly()
                activeSessions.remove(session)
            }
        }
    }

    fun closeAllActiveSessions() {
        activeSessions.forEach { it.closeQuietly() }
        activeSessions.clear()
    }

    fun stop() {
        running.set(false)
        boundPort = 0
        try { serverSocket?.close() } catch (_: Exception) {}
        serverSocket = null
        activeSessions.forEach { it.closeQuietly() }
        activeSessions.clear()
        try { executor?.shutdownNow() } catch (_: Exception) {}
        executor = null
        Timber.d("ShizukuHttpProxyServer stopped")
    }

    private fun handleClient(client: Socket, pool: ExecutorService) {
        var session: ActiveSession? = null
        try {
            client.soTimeout = CLIENT_TIMEOUT_MS
            client.tcpNoDelay = true

            val clientIn = client.getInputStream()
            val clientOut = client.getOutputStream()

            val request = HttpProxyRequestParser.readAndParse(clientIn) ?: return
            val host = DomainSanitizer.sanitizeDomain(request.host).ifEmpty { request.host }
            val queryType = if (request.isConnect) "HTTPS" else "HTTP"
            val startMs = System.currentTimeMillis()

            val (uid, packageName, appLabel) = resolveClientApp(client)

            // Never block our own app's downloads/updates
            if (uid == ownUid || packageName == context.packageName) {
                relayRequest(
                    client = client,
                    clientIn = clientIn,
                    clientOut = clientOut,
                    request = request,
                    host = host,
                    packageName = packageName,
                    pool = pool,
                    onSessionCreated = { sess -> session = sess },
                    onConnected = {},
                )
                return
            }

            val isAppWhitelisted = packageName.isNotEmpty() && packageName in whitelistedAppsProvider()
            if (!isAppWhitelisted) {
                val fw = firewallManagerProvider()
                if (fw != null && packageName.isNotEmpty() && fw.shouldBlock(packageName)) {
                    sendForbidden(clientOut)
                    logEvent(host, true, System.currentTimeMillis() - startMs, appLabel, packageName, "", FilterListRepository.BLOCK_REASON_FIREWALL, queryType)
                    return
                }

                val (blocked, reason) = filterRepo.evaluateDomainForProxy(host)
                if (blocked) {
                    sendForbidden(clientOut)
                    logEvent(host, true, System.currentTimeMillis() - startMs, appLabel, packageName, "", reason, queryType)
                    return
                }
            }

            relayRequest(
                client = client,
                clientIn = clientIn,
                clientOut = clientOut,
                request = request,
                host = host,
                packageName = packageName,
                pool = pool,
                onSessionCreated = { sess -> session = sess },
                onConnected = { resolvedIp ->
                    // Log immediately on upstream connect rather than waiting for long-lived
                    // HTTP/2 CONNECT tunnels to close (which can stay open for minutes).
                    logEvent(host, false, System.currentTimeMillis() - startMs, appLabel, packageName, resolvedIp, "", queryType)
                },
            )
        } catch (e: Exception) {
            if (running.get()) {
                Timber.d("Proxy client error: ${e.message}")
            }
        } finally {
            session?.let {
                activeSessions.remove(it)
                it.closeQuietly()
            } ?: run {
                try { client.close() } catch (_: Exception) {}
            }
        }
    }

    private fun relayRequest(
        client: Socket,
        clientIn: InputStream,
        clientOut: OutputStream,
        request: ParsedProxyRequest,
        host: String,
        packageName: String,
        pool: ExecutorService,
        onSessionCreated: (ActiveSession) -> Unit,
        onConnected: (String) -> Unit,
    ) {
        val targetHost = if (safeSearchProvider() && isGoogleSearchHost(host)) {
            "forcesafesearch.google.com"
        } else {
            host
        }
        val upstream = connectUpstream(targetHost, request.port)
        val resolvedIp = upstream.inetAddress?.hostAddress ?: ""
        val sess = ActiveSession(host, packageName, client, upstream)
        activeSessions.add(sess)
        onSessionCreated(sess)
        onConnected(resolvedIp)

        upstream.soTimeout = RELAY_TIMEOUT_MS
        upstream.tcpNoDelay = true
        client.soTimeout = RELAY_TIMEOUT_MS

        if (request.isConnect) {
            clientOut.write(CONNECT_OK_RESPONSE)
            clientOut.flush()
        } else {
            upstream.getOutputStream().write(request.forwardedHeaderBytes)
            upstream.getOutputStream().flush()
        }

        val upIn = upstream.getInputStream()
        val upOut = upstream.getOutputStream()

        val c2u = pool.submit {
            copyStream(clientIn, upOut)
            try { upstream.shutdownOutput() } catch (_: Exception) {}
        }
        copyStream(upIn, clientOut)
        try { client.close() } catch (_: Exception) {}
        try { upstream.close() } catch (_: Exception) {}
        try { c2u.get() } catch (_: Exception) {}
    }

    private fun connectUpstream(host: String, port: Int): Socket {
        // Resolve directly via clean UDP DNS first so Hikari-whitelisted sites
        // succeed even when system Private DNS (DoT) is blocking ad domains.
        val addresses = DirectDnsResolver.resolve(
            host = host,
            upstreamDns = upstreamDnsProvider(),
            fallbackDns = fallbackDnsProvider(),
        )
        // Try IPv4 addresses first (matches mobile/dual-stack reliability), then any remaining
        val ordered = addresses.sortedBy { if (it is java.net.Inet4Address) 0 else 1 }
        var lastError: Exception? = null
        for (addr in ordered) {
            val s = Socket(Proxy.NO_PROXY)
            try {
                s.connect(InetSocketAddress(addr, port), CONNECT_TIMEOUT_MS)
                return s
            } catch (e: Exception) {
                lastError = e
                try { s.close() } catch (_: Exception) {}
            }
        }
        throw lastError ?: java.net.UnknownHostException(host)
    }

    private fun copyStream(input: InputStream, output: OutputStream) {
        val buffer = ByteArray(16 * 1024)
        try {
            while (running.get()) {
                val n = input.read(buffer)
                if (n <= 0) break
                output.write(buffer, 0, n)
                output.flush()
            }
        } catch (_: Exception) {
            // Normal on socket close/reset
        }
    }

    private fun sendForbidden(out: OutputStream) {
        try {
            out.write(FORBIDDEN_RESPONSE)
            out.flush()
        } catch (_: Exception) {}
    }

    private fun resolveClientApp(client: Socket): Triple<Int, String, String> {
        var uid = -1
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            try {
                val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                val local = client.remoteSocketAddress as? InetSocketAddress
                val remote = client.localSocketAddress as? InetSocketAddress
                if (cm != null && local != null && remote != null) {
                    uid = cm.getConnectionOwnerUid(OsConstants.IPPROTO_TCP, local, remote)
                }
            } catch (_: Exception) {
                uid = -1
            }
        }
        if (uid < 0 && client.port > 0) {
            uid = procTcpUidProvider?.invoke(client.port) ?: -1
        }
        if (uid < 0) return Triple(-1, "", "")
        return try {
            val pm = context.packageManager
            val pkg = pm.getPackagesForUid(uid)?.firstOrNull() ?: ""
            val label = if (pkg.isNotEmpty()) {
                try {
                    pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
                } catch (_: Exception) { pkg }
            } else ""
            Triple(uid, pkg, label)
        } catch (_: Exception) {
            Triple(uid, "", "")
        }
    }

    private fun logEvent(
        domain: String,
        isBlocked: Boolean,
        responseTimeMs: Long,
        appName: String,
        packageName: String,
        resolvedIp: String,
        blockedBy: String,
        queryType: String = "HTTPS",
    ) {
        if (!recordLogProvider()) return
        scope.launch(Dispatchers.IO) {
            try {
                dnsLogDao.insert(
                    DnsLogEntry(
                        domain = domain,
                        isBlocked = isBlocked,
                        queryType = queryType,
                        responseTimeMs = responseTimeMs,
                        appName = appName,
                        packageName = packageName,
                        resolvedIp = resolvedIp,
                        blockedBy = blockedBy,
                        timestamp = System.currentTimeMillis(),
                    )
                )
            } catch (e: Exception) {
                Timber.w(e, "Failed to log proxy event for $domain")
            }
        }
    }

    private fun isGoogleSearchHost(host: String): Boolean =
        host == "www.google.com" || host == "google.com"

    companion object {
        const val DEFAULT_PORT = 18080
        private const val CONNECT_TIMEOUT_MS = 10_000
        private const val CLIENT_TIMEOUT_MS = 15_000
        private const val RELAY_TIMEOUT_MS = 120_000
        private val CONNECT_OK_RESPONSE =
            "HTTP/1.1 200 Connection Established\r\n\r\n".toByteArray(Charsets.ISO_8859_1)
        private val FORBIDDEN_RESPONSE =
            ("HTTP/1.1 403 Forbidden\r\n" +
                "Content-Type: text/plain\r\n" +
                "Content-Length: 25\r\n" +
                "Connection: close\r\n\r\n" +
                "Blocked by Hikari AdBlock").toByteArray(Charsets.ISO_8859_1)
    }
}
