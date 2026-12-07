package com.codegeasse1.hikariadblock.service

import android.content.Context
import android.content.pm.PackageManager
import android.provider.Settings
import rikka.shizuku.Shizuku
import timber.log.Timber
import java.io.InputStream
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Runs the DNS-redirect iptables rules through Shizuku (shell/ADB identity)
 * instead of root. Used by Shizuku Proxy Mode — the same rules as
 * [IptablesManager] (built by its shared command builders) but executed via
 * Shizuku's `newProcess`, which grants shell-UID privileges without root.
 *
 * No VpnService is involved, so the system never shows the VPN status-bar
 * icon. Requirements:
 * - The Shizuku (or Sui) app must be installed and running.
 * - This app's Shizuku permission must be granted (auto with root backend,
 *   or a one-time grant dialog / Shizuku-app grant with the ADB backend).
 *
 * Caveat: shell can run iptables on stock Android (same as `adb shell
 * iptables`), but a handful of OEMs restrict it — setupRules() then reports
 * failure cleanly and the service shows a start-failed notification.
 *
 * Robustness notes (added after user reports of "mode won't enable" and
 * "stuck on Connecting"):
 * - Every Shizuku command runs under a hard timeout. `iptables` can block
 *   indefinitely on the xtables lock, and an unbounded wait used to leave
 *   the proxy permanently in the STARTING state.
 * - Permission is confirmed by polling [checkSelfPermission] in addition to
 *   the result callback, because some Shizuku forks (notably Shevery) do
 *   not reliably deliver OnRequestPermissionResultListener.
 */
object ShizukuManager {

    const val PERMISSION_REQUEST_CODE = 1010

    /** Per-command hard timeout. iptables/settings commands are quick; a
     *  shell that never returns must not be able to hang the caller. */
    private const val CMD_TIMEOUT_MS = 8_000L

    /** Overall wall-clock budget for applying the full rule set. */
    private const val SETUP_TIMEOUT_MS = 45_000L

    /** How often the permission polling fallback re-checks the grant. */
    private const val PERMISSION_POLL_INTERVAL_MS = 500L

    /** How long to wait for the user/backend to grant permission before
     *  giving up. The Shizuku-app dialog can sit on screen for a while,
     *  and the user may switch apps to grant. */
    const val PERMISSION_TIMEOUT_MS = 60_000L

    private val drainExecutor = Executors.newCachedThreadPool { r ->
        Thread(r, "shizuku-drain").apply { isDaemon = true }
    }

    private val initialized = AtomicBoolean(false)

    /**
     * True while the user has asked to enable Shizuku mode but we have not yet
     * managed to start [ShizukuProxyService] (e.g. the foreground-service start
     * was blocked because the grant dialog backgrounded us). The UI checks this
     * on resume so the start can be retried from a foreground context.
     */
    @Volatile
    var pendingEnable: Boolean = false

    /**
     * Register a permanent permission-result listener. Call once from
     * [com.codegeasse1.hikariadblock.HikariApp.onCreate].
     *
     * Some Shizuku forks deliver the grant out-of-band or with an
     * unexpected request code, so this listener only logs; the enable flow
     * independently polls [checkSelfPermission] and never depends on the
     * callback firing.
     */
    fun init() {
        if (!initialized.compareAndSet(false, true)) return
        try {
            Shizuku.addRequestPermissionResultListener { requestCode, grantResult ->
                Timber.d("Shizuku permission result: requestCode=$requestCode grantResult=$grantResult")
            }
        } catch (e: Exception) {
            Timber.w(e, "Shizuku addRequestPermissionResultListener failed")
        }
    }

    /** True when the Shizuku server binder is alive (Shizuku is running). */
    fun isBinderAlive(): Boolean = try {
        Shizuku.pingBinder()
    } catch (e: Exception) {
        Timber.w(e, "Shizuku pingBinder failed")
        false
    }

    /** True when the installed Shizuku server is too old (pre-v11). */
    fun isPreV11(): Boolean = try {
        Shizuku.isPreV11()
    } catch (e: Exception) {
        true
    }

    /** True when this app has been granted Shizuku permission. */
    fun hasPermission(): Boolean = try {
        Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
    } catch (e: Exception) {
        Timber.w(e, "Shizuku checkSelfPermission failed")
        false
    }

    /**
     * Request Shizuku permission and block the calling (background) thread
     * until the grant is observed, the user denies, or [timeoutMs] elapses.
     *
     * Unlike a callback-only implementation this ALSO polls
     * [checkSelfPermission] — which re-queries the server whenever the
     * cached value is false — so it still succeeds on Shizuku forks that
     * fail to deliver the result callback (e.g. Shevery).
     *
     * MUST be called from a background thread.
     */
    fun requestPermissionAndWait(timeoutMs: Long = PERMISSION_TIMEOUT_MS): Boolean {
        if (hasPermission()) return true

        // 0 = pending, 1 = granted, -1 = denied
        val result = AtomicInteger(0)
        val listener = object : Shizuku.OnRequestPermissionResultListener {
            override fun onRequestPermissionResult(requestCode: Int, grantResult: Int) {
                if (grantResult == PackageManager.PERMISSION_GRANTED) {
                    result.compareAndSet(0, 1)
                } else {
                    result.compareAndSet(0, -1)
                }
            }
        }

        try {
            Shizuku.addRequestPermissionResultListener(listener)
            try {
                Shizuku.requestPermission(PERMISSION_REQUEST_CODE)
            } catch (e: Exception) {
                // Some forks throw here yet still show the dialog — keep polling.
                Timber.e(e, "Shizuku requestPermission failed — falling back to polling")
            }

            val deadline = System.currentTimeMillis() + timeoutMs
            while (System.currentTimeMillis() < deadline) {
                if (hasPermission()) {
                    Timber.d("Shizuku permission granted (observed)")
                    return true
                }
                if (result.get() == -1) {
                    Timber.w("Shizuku permission denied by user")
                    return false
                }
                try {
                    Thread.sleep(PERMISSION_POLL_INTERVAL_MS)
                } catch (ie: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return hasPermission()
                }
            }
            Timber.w("Shizuku permission not granted within ${timeoutMs}ms")
            return hasPermission()
        } finally {
            try {
                Shizuku.removeRequestPermissionResultListener(listener)
            } catch (ignore: Exception) {
                // best-effort cleanup
            }
        }
    }

    /**
     * Async wrapper around [requestPermissionAndWait]. [onResult] is invoked
     * on a background thread once the outcome is known. Kept for callers
     * that cannot block.
     */
    fun requestPermission(onResult: (Boolean) -> Unit) {
        Thread { onResult(requestPermissionAndWait()) }.apply {
            name = "shizuku-permission"
            isDaemon = true
        }.start()
    }

    /**
     * Block (background thread) until the permission is observed as granted,
     * the binder dies, or [timeoutMs] elapses.
     *
     * Used by [ShizukuProxyService] as a safety net: if it is (re)started
     * while no grant is visible yet — e.g. a just-granted permission that has
     * not propagated, or a boot/widget start — it waits here instead of burning
     * its short retry budget and giving up. MUST be called from a background
     * thread.
     */
    fun waitForPermissionGrant(timeoutMs: Long = PERMISSION_TIMEOUT_MS): Boolean {
        if (hasPermission()) return true
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (hasPermission()) return true
            if (!isBinderAlive()) return false
            try {
                Thread.sleep(PERMISSION_POLL_INTERVAL_MS)
            } catch (ie: InterruptedException) {
                Thread.currentThread().interrupt()
                return hasPermission()
            }
        }
        return hasPermission()
    }

    /**
     * Block (background thread) until the Shizuku binder is available or the
     * timeout elapses. Polls [isBinderAlive] — mirrors the classic
     * `Shizuku.waitForBinder()` helper (which newer API versions no longer
     * expose). MUST be called from a background thread (never the main
     * thread). Returns true once the binder is alive.
     */
    fun waitForBinder(timeoutMs: Long = 10_000): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (isBinderAlive()) return true
            try {
                Thread.sleep(100)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                return isBinderAlive()
            }
        }
        return isBinderAlive()
    }

    /** Outcome of a Shizuku iptables setup attempt. */
    enum class SetupResult {
        /** Rules were applied and verified — the proxy can run. */
        SUCCESS,

        /**
         * Every available firewall backend was refused by the device/ROM
         * (shell netfilter access denied). Retrying cannot help, so the caller
         * should surface an actionable error instead of looping.
         */
        BLOCKED,

        /** A (likely transient) failure — worth retrying. */
        FAILED,
    }

    /**
     * A way of actually manipulating the kernel's netfilter tables. Tried in
     * order until one verifiably works (see [FIREWALL_BACKENDS]):
     *
     *  - `iptables-legacy`  — the `iptables`/`ip6tables` binaries; work for root
     *    and on most stock/AOSP ROMs.
     *  - `iptables-nft`     — the `iptables-nft`/`ip6tables-nft` variant, for
     *    kernels that dropped legacy netfilter support.
     *  - `nftables`         — native `nft` commands talking straight to the
     *    kernel over netlink (see [NftablesManager]). Uses a different kernel
     *    entry point / SELinux permission than the two iptables paths, so it
     *    can succeed on ROMs that refuse the iptables ioctl path.
     */
    private class FirewallBackend(
        val label: String,
        val probeCommand: String,
        /** Cheap read-only netfilter access check used by the pre-flight probe.
         *  Deliberately does NOT suppress stderr, so a permission refusal is
         *  visible in the output instead of looking like an empty table. */
        val accessProbeCommand: String,
        val setupCommands: (Context, Boolean, Collection<Int>) -> List<String>,
        val teardownCommands: (String?) -> List<String>,
        val activeCheckCommand: String,
        val activeMarker: String,
    )

    private val FIREWALL_BACKENDS = listOf(
        FirewallBackend(
            label = "iptables-legacy",
            probeCommand = binaryProbe(IptablesManager.BIN_IPV4),
            accessProbeCommand = "${IptablesManager.BIN_IPV4} -t nat -L OUTPUT -n",
            setupCommands = { ctx, blockDoT, wl ->
                IptablesManager.buildSetupCommandsIpv4(ctx, blockDoT, wl, bin = IptablesManager.BIN_IPV4) +
                    IptablesManager.buildSetupCommandsIpv6(ctx, blockDoT, wl, bin6 = IptablesManager.BIN_IPV6)
            },
            teardownCommands = { restoreMode ->
                IptablesManager.buildTeardownCommands(IptablesManager.BIN_IPV4, IptablesManager.BIN_IPV6, restoreMode)
            },
            activeCheckCommand = "${IptablesManager.BIN_IPV4} -t nat -L OUTPUT -n 2>/dev/null",
            activeMarker = IptablesManager.CHAIN,
        ),
        FirewallBackend(
            label = "iptables-nft",
            probeCommand = binaryProbe(IptablesManager.BIN_NFT_IPV4),
            accessProbeCommand = "${IptablesManager.BIN_NFT_IPV4} -t nat -L OUTPUT -n",
            setupCommands = { ctx, blockDoT, wl ->
                IptablesManager.buildSetupCommandsIpv4(ctx, blockDoT, wl, bin = IptablesManager.BIN_NFT_IPV4) +
                    IptablesManager.buildSetupCommandsIpv6(ctx, blockDoT, wl, bin6 = IptablesManager.BIN_NFT_IPV6)
            },
            teardownCommands = { restoreMode ->
                IptablesManager.buildTeardownCommands(IptablesManager.BIN_NFT_IPV4, IptablesManager.BIN_NFT_IPV6, restoreMode)
            },
            activeCheckCommand = "${IptablesManager.BIN_NFT_IPV4} -t nat -L OUTPUT -n 2>/dev/null",
            activeMarker = IptablesManager.CHAIN,
        ),
        FirewallBackend(
            label = "nftables",
            probeCommand = binaryProbe(NftablesManager.BIN),
            accessProbeCommand = "${NftablesManager.BIN} list tables",
            setupCommands = { ctx, blockDoT, wl ->
                NftablesManager.buildSetupCommands(ctx, blockDoT, wl)
            },
            teardownCommands = { _ -> NftablesManager.buildTeardownCommands() },
            activeCheckCommand = NftablesManager.activeCheckCommand(),
            activeMarker = NftablesManager.ACTIVE_MARKER,
        ),
    )

    private fun binaryProbe(bin: String): String =
        "command -v $bin >/dev/null 2>&1 || $bin --version >/dev/null 2>&1"

    @Volatile
    private var activeBackend: FirewallBackend? = null

    /** Human-readable label of the backend that last applied the rules. */
    val lastUsedBackend: String? get() = activeBackend?.label

    /**
     * stderr fingerprints that mean "this identity may not touch netfilter" —
     * as opposed to a rule syntax problem or a missing table (both of which
     * retrying/another backend could fix). Deliberately narrow so that e.g.
     * "can't initialize ip6tables table `nat': Table does not exist", which is
     * normal on kernels without IPv6 NAT, is NOT mistaken for a ROM block.
     */
    private val BLOCKED_PATTERNS = listOf(
        "Permission denied",
        "you must be root",
        "Operation not permitted",
    )

    private fun looksBlocked(output: String): Boolean =
        BLOCKED_PATTERNS.any { output.contains(it, ignoreCase = true) }

    private enum class BackendOutcome { SUCCESS, BLOCKED, FAILED, UNAVAILABLE }

    private data class ExecResult(
        val ok: Boolean,
        val timedOut: Boolean,
        val output: String,
    )

    /**
     * Run a single shell command through Shizuku with a hard timeout.
     *
     * Both output pipes are drained on separate threads (a command that
     * fills the stderr pipe buffer while we read stdout would otherwise
     * deadlock), and the process is killed if it exceeds [CMD_TIMEOUT_MS]
     * (e.g. `iptables` waiting on the xtables lock).
     */
    private fun exec(cmd: String, logErrors: Boolean = true): ExecResult {
        return try {
            val process = Shizuku.newProcess(arrayOf("sh", "-c", cmd), null, null)
            val outFuture = drain(process.inputStream)
            val errFuture = drain(process.errorStream)

            try {
                process.waitForTimeout(CMD_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            } catch (e: Exception) {
                Timber.w(e, "waitForTimeout failed for: $cmd")
            }

            val alive = try {
                process.alive()
            } catch (e: Exception) {
                false
            }
            if (alive) {
                Timber.w("Shizuku cmd timed out after ${CMD_TIMEOUT_MS}ms — killing: $cmd")
                try {
                    process.destroy()
                } catch (e: Exception) {
                    // ignore — best-effort kill
                }
                return ExecResult(false, true, "")
            }

            val exit = try {
                process.exitValue()
            } catch (e: Exception) {
                -1
            }
            val output = awaitOutput(outFuture)
            val err = awaitOutput(errFuture)
            if (exit != 0 && logErrors) {
                Timber.e("Shizuku cmd FAILED (exit=$exit): $cmd\n$output$err")
            }
            ExecResult(exit == 0, false, output + err)
        } catch (e: Exception) {
            Timber.e(e, "Shizuku exec failed: $cmd")
            ExecResult(false, false, "")
        }
    }

    private fun drain(stream: InputStream): Future<String> =
        drainExecutor.submit(Callable {
            try {
                stream.bufferedReader().use { it.readText() }
            } catch (e: Exception) {
                ""
            }
        })

    private fun awaitOutput(future: Future<String>): String = try {
        future.get(1, TimeUnit.SECONDS)
    } catch (e: Exception) {
        ""
    }

    /** True if a backend's binary exists on the device (checked through Shizuku's shell). */
    private fun binaryExists(backend: FirewallBackend): Boolean =
        exec(backend.probeCommand).ok

    /**
     * Cheap pre-flight probe used when Shizuku mode is selected or started.
     *
     * Runs ONE read-only netfilter command per installed backend and reports
     * true only when every backend that exists on the device refuses it with a
     * permission error. Returns false the moment a backend answers without a
     * refusal (or none is installed), so a working device is never pre-empted.
     *
     * Lets the UI say "this ROM/kernel blocks shell iptables" immediately,
     * instead of loading filters and burning the full retry budget first.
     * MUST be called from a background thread, and only once the binder is
     * alive and permission is granted (otherwise every probe just fails).
     */
    fun probeNetfilterBlocked(): Boolean {
        var anyAvailable = false
        for (backend in FIREWALL_BACKENDS) {
            if (!binaryExists(backend)) continue
            anyAvailable = true
            val result = exec(backend.accessProbeCommand, logErrors = false)
            if (!looksBlocked(result.output)) {
                Timber.d("Shizuku pre-flight: ${backend.label} accessible — not blocked")
                return false
            }
            Timber.d("Shizuku pre-flight: ${backend.label} refused by device")
        }
        return anyAvailable
    }

    /** Check if our rules are active using a specific backend. */
    private fun isActive(backend: FirewallBackend): Boolean {
        val result = exec(backend.activeCheckCommand, logErrors = false)
        return result.output.contains(backend.activeMarker)
    }

    /**
     * Try to apply and verify the full rule set with one backend.
     * The overall budget is per-backend so a wedged shell aborts cleanly and
     * the next backend still gets a chance.
     */
    private fun tryBackend(
        backend: FirewallBackend,
        context: Context,
        blockDoT: Boolean,
        whitelistUids: Collection<Int>
    ): BackendOutcome {
        if (!binaryExists(backend)) {
            Timber.d("Shizuku firewall backend ${backend.label} not present on device")
            return BackendOutcome.UNAVAILABLE
        }

        val commands = backend.setupCommands(context, blockDoT, whitelistUids)

        var blocked = false
        val deadline = System.currentTimeMillis() + SETUP_TIMEOUT_MS
        for (cmd in commands) {
            if (System.currentTimeMillis() > deadline) {
                Timber.e("Shizuku ${backend.label} setup exceeded ${SETUP_TIMEOUT_MS}ms — aborting backend")
                return BackendOutcome.FAILED
            }
            val result = exec(cmd)
            if (result.timedOut) {
                // A hung command means the shell/subsystem is wedged — don't
                // queue more commands behind it.
                return BackendOutcome.FAILED
            }
            if (!result.ok && looksBlocked(result.output)) blocked = true
        }

        return when {
            isActive(backend) -> {
                Timber.d("Shizuku iptables rules verified active via ${backend.label}")
                BackendOutcome.SUCCESS
            }
            blocked -> {
                Timber.w("Shizuku backend ${backend.label} refused by device (shell netfilter access denied)")
                BackendOutcome.BLOCKED
            }
            else -> {
                Timber.w("Shizuku iptables rules NOT active after ${backend.label} setup")
                BackendOutcome.FAILED
            }
        }
    }

    /**
     * Apply the DNS redirect rules via Shizuku, trying each available firewall
     * backend until one verifiably works (legacy `iptables`, then `iptables-nft`,
     * then native `nft`).
     *
     * Mirrors [IptablesManager.setupRules] semantics: each command runs
     * individually, IPv6 failures are tolerated, and success requires the
     * rules to be verifiably active.
     *
     * Returns [SetupResult.BLOCKED] when every backend was refused by the
     * ROM (e.g. "Permission denied (you must be root)") — retrying cannot
     * help there, so the caller can show an immediate, actionable error
     * instead of staying on "Connecting…".
     */
    fun setupRules(
        context: Context,
        blockDoT: Boolean = true,
        whitelistUids: Collection<Int> = emptyList()
    ): SetupResult {
        Timber.d("Setting up Shizuku iptables rules (blockDoT=$blockDoT, whitelistUids=$whitelistUids)")

        IptablesManager.savePrivateDnsModeIfNeeded(context) {
            exec("settings get global private_dns_mode", logErrors = false).output.trim()
        }

        // Always teardown first (idempotent, and clears rules left by either backend)
        teardownRules(context = null, restorePrivateDns = false)

        var sawBlocked = false
        for (backend in FIREWALL_BACKENDS) {
            when (tryBackend(backend, context, blockDoT, whitelistUids)) {
                BackendOutcome.SUCCESS -> {
                    activeBackend = backend
                    Timber.d("Shizuku rules active via ${backend.label}")
                    return SetupResult.SUCCESS
                }
                BackendOutcome.BLOCKED -> sawBlocked = true
                BackendOutcome.UNAVAILABLE -> Unit // try the next backend
                BackendOutcome.FAILED -> Unit // try the next backend
            }
            // Clean up any partial state before trying the next backend
            teardownBackend(backend, restoreMode = null)
        }

        activeBackend = null
        return if (sawBlocked) {
            Timber.e("All Shizuku firewall backends refused by device — shell iptables is blocked here")
            SetupResult.BLOCKED
        } else {
            SetupResult.FAILED
        }
    }

    /**
     * Remove all Hikari AdBlock rules and restore Private DNS. Tears down on
     * every backend, so it also cleans rules left by a previous process run
     * that used a different backend. Safe/idempotent.
     */
    fun teardownRules(context: Context? = null, restorePrivateDns: Boolean = true) {
        val restoreMode = if (restorePrivateDns) IptablesManager.consumeSavedPrivateDnsMode(context) else null
        for (backend in FIREWALL_BACKENDS) teardownBackend(backend, restoreMode)
        Timber.d("Shizuku iptables teardown done, restorePrivateDns=$restoreMode")
    }

    private fun teardownBackend(backend: FirewallBackend, restoreMode: String?) {
        for (cmd in backend.teardownCommands(restoreMode)) {
            if (exec(cmd, logErrors = false).timedOut) break
        }
    }

    /** Check if our iptables rules are currently active (via Shizuku). */
    fun isActive(): Boolean {
        val backend = activeBackend
        if (backend != null) return isActive(backend)
        return FIREWALL_BACKENDS.any { isActive(it) }
    }

    // ── Non-root Shizuku HTTP Proxy support ─────────────────────────────

    /**
     * Configure Android's system-wide HTTP proxy via Shizuku (`UID 2000` shell).
     * Works on all non-root Android devices without creating a VPN or showing
     * a VPN icon.
     */
    fun setHttpProxy(host: String = "127.0.0.1", port: Int): Boolean {
        val target = "$host:$port"
        val put = exec("settings put global http_proxy $target")
        if (!put.ok) {
            Timber.e("Failed to set global http_proxy=$target: ${put.output}")
            return false
        }
        return isHttpProxyActive(port, host)
    }

    /**
     * Clear Android's global HTTP proxy so traffic returns directly to normal.
     * Uses the standard `:0` + key-delete sequence so ConnectivityService
     * notifies apps immediately (`PROXY_CHANGE_ACTION`).
     */
    fun clearHttpProxy(): Boolean {
        val res = exec(
            "settings put global http_proxy :0; " +
                "settings delete global http_proxy; " +
                "settings delete global global_http_proxy_host; " +
                "settings delete global global_http_proxy_port",
            logErrors = false,
        )
        Timber.d("Cleared Shizuku global http_proxy (ok=${res.ok})")
        return res.ok
    }

    fun isHttpProxyActive(port: Int, host: String = "127.0.0.1"): Boolean {
        val expected = "$host:$port"
        val res = exec("settings get global http_proxy", logErrors = false)
        return res.ok && res.output.trim() == expected
    }

    /**
     * Read `Settings.Global.HTTP_PROXY` directly without spawning a Shizuku shell,
     * used to detect a leftover local proxy from an unclean process death.
     */
    fun isHttpProxyActiveLocal(
        context: Context,
        port: Int,
        host: String = "127.0.0.1",
    ): Boolean {
        if (port <= 0) return false
        return try {
            val current = Settings.Global.getString(
                context.contentResolver,
                Settings.Global.HTTP_PROXY
            )?.trim()
            current == "$host:$port"
        } catch (_: Exception) {
            isHttpProxyActive(port, host)
        }
    }

    fun isOurHttpProxyConfigured(context: Context): Boolean {
        return try {
            val current = Settings.Global.getString(
                context.contentResolver,
                Settings.Global.HTTP_PROXY
            )?.trim() ?: return false
            current.startsWith("127.0.0.1:") && current != "127.0.0.1:0"
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Configure Android Private DNS (DoT) via Shizuku so apps that bypass
     * `global http_proxy` (games, social apps, ad SDKs) still have ad and
     * tracker domains blocked system-wide without root or a VPN icon.
     */
    fun setPrivateDnsAdBlock(
        context: Context,
        specifier: String = DEFAULT_PRIVATE_DNS_ADBLOCK_HOST,
    ): Boolean {
        val cleanHost = sanitizeHostname(specifier).ifEmpty { DEFAULT_PRIVATE_DNS_ADBLOCK_HOST }
        IptablesManager.savePrivateDnsConfigIfNeeded(
            context = context,
            currentModeProvider = {
                exec("settings get global private_dns_mode", logErrors = false)
                    .output.trim().takeUnless { it == "null" }
            },
            currentSpecifierProvider = {
                exec("settings get global private_dns_specifier", logErrors = false)
                    .output.trim().takeUnless { it == "null" }
            },
        )
        val res = exec(
            "settings put global private_dns_specifier $cleanHost; " +
                "settings put global private_dns_mode hostname"
        )
        if (!res.ok) {
            Timber.e("Failed to set Private DNS DoT ($cleanHost): ${res.output}")
            return false
        }
        return isPrivateDnsAdBlockActive(cleanHost)
    }

    fun isPrivateDnsAdBlockActive(specifier: String = DEFAULT_PRIVATE_DNS_ADBLOCK_HOST): Boolean {
        val cleanHost = sanitizeHostname(specifier).ifEmpty { DEFAULT_PRIVATE_DNS_ADBLOCK_HOST }
        val mode = exec("settings get global private_dns_mode", logErrors = false).output.trim()
        val spec = exec("settings get global private_dns_specifier", logErrors = false).output.trim()
        return mode == "hostname" && spec.equals(cleanHost, ignoreCase = true)
    }

    fun isPrivateDnsAdBlockActiveLocal(
        context: Context,
        specifier: String = DEFAULT_PRIVATE_DNS_ADBLOCK_HOST,
    ): Boolean {
        val cleanHost = sanitizeHostname(specifier).ifEmpty { DEFAULT_PRIVATE_DNS_ADBLOCK_HOST }
        return try {
            val mode = Settings.Global.getString(
                context.contentResolver,
                "private_dns_mode"
            )?.trim()
            val spec = Settings.Global.getString(
                context.contentResolver,
                "private_dns_specifier"
            )?.trim()
            mode == "hostname" && spec.equals(cleanHost, ignoreCase = true)
        } catch (_: Exception) {
            isPrivateDnsAdBlockActive(cleanHost)
        }
    }

    fun restoreSavedPrivateDns(context: Context?) {
        if (context == null || !IptablesManager.hasSavedPrivateDnsRestore(context)) return
        val (savedMode, savedSpecifier) = IptablesManager.consumeSavedPrivateDnsConfig(context)
        val specCmd = if (savedSpecifier.isNotEmpty()) {
            "settings put global private_dns_specifier ${sanitizeHostname(savedSpecifier)}"
        } else {
            "settings delete global private_dns_specifier"
        }
        val modeCmd = if (savedMode.isNotEmpty()) {
            "settings put global private_dns_mode ${sanitizeMode(savedMode)}"
        } else {
            "settings delete global private_dns_mode"
        }
        val res = exec("$specCmd; $modeCmd", logErrors = false)
        Timber.d("Restored Private DNS via Shizuku (mode=$savedMode, spec=$savedSpecifier, ok=${res.ok})")
    }

    /**
     * Read `/proc/net/tcp` + `/proc/net/tcp6` via Shizuku shell to map loopback
     * client ports connected to [proxyPort] -> UID. Returns null if the ROM's
     * SELinux policy denies shell read access so callers can disable polling.
     */
    fun readLoopbackTcpPortUids(proxyPort: Int): Map<Int, Int>? {
        val res = exec("cat /proc/net/tcp /proc/net/tcp6 2>/dev/null", logErrors = false)
        if (!res.ok && res.output.isBlank()) return null
        return LoopbackTcpProcParser.parseClientPortUids(res.output, proxyPort)
    }

    private fun sanitizeHostname(host: String): String =
        host.trim().filter { it.isLetterOrDigit() || it == '.' || it == '-' }

    private fun sanitizeMode(mode: String): String =
        when (mode.trim().lowercase()) {
            "off", "opportunistic", "hostname" -> mode.trim().lowercase()
            else -> "opportunistic"
        }

    const val DEFAULT_PRIVATE_DNS_ADBLOCK_HOST = "dns.adguard-dns.com"
}
