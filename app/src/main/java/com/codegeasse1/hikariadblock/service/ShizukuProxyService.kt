package com.codegeasse1.hikariadblock.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.database.ContentObserver
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import androidx.work.OneTimeWorkRequestBuilder
import com.codegeasse1.hikariadblock.MainActivity
import com.codegeasse1.hikariadblock.R
import kotlinx.coroutines.flow.asStateFlow
import com.codegeasse1.hikariadblock.data.datastore.AppPreferences
import kotlinx.coroutines.flow.first
import com.codegeasse1.hikariadblock.data.repository.FilterListRepository
import com.codegeasse1.hikariadblock.data.dao.DnsLogDao
import com.codegeasse1.hikariadblock.data.dao.FirewallRuleDao
import com.codegeasse1.hikariadblock.data.dao.CustomDnsRuleDao
import com.codegeasse1.hikariadblock.data.dao.WhitelistDomainDao
import com.codegeasse1.hikariadblock.utils.AppNameResolver
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import com.codegeasse1.hikariadblock.utils.startOfDayMillis
import com.codegeasse1.hikariadblock.worker.ShizukuProxyResumeWorker
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import org.koin.java.KoinJavaComponent.getKoin
import timber.log.Timber

/**
 * Foreground service for Shizuku mode.
 * Uses Shizuku (shell/ADB privilege) to run iptables and redirect all DNS
 * traffic (port 53) to the local Go engine at 127.0.0.1:15353, instead of
 * using VpnService — so no root is required and the system never shows the
 * VPN status-bar icon.
 *
 * Lifecycle:
 * - onCreate: Initialize Go engine + Koin dependencies
 * - onStartCommand(ACTION_START): Apply iptables rules + start watchdog
 * - onStartCommand(ACTION_STOP): Teardown iptables + stop engine
 * - onDestroy / onTaskRemoved: Teardown iptables (failsafe)
 */
class ShizukuProxyService : Service() {

    companion object {
        private const val NOTIFICATION_ID = 11
        private const val CHANNEL_ID = "hikari_shizuku_proxy_channel"

        const val ACTION_START = "com.codegeasse1.hikariadblock.SHIZUKU_START"
        const val ACTION_STOP = "com.codegeasse1.hikariadblock.SHIZUKU_STOP"
        const val ACTION_RESTART = "com.codegeasse1.hikariadblock.SHIZUKU_RESTART"
        const val ACTION_PAUSE_1H = "com.codegeasse1.hikariadblock.SHIZUKU_PAUSE_1H"
        const val EXTRA_STARTED_FROM_BOOT = "extra_started_from_boot"

        /** Cap on the filter-loading phase. Slow/offline networks must never
         *  leave the UI stuck on "Connecting…" — we proceed with whatever
         *  loaded (or the cached set) once this elapses. */
        private const val FILTER_LOAD_TIMEOUT_MS = 90_000L

        /**
         * How long the service waits for a not-yet-visible Shizuku grant
         * before giving up. Covers a just-granted permission that hasn't
         * propagated yet, so the start doesn't fail spuriously.
         */
        private const val PERMISSION_WAIT_MS = 90_000L

        private val _state = kotlinx.coroutines.flow.MutableStateFlow(VpnState.STOPPED)
        val state: kotlinx.coroutines.flow.StateFlow<VpnState> = _state.asStateFlow()

        val isRunning: Boolean get() = _state.value == VpnState.RUNNING
        val isActiveOrStarting: Boolean
            get() = _state.value == VpnState.RUNNING ||
                _state.value == VpnState.STARTING ||
                _state.value == VpnState.RESTARTING

        @Volatile
        var startTimestamp: Long = 0L
            private set

        private val _iptablesBlocked = kotlinx.coroutines.flow.MutableStateFlow(false)

        /**
         * True when the device/ROM refuses shell-level netfilter access on every
         * backend, so Shizuku mode cannot work here. Surfaced to the UI as an
         * immediate, actionable error instead of an endless "Connecting…".
         * Cleared on a new start attempt, on stop, or when the user dismisses it.
         */
        val iptablesBlocked: kotlinx.coroutines.flow.StateFlow<Boolean> =
            _iptablesBlocked.asStateFlow()

        fun dismissIptablesBlocked() {
            _iptablesBlocked.value = false
        }

        /**
         * Flag shell-level netfilter as blocked from outside the service (e.g.
         * a pre-flight probe run by MainActivity/SettingsViewModel before the
         * service is ever started). The UI reacts to this exactly like the
         * in-service detection, so the user gets the clear error dialog and the
         * one-tap "Switch to Direct (VPN) mode" option instead of an endless
         * "Connecting…".
         */
        fun reportIptablesBlocked() {
            _iptablesBlocked.value = true
        }

        private val _isHttpProxyFallbackActive = kotlinx.coroutines.flow.MutableStateFlow(false)
        val isHttpProxyFallbackActive: kotlinx.coroutines.flow.StateFlow<Boolean> =
            _isHttpProxyFallbackActive.asStateFlow()

        private val _showPrivateDnsPrompt = kotlinx.coroutines.flow.MutableStateFlow(false)
        val showPrivateDnsPrompt: kotlinx.coroutines.flow.StateFlow<Boolean> =
            _showPrivateDnsPrompt.asStateFlow()

        fun dismissPrivateDnsPrompt() {
            _showPrivateDnsPrompt.value = false
        }

        fun start(context: Context): Boolean {
            val intent = Intent(context, ShizukuProxyService::class.java).apply {
                action = ACTION_START
            }
            return try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
                true
            } catch (e: Exception) {
                // On Android 12+ starting a foreground service from the
                // background throws ForegroundServiceStartNotAllowedException.
                // This happens when the Shizuku grant dialog moved our app to
                // the background before we tried to start. The caller keeps
                // ShizukuManager.pendingEnable set and retries on resume.
                Timber.e(e, "Could not start ShizukuProxyService (blocked from background?)")
                false
            }
        }

        fun stop(context: Context) {
            ShizukuManager.pendingEnable = false
            _iptablesBlocked.value = false
            val intent = Intent(context, ShizukuProxyService::class.java).apply {
                action = ACTION_STOP
            }
            context.startService(intent)
        }

        /**
         * Request a Shizuku restart to apply new settings/filter changes.
         * Only restarts if the service is currently running.
         */
        fun requestRestart(context: Context) {
            val s = _state.value
            if (s == VpnState.RUNNING || s == VpnState.RESTARTING || s == VpnState.STARTING) {
                val intent = Intent(context, ShizukuProxyService::class.java).apply {
                    action = ACTION_RESTART
                }
                context.startService(intent)
            }
        }
    }

    private enum class ShizukuBackendMode { NONE, NETFILTER, HTTP_PROXY }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var watchdogJob: Job? = null
    private var startWatchdogJob: Job? = null
    private var notificationUpdateJob: Job? = null
    private var startJob: Job? = null
    private var retryManager = VpnRetryManager(maxRetries = 10, maxDelayMs = 60000L)

    @Volatile
    private var todayBlockedCount: Int = 0
    private lateinit var appPrefs: AppPreferences
    private lateinit var filterRepo: FilterListRepository
    private lateinit var dnsLogDao: DnsLogDao
    private lateinit var firewallRuleDao: FirewallRuleDao
    private lateinit var whitelistDomainDao: WhitelistDomainDao
    private lateinit var customDnsRuleDao: CustomDnsRuleDao
    private lateinit var appNameResolver: AppNameResolver
    private lateinit var goTunnelAdapter: GoTunnelAdapter
    private val dnsFrontendProxy = LocalDnsFrontendProxy(listenPort = 15353, upstreamPort = 15354)
    private var httpProxyServer: ShizukuHttpProxyServer? = null

    @Volatile
    private var activeMode: ShizukuBackendMode = ShizukuBackendMode.NONE

    @Volatile
    private var httpProxyPort: Int = 0

    @Volatile
    private var firewallManager: FirewallManager? = null

    // Preserve the displayed uptime across internal restarts (#163) —
    // settings/filter changes restart the proxy but shouldn't reset uptime.
    @Volatile
    private var preserveUptimeOnRestart = false

    // UIDs of whitelisted apps, excluded from the iptables DNS redirect.
    // Kept as a field so the watchdog re-applies the same rules (#150).
    @Volatile
    private var whitelistedUids: List<Int> = emptyList()

    @Volatile
    private var whitelistedAppsSnapshot: Set<String> = emptySet()

    @Volatile
    private var safeSearchSnapshot: Boolean = false

    @Volatile
    private var isRecordDnsLogsEnabled = true

    @Volatile
    private var upstreamDnsSnapshot: String = "1.1.1.1"

    @Volatile
    private var fallbackDnsSnapshot: String = "8.8.8.8"

    @Volatile
    private var privateDnsAppliedInHttpMode: Boolean = false

    @Volatile
    private var procTcpSupported: Boolean = true
    private val procTcpPortUids = ConcurrentHashMap<Int, Int>()
    private val lastProcTcpReadMs = AtomicLong(0L)
    private val procTcpReadLock = Any()

    private val hybridEnforceLock = Any()
    private val lastHybridEnforceMs = AtomicLong(0L)

    @Volatile
    private var hybridSettingsObserver: ContentObserver? = null

    @Volatile
    private var hybridNetworkCallback: ConnectivityManager.NetworkCallback? = null

    @Volatile
    private var activeDefaultNetwork: Network? = null

    override fun onCreate() {
        super.onCreate()
        val koin = getKoin()
        appPrefs = koin.get()
        filterRepo = koin.get()
        dnsLogDao = koin.get()
        firewallRuleDao = koin.get()
        whitelistDomainDao = koin.get()
        customDnsRuleDao = koin.get()

        serviceScope.launch {
            appPrefs.recordDnsLogs.collect { enabled ->
                isRecordDnsLogsEnabled = enabled
            }
        }
        serviceScope.launch {
            appPrefs.safeSearchEnabled.collect { enabled ->
                safeSearchSnapshot = enabled
            }
        }

        appNameResolver = AppNameResolver(this)
        goTunnelAdapter = GoTunnelAdapter(
            context = this,
            filterRepo = filterRepo,
            dnsLogDao = dnsLogDao,
            scope = serviceScope,
            appNameResolver = appNameResolver,
            firewallManagerProvider = { firewallManager },
            recordLogProvider = { isRecordDnsLogsEnabled },
            clientPortTranslator = { port -> dnsFrontendProxy.resolveOriginalClientPort(port) },
        )
        httpProxyServer = ShizukuHttpProxyServer(
            context = this,
            filterRepo = filterRepo,
            dnsLogDao = dnsLogDao,
            scope = serviceScope,
            whitelistedAppsProvider = { whitelistedAppsSnapshot },
            firewallManagerProvider = { firewallManager },
            recordLogProvider = { isRecordDnsLogsEnabled },
            safeSearchProvider = { safeSearchSnapshot },
            upstreamDnsProvider = { upstreamDnsSnapshot },
            fallbackDnsProvider = { fallbackDnsSnapshot },
            procTcpUidProvider = { clientPort -> lookupClientUidViaShizuku(clientPort) },
        )
        observeLiveRuleChanges()
        Timber.d("ShizukuProxyService created")
    }

    /**
     * Live-refresh the active engine's in-memory rule structures when
     * whitelist/blacklist/custom-rule/firewall/app-whitelist/filter data
     * changes, so edits apply instantly in Shizuku mode too (no restart needed).
     */
    private fun observeLiveRuleChanges() {
        serviceScope.launch {
            whitelistDomainDao.getAll().drop(1).collectLatest { filterRepo.loadWhitelist() }
        }
        serviceScope.launch {
            customDnsRuleDao.getAllFlow().drop(1).collectLatest {
                filterRepo.loadCustomRules()
                if (activeMode == ShizukuBackendMode.HTTP_PROXY) {
                    httpProxyServer?.closeConnectionsForNewlyBlockedDomains()
                }
            }
        }
        serviceScope.launch {
            firewallRuleDao.getAll().drop(1).collectLatest {
                firewallManager?.loadRules()
                if (activeMode == ShizukuBackendMode.HTTP_PROXY) {
                    httpProxyServer?.closeConnectionsForFirewallChange()
                }
            }
        }
        serviceScope.launch {
            filterRepo.filterVersionFlow.drop(1).collectLatest {
                if (_state.value == VpnState.RUNNING) {
                    if (activeMode == ShizukuBackendMode.NETFILTER) {
                        goTunnelAdapter.updateTries()
                        goTunnelAdapter.updateCosmeticRules()
                    } else if (activeMode == ShizukuBackendMode.HTTP_PROXY) {
                        httpProxyServer?.closeConnectionsForNewlyBlockedDomains()
                    }
                }
            }
        }
        serviceScope.launch {
            appPrefs.firewallEnabled.drop(1).collectLatest { enabled ->
                if (enabled && _state.value == VpnState.RUNNING) {
                    if (firewallManager == null) {
                        val fw = FirewallManager(this@ShizukuProxyService, firewallRuleDao)
                        fw.loadRules()
                        firewallManager = fw
                    }
                    if (activeMode == ShizukuBackendMode.HTTP_PROXY) {
                        httpProxyServer?.closeConnectionsForFirewallChange()
                    }
                } else if (!enabled) {
                    firewallManager = null
                }
            }
        }
        // App whitelist changes apply immediately:
        // - In HTTP proxy mode: just swap the in-memory set (0ms).
        // - In Netfilter mode: swap ONLY the iptables UID rules without restarting Go.
        serviceScope.launch {
            appPrefs.whitelistedApps.drop(1).collectLatest { apps ->
                whitelistedAppsSnapshot = apps
                delay(200)
                if (_state.value == VpnState.RUNNING) {
                    if (activeMode == ShizukuBackendMode.NETFILTER) {
                        val newUids = apps.mapNotNull { pkg ->
                            try {
                                packageManager.getApplicationInfo(pkg, 0).uid
                            } catch (_: Exception) {
                                null
                            }
                        }.distinct()
                        whitelistedUids = newUids
                        ShizukuManager.setupRules(this@ShizukuProxyService, whitelistUids = newUids)
                    } else if (activeMode == ShizukuBackendMode.HTTP_PROXY) {
                        httpProxyServer?.closeConnectionsForNewlyBlockedDomains()
                        httpProxyServer?.closeConnectionsForFirewallChange()
                    }
                }
            }
        }
        serviceScope.launch {
            appPrefs.shizukuPrivateDnsAdBlock
                .distinctUntilChanged()
                .drop(1)
                .collectLatest { enabled ->
                    applyPrivateDnsRuntime(enabled)
                }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val startedFromBoot = intent?.getBooleanExtra(EXTRA_STARTED_FROM_BOOT, false) ?: false

        when (intent?.action) {
            ACTION_STOP -> {
                stopProxy()
                return START_NOT_STICKY
            }
            ACTION_PAUSE_1H -> {
                pauseProxy()
                return START_NOT_STICKY
            }
            ACTION_RESTART -> {
                restartProxy()
                return START_STICKY
            }
            else -> {
                startProxy(startedFromBoot)
                return START_STICKY
            }
        }
    }

    private fun startProxy(startedFromBoot: Boolean = false) {
        if (_state.value == VpnState.RUNNING || _state.value == VpnState.STARTING) {
            Timber.d("ShizukuProxyService already running/starting")
            return
        }
        
        // Fresh attempt — clear any stale "iptables blocked" error so the
        // dialog can surface again if this attempt also hits it.
        _iptablesBlocked.value = false

        _state.value = VpnState.STARTING

        createNotificationChannel()
        startForeground(NOTIFICATION_ID, buildNotification())

        // On boot the su daemon (Magisk/KernelSU) can take well over the
        // normal retry window to come up — allow a much longer budget.
        retryManager = VpnRetryManager(
            maxRetries = if (startedFromBoot) 30 else 10,
            maxDelayMs = 60000L
        )

        // Hard safety net so the UI can never sit on "Connecting…" forever.
        startStartWatchdog(startedFromBoot)

        startJob?.cancel()
        startJob = serviceScope.launch {
            try {
                // 1. Load filters (same as VPN mode). Bounded so a slow or
                // offline network can't leave us stuck in STARTING forever.
                val filterLoadOk = withTimeoutOrNull(FILTER_LOAD_TIMEOUT_MS) {
                    filterRepo.loadWhitelist()
                    filterRepo.loadCustomRules()
                    filterRepo.setYoutubeAdBlocking(appPrefs.youtubeAdBlockEnabled.first())
                    if (filterRepo.domainCount == 0) {
                        filterRepo.seedDefaultsIfNeeded()
                    } else {
                        serviceScope.launch { filterRepo.fetchAndSyncRemoteFilterLists() }
                    }
                    val result = filterRepo.loadAllEnabledFilters()
                    Timber.d("Filters loaded for Shizuku mode: ${result.getOrDefault(0)} domains")
                    true
                }
                if (filterLoadOk == null) {
                    Timber.w("Filter loading exceeded ${FILTER_LOAD_TIMEOUT_MS}ms — continuing with cached filters")
                }

                if (_state.value != VpnState.STARTING) return@launch

                // 2. Setup engine parameters
                val protocol = appPrefs.dnsProtocol.first().name
                val primary = appPrefs.upstreamDns.first()
                val fallback = appPrefs.fallbackDns.first()
                val dohUrl = appPrefs.dohUrl.first()
                val safeSearch = appPrefs.safeSearchEnabled.first()
                safeSearchSnapshot = safeSearch
                upstreamDnsSnapshot = cleanResolverIp(primary, defaultIp = "1.1.1.1")
                fallbackDnsSnapshot = cleanResolverIp(fallback, defaultIp = "8.8.8.8")
                DirectDnsResolver.clearCache()
                val youtubeSafe = appPrefs.youtubeRestrictedMode.first()
                val responseType = appPrefs.dnsResponseType.first()

                goTunnelAdapter.configureDns(protocol, primary, fallback, dohUrl)
                goTunnelAdapter.configureSafeSearch(safeSearch, youtubeSafe)
                goTunnelAdapter.setBlockResponseType(responseType)

                // Load firewall rules if enabled
                val firewallEnabled = appPrefs.firewallEnabled.first()
                if (firewallEnabled) {
                    val fwManager = FirewallManager(this@ShizukuProxyService, firewallRuleDao)
                    fwManager.loadRules()
                    firewallManager = fwManager
                    Timber.d("Firewall enabled for Shizuku, rules loaded")
                } else {
                    firewallManager = null
                }

                val appsSnapshot = appPrefs.getWhitelistedAppsSnapshot()
                whitelistedAppsSnapshot = appsSnapshot
                whitelistedUids = appsSnapshot.mapNotNull { pkg ->
                    try {
                        packageManager.getApplicationInfo(pkg, 0).uid
                    } catch (e: Exception) {
                        Timber.w("Whitelisted app not found, skipping: $pkg")
                        null
                    }
                }.distinct()

                // 3. Wait for Shizuku permission if grant dialog is open
                if (ShizukuManager.isBinderAlive() && !ShizukuManager.hasPermission()) {
                    Timber.d("Waiting up to ${PERMISSION_WAIT_MS}ms for Shizuku permission grant")
                    ShizukuManager.waitForPermissionGrant(PERMISSION_WAIT_MS)
                }

                var proxyStarted = false
                var allBackendsBlocked = false
                while (!proxyStarted && !allBackendsBlocked && _state.value == VpnState.STARTING && retryManager.shouldRetry()) {
                    if (!ShizukuManager.isBinderAlive()) {
                        Timber.w("Shizuku binder not alive yet")
                    } else if (!ShizukuManager.hasPermission()) {
                        Timber.w("Shizuku permission not granted")
                    } else {
                        ShizukuManager.waitForBinder()

                        // Prefer netfilter (iptables/nft) if Shizuku has root/Sui privilege;
                        // on standard non-root ADB Shizuku, automatically fall back to
                        // local HTTP/HTTPS proxy via `settings put global http_proxy`
                        // (no root, no VPN icon, works in background).
                        val canUseNetfilter = !ShizukuManager.probeNetfilterBlocked()
                        if (canUseNetfilter) {
                            val engineStarted = goTunnelAdapter.startStandalone(port = 15354)
                            val frontendStarted = engineStarted && dnsFrontendProxy.start()
                            if (frontendStarted) {
                                when (ShizukuManager.setupRules(this@ShizukuProxyService, whitelistUids = whitelistedUids)) {
                                    ShizukuManager.SetupResult.SUCCESS -> {
                                        activeMode = ShizukuBackendMode.NETFILTER
                                        proxyStarted = true
                                    }
                                    ShizukuManager.SetupResult.BLOCKED,
                                    ShizukuManager.SetupResult.FAILED -> {
                                        dnsFrontendProxy.stop()
                                        goTunnelAdapter.stop()
                                    }
                                }
                            } else if (engineStarted) {
                                goTunnelAdapter.stop()
                            }
                        }

                        if (!proxyStarted) {
                            filterRepo.activateProxyMatchers()
                            procTcpSupported = true
                            procTcpPortUids.clear()
                            lastProcTcpReadMs.set(0L)
                            val port = httpProxyServer?.start(ShizukuHttpProxyServer.DEFAULT_PORT) ?: 0
                            if (port > 0 && ShizukuManager.setHttpProxy("127.0.0.1", port)) {
                                httpProxyPort = port
                                activeMode = ShizukuBackendMode.HTTP_PROXY
                                val usePrivateDns = appPrefs.shizukuPrivateDnsAdBlock.first()
                                privateDnsAppliedInHttpMode = if (usePrivateDns) {
                                    ShizukuManager.setPrivateDnsAdBlock(this@ShizukuProxyService)
                                } else {
                                    false
                                }
                                proxyStarted = true
                                Timber.d(
                                    "Shizuku non-root hybrid protection active on 127.0.0.1:$port " +
                                        "(privateDnsAdBlock=$privateDnsAppliedInHttpMode)"
                                )
                            } else {
                                httpProxyServer?.stop()
                                filterRepo.releaseProxyMatchers()
                                if (canUseNetfilter.not()) {
                                    // Netfilter blocked AND settings put global http_proxy failed
                                    allBackendsBlocked = true
                                }
                            }
                        }
                    }

                    if (!proxyStarted && !allBackendsBlocked && _state.value == VpnState.STARTING && retryManager.shouldRetry()) {
                        Timber.w("Shizuku establishment failed, retrying... (${retryManager.getRetryCount()}/${retryManager.getMaxRetries()})")
                        retryManager.waitForRetry()
                    }
                }

                if (_state.value != VpnState.STARTING) {
                    teardownActiveBackend()
                    return@launch
                }

                if (allBackendsBlocked) {
                    Timber.e("Shizuku mode unavailable: device blocks both netfilter and global proxy")
                    stopProxy()
                    showIptablesBlockedNotification()
                    _iptablesBlocked.value = true
                    return@launch
                }

                if (!proxyStarted) {
                    Timber.e("Failed to start Shizuku after ${retryManager.getMaxRetries()} attempts")
                    stopProxy()
                    showStartFailedNotification()
                    return@launch
                }

                retryManager.reset()

                startWatchdogJob?.cancel()
                _state.value = VpnState.RUNNING
                val isHttpFallback = activeMode == ShizukuBackendMode.HTTP_PROXY
                _isHttpProxyFallbackActive.value = isHttpFallback
                if (isHttpFallback && !appPrefs.shizukuPrivateDnsPrompted.first()) {
                    _showPrivateDnsPrompt.value = true
                }
                appPrefs.setVpnEnabled(true)
                ShizukuManager.pendingEnable = false
                if (!preserveUptimeOnRestart || startTimestamp == 0L) {
                    startTimestamp = System.currentTimeMillis()
                }
                preserveUptimeOnRestart = false
                Timber.d("Shizuku mode active (backend=$activeMode)")

                updateNotification()
                startNotificationUpdates()
                com.codegeasse1.hikariadblock.widget.AdBlockWidgetProvider.sendUpdateBroadcast(this@ShizukuProxyService)

                // 4. Start watchdog & real-time hybrid self-healing guards
                if (activeMode == ShizukuBackendMode.HTTP_PROXY) {
                    registerHybridGuards()
                }
                startWatchdog()
            } catch (e: CancellationException) {
                // Service/scope shutting down — let cancellation propagate.
                throw e
            } catch (e: Exception) {
                Timber.e(e, "Failed to start Shizuku mode")
                if (_state.value != VpnState.STOPPING && _state.value != VpnState.STOPPED) {
                    stopProxy()
                    showStartFailedNotification()
                }
            }
        }
    }

    private fun teardownActiveBackend(restorePrivateDns: Boolean = true) {
        _isHttpProxyFallbackActive.value = false
        _showPrivateDnsPrompt.value = false
        unregisterHybridGuards()
        DirectDnsResolver.clearCache()
        when (activeMode) {
            ShizukuBackendMode.HTTP_PROXY -> {
                ShizukuManager.clearHttpProxy()
                if (restorePrivateDns) {
                    ShizukuManager.restoreSavedPrivateDns(this@ShizukuProxyService)
                    privateDnsAppliedInHttpMode = false
                }
                httpProxyServer?.stop()
                filterRepo.releaseProxyMatchers()
                procTcpPortUids.clear()
                httpProxyPort = 0
            }
            ShizukuBackendMode.NETFILTER -> {
                ShizukuManager.teardownRules(this@ShizukuProxyService, restorePrivateDns = restorePrivateDns)
                dnsFrontendProxy.stop()
                goTunnelAdapter.stop()
            }
            ShizukuBackendMode.NONE -> {
                if (ShizukuManager.isOurHttpProxyConfigured(this@ShizukuProxyService)) {
                    ShizukuManager.clearHttpProxy()
                }
                if (restorePrivateDns && IptablesManager.hasSavedPrivateDnsRestore(this@ShizukuProxyService)) {
                    ShizukuManager.restoreSavedPrivateDns(this@ShizukuProxyService)
                    privateDnsAppliedInHttpMode = false
                }
                httpProxyServer?.stop()
                filterRepo.releaseProxyMatchers()
                procTcpPortUids.clear()
                dnsFrontendProxy.stop()
                goTunnelAdapter.stop()
            }
        }
        activeMode = ShizukuBackendMode.NONE
    }

    private fun stopProxy(showPausedNotification: Boolean = false) {
        if (_state.value == VpnState.STOPPING) return
        Timber.d("Stopping Shizuku mode (activeMode=$activeMode)")
        _state.value = VpnState.STOPPING
        startJob?.cancel()
        watchdogJob?.cancel()
        startWatchdogJob?.cancel()
        stopNotificationUpdates()
        appNameResolver.stopSnapshotter()

        serviceScope.launch(Dispatchers.IO + NonCancellable) {
            appPrefs.setVpnEnabled(false)
            teardownActiveBackend(restorePrivateDns = true)

            withContext(Dispatchers.Main) {
                if (_state.value != VpnState.STOPPING) return@withContext
                _state.value = VpnState.STOPPED
                startTimestamp = 0L
                if (showPausedNotification) {
                    stopForeground(STOP_FOREGROUND_DETACH)
                    showPausedNotification()
                } else {
                    stopForeground(STOP_FOREGROUND_REMOVE)
                }
                com.codegeasse1.hikariadblock.widget.AdBlockWidgetProvider.sendUpdateBroadcast(this@ShizukuProxyService)
                stopSelf()
            }
        }
    }

    private fun pauseProxy() {
        Timber.d("Pausing Shizuku for 1 hour")

        // Schedule resume after 1 hour
        val resumeWork = OneTimeWorkRequestBuilder<ShizukuProxyResumeWorker>()
            .setInitialDelay(1, java.util.concurrent.TimeUnit.HOURS)
            .build()
        androidx.work.WorkManager.getInstance(this).enqueueUniqueWork(
            ShizukuProxyResumeWorker.WORK_NAME,
            androidx.work.ExistingWorkPolicy.REPLACE,
            resumeWork
        )

        // Stop proxy and show paused notification
        stopProxy(showPausedNotification = true)
    }

    /**
     * Restart the Shizuku service to apply new settings/filter changes
     * without requiring the user to manually stop and start.
     */
    private fun restartProxy() {
        if (_state.value == VpnState.RESTARTING) return
        val s = _state.value
        if (s != VpnState.RUNNING && s != VpnState.STARTING) return

        _state.value = VpnState.RESTARTING
        Timber.d("Restarting Shizuku to apply new settings")

        startJob?.cancel()
        watchdogJob?.cancel()
        stopNotificationUpdates()
        appNameResolver.stopSnapshotter()

        serviceScope.launch(Dispatchers.IO) {
            teardownActiveBackend(restorePrivateDns = false)

            // Brief delay to let resources clean up
            delay(200L)

            // Restart
            preserveUptimeOnRestart = true
            _state.value = VpnState.STOPPED
            startProxy()
        }
    }

    /**
     * Hard safety net for the start sequence. If it fails to reach RUNNING
     * (or STOPPED) within the budget — e.g. a shell subsystem wedges in a
     * way the per-command timeouts don't catch — force the state back to
     * STOPPED and surface the start-failed notification. Without this, a
     * failed start could leave the Home screen showing "Connecting…" forever.
     */
    private fun startStartWatchdog(startedFromBoot: Boolean) {
        startWatchdogJob?.cancel()
        val budgetMs = if (startedFromBoot) 10 * 60_000L else 4 * 60_000L
        startWatchdogJob = serviceScope.launch {
            delay(budgetMs)
            if (_state.value == VpnState.STARTING) {
                Timber.e("Start watchdog tripped after ${budgetMs}ms — forcing STOPPED")
                startJob?.cancel()
                teardownActiveBackend(restorePrivateDns = true)
                _state.value = VpnState.STOPPED
                startTimestamp = 0L
                stopForeground(STOP_FOREGROUND_DETACH)
                showStartFailedNotification()
                stopSelf()
            }
        }
    }

    /**
     * Watchdog monitors Go engine health every 10 seconds.
     * If the engine is dead, teardown iptables to prevent internet loss.
     */
    private fun startWatchdog() {
        watchdogJob?.cancel()
        watchdogJob = serviceScope.launch {
            while (isActive && _state.value == VpnState.RUNNING) {
                delay(5_000)
                if (_state.value != VpnState.RUNNING) break
                try {
                    when (activeMode) {
                        ShizukuBackendMode.NETFILTER -> {
                            if (!ShizukuManager.isActive()) {
                                Timber.w("iptables rules disappeared — re-applying")
                                ShizukuManager.setupRules(this@ShizukuProxyService, whitelistUids = whitelistedUids)
                            }
                        }
                        ShizukuBackendMode.HTTP_PROXY -> enforceHybridSettingsIfNeeded(force = true)
                        ShizukuBackendMode.NONE -> Unit
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (t: Throwable) {
                    Timber.w(t, "Shizuku watchdog check error")
                }
            }
        }
    }

    private fun enforceHybridSettingsIfNeeded(force: Boolean = false) {
        if (_state.value != VpnState.RUNNING || activeMode != ShizukuBackendMode.HTTP_PROXY) return
        val now = System.currentTimeMillis()
        if (!force && now - lastHybridEnforceMs.get() < 400L) return

        synchronized(hybridEnforceLock) {
            if (_state.value != VpnState.RUNNING || activeMode != ShizukuBackendMode.HTTP_PROXY) return
            lastHybridEnforceMs.set(System.currentTimeMillis())

            val srv = httpProxyServer
            val proxyNeedsApply = if (srv == null || !srv.isAlive()) {
                val newPort = srv?.start(ShizukuHttpProxyServer.DEFAULT_PORT) ?: 0
                if (newPort > 0) {
                    httpProxyPort = newPort
                    true
                } else {
                    false
                }
            } else {
                httpProxyPort > 0 && !ShizukuManager.isHttpProxyActiveLocal(this, httpProxyPort)
            }

            val dnsNeedsApply = privateDnsAppliedInHttpMode &&
                !isDefaultNetworkCaptivePortal() &&
                !ShizukuManager.isPrivateDnsAdBlockActiveLocal(this)

            if (!proxyNeedsApply && !dnsNeedsApply) return

            if (!ShizukuManager.isBinderAlive()) {
                ShizukuManager.waitForBinder(1_000L)
            }
            if (!ShizukuManager.isBinderAlive() || !ShizukuManager.hasPermission()) {
                Timber.w("Shizuku binder unavailable while repairing hybrid protection")
                return
            }

            if (proxyNeedsApply && httpProxyPort > 0) {
                Timber.w("global http_proxy disappeared — re-applying :$httpProxyPort")
                ShizukuManager.setHttpProxy("127.0.0.1", httpProxyPort)
            }
            if (dnsNeedsApply) {
                Timber.w("Private DNS AdBlock disappeared — re-applying")
                ShizukuManager.setPrivateDnsAdBlock(this@ShizukuProxyService)
            }
        }
    }

    private fun registerHybridGuards() {
        unregisterHybridGuards()

        try {
            val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
                override fun onChange(selfChange: Boolean, uri: Uri?) {
                    if (_state.value != VpnState.RUNNING || activeMode != ShizukuBackendMode.HTTP_PROXY) return
                    serviceScope.launch(Dispatchers.IO) {
                        enforceHybridSettingsIfNeeded(force = false)
                    }
                }
            }
            val cr = contentResolver
            listOf(
                Settings.Global.getUriFor(Settings.Global.HTTP_PROXY),
                Settings.Global.getUriFor("private_dns_mode"),
                Settings.Global.getUriFor("private_dns_specifier"),
            ).filterNotNull().forEach { uri ->
                cr.registerContentObserver(uri, false, observer)
            }
            hybridSettingsObserver = observer
        } catch (e: Exception) {
            Timber.w(e, "Failed to register Shizuku settings observer")
        }

        try {
            val cm = getSystemService(ConnectivityManager::class.java)
            if (cm != null) {
                activeDefaultNetwork = cm.activeNetwork
                val cb = object : ConnectivityManager.NetworkCallback() {
                    override fun onAvailable(network: Network) {
                        val previous = activeDefaultNetwork
                        activeDefaultNetwork = network
                        DirectDnsResolver.clearCache()
                        if (previous != null && previous != network) {
                            httpProxyServer?.closeAllActiveSessions()
                        }
                        if (_state.value == VpnState.RUNNING && activeMode == ShizukuBackendMode.HTTP_PROXY) {
                            serviceScope.launch(Dispatchers.IO) {
                                delay(250L)
                                enforceHybridSettingsIfNeeded(force = true)
                            }
                        }
                    }

                    override fun onCapabilitiesChanged(
                        network: Network,
                        networkCapabilities: NetworkCapabilities
                    ) {
                        if (network == activeDefaultNetwork &&
                            networkCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) &&
                            _state.value == VpnState.RUNNING &&
                            activeMode == ShizukuBackendMode.HTTP_PROXY
                        ) {
                            serviceScope.launch(Dispatchers.IO) {
                                enforceHybridSettingsIfNeeded(force = false)
                            }
                        }
                    }

                    override fun onLost(network: Network) {
                        DirectDnsResolver.clearCache()
                        if (activeDefaultNetwork == network) {
                            activeDefaultNetwork = null
                            httpProxyServer?.closeAllActiveSessions()
                        }
                    }
                }
                cm.registerDefaultNetworkCallback(cb)
                hybridNetworkCallback = cb
            }
        } catch (e: Exception) {
            Timber.w(e, "Failed to register Shizuku network callback")
        }
    }

    private fun applyPrivateDnsRuntime(enabled: Boolean) {
        synchronized(hybridEnforceLock) {
            if (_state.value != VpnState.RUNNING || activeMode != ShizukuBackendMode.HTTP_PROXY) {
                return
            }
            if (!ShizukuManager.isBinderAlive()) {
                ShizukuManager.waitForBinder(1_000L)
            }
            if (!ShizukuManager.isBinderAlive() || !ShizukuManager.hasPermission()) {
                Timber.w("Shizuku binder unavailable while toggling Private DNS ($enabled)")
                return
            }
            if (enabled) {
                privateDnsAppliedInHttpMode = ShizukuManager.setPrivateDnsAdBlock(this@ShizukuProxyService)
                Timber.d("Instantly enabled Private DNS AdBlock (applied=$privateDnsAppliedInHttpMode)")
            } else {
                // Clear guard flag BEFORE restoring so ContentObserver / watchdog cannot re-apply it.
                privateDnsAppliedInHttpMode = false
                ShizukuManager.restoreSavedPrivateDns(this@ShizukuProxyService)
                DirectDnsResolver.clearCache()
                Timber.d("Instantly disabled Private DNS AdBlock")
            }
        }
    }

    private fun isDefaultNetworkCaptivePortal(): Boolean = try {
        val cm = getSystemService(ConnectivityManager::class.java)
        val active = cm?.activeNetwork
        val caps = if (active != null) cm.getNetworkCapabilities(active) else null
        caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL) == true
    } catch (_: Exception) {
        false
    }

    private fun unregisterHybridGuards() {
        hybridSettingsObserver?.let { obs ->
            try {
                contentResolver.unregisterContentObserver(obs)
            } catch (_: Exception) {}
        }
        hybridSettingsObserver = null

        hybridNetworkCallback?.let { cb ->
            try {
                getSystemService(ConnectivityManager::class.java)?.unregisterNetworkCallback(cb)
            } catch (_: Exception) {}
        }
        hybridNetworkCallback = null
        activeDefaultNetwork = null
    }

    private fun lookupClientUidViaShizuku(clientPort: Int): Int {
        if (clientPort <= 0) return -1
        procTcpPortUids[clientPort]?.let { return it }
        if (!procTcpSupported || httpProxyPort <= 0) return -1
        synchronized(procTcpReadLock) {
            procTcpPortUids[clientPort]?.let { return it }
            val now = System.currentTimeMillis()
            if (now - lastProcTcpReadMs.get() < 50L) return -1
            lastProcTcpReadMs.set(now)
            val parsed = ShizukuManager.readLoopbackTcpPortUids(httpProxyPort)
            if (parsed == null) {
                procTcpSupported = false
                return -1
            }
            if (procTcpPortUids.size > 2048) procTcpPortUids.clear()
            procTcpPortUids.putAll(parsed)
            return procTcpPortUids[clientPort] ?: -1
        }
    }

    private fun cleanResolverIp(candidate: String, defaultIp: String): String {
        val trimmed = candidate.trim()
        // For proxy-allowed domains (especially Hikari-whitelisted ones), use a
        // non-filtering resolver if upstream is an AdGuard filtering DNS IP so
        // Hikari's local whitelist/rules stay authoritative.
        val adguardFilteringIps = setOf("94.140.14.14", "94.140.15.15", "94.140.14.15", "94.140.15.16")
        return if (trimmed.isNotEmpty() && trimmed !in adguardFilteringIps) trimmed else defaultIp
    }

    override fun onDestroy() {
        Timber.d("ShizukuProxyService onDestroy")
        val neededTeardown = _state.value != VpnState.STOPPED
        _state.value = VpnState.STOPPED
        _isHttpProxyFallbackActive.value = false
        _showPrivateDnsPrompt.value = false
        startTimestamp = 0L
        startJob?.cancel()
        watchdogJob?.cancel()
        startWatchdogJob?.cancel()
        stopNotificationUpdates()
        if (::appNameResolver.isInitialized) appNameResolver.stopSnapshotter()
        if (neededTeardown) {
            teardownActiveBackend(restorePrivateDns = true)
        } else {
            unregisterHybridGuards()
            httpProxyServer?.stop()
            dnsFrontendProxy.stop()
        }
        serviceScope.cancel()
        super.onDestroy()
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // Keep the foreground Shizuku service alive when the user swipes the
        // Activity card away from Recents (tearing down here used to silently
        // disable adblocking and logging while the UI still showed "Protected").
        Timber.d("ShizukuProxyService onTaskRemoved — keeping protection active in background")
        if (_state.value == VpnState.RUNNING && activeMode == ShizukuBackendMode.HTTP_PROXY) {
            serviceScope.launch(Dispatchers.IO) {
                delay(500L)
                enforceHybridSettingsIfNeeded(force = true)
            }
        }
        super.onTaskRemoved(rootIntent)
    }

    override fun onBind(intent: Intent?): IBinder? = null

    // ── Notification ───────────────────────────────────────────────

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Shizuku Mode",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Shows when Shizuku ad blocker is active"
                setShowBadge(false)
            }
            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(): Notification {
        val pendingIntent = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        
        val stopIntent = Intent(this, ShizukuProxyService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPendingIntent = PendingIntent.getService(
            this, 1, stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val pauseIntent = Intent(this, ShizukuProxyService::class.java).apply {
            action = ACTION_PAUSE_1H
        }
        val pausePendingIntent = PendingIntent.getService(
            this, 2, pauseIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }

        val text = if (isRunning) {
            val uptimeStr = formatUptime(System.currentTimeMillis() - startTimestamp)
            getString(R.string.vpn_notification_stats_today, todayBlockedCount, uptimeStr)
        } else {
            getString(R.string.shizuku_proxy_notification_text)
        }

        return builder
            .setContentTitle(getString(R.string.vpn_notification_title))
            .setContentText(text)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentIntent(pendingIntent)
            .addAction(
                Notification.Action.Builder(
                    null, getString(R.string.vpn_notification_action_pause), pausePendingIntent
                ).build()
            )
            .addAction(
                Notification.Action.Builder(
                    null, getString(R.string.vpn_notification_action_stop), stopPendingIntent
                ).build()
            )
            .setOngoing(true)
            .build()
    }
    
    private fun showPausedNotification() {
        createNotificationChannel()

        val intent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            this, 0, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val startIntent = Intent(this, ShizukuProxyService::class.java).apply {
            action = ACTION_START
        }
        val startPendingIntent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            PendingIntent.getForegroundService(
                this, 3, startIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        } else {
            PendingIntent.getService(
                this, 3, startIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        }

        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }

        val notification = builder
            .setContentTitle(getString(R.string.vpn_paused_title))
            .setContentText(getString(R.string.vpn_paused_text))
            .setSmallIcon(R.drawable.ic_shield_off)
            .setOngoing(false)
            .setContentIntent(pendingIntent)
            .addAction(
                Notification.Action.Builder(
                    null, getString(R.string.vpn_stopped_action_enable), startPendingIntent
                ).build()
            )
            .build()

        val notificationManager = getSystemService(NotificationManager::class.java)
        notificationManager.notify(NOTIFICATION_ID, notification)
    }
    
    private fun showStartFailedNotification() {
        createNotificationChannel()

        val intent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            this, 0, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val retryIntent = Intent(this, ShizukuProxyService::class.java).apply {
            action = ACTION_START
        }
        val retryPendingIntent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            PendingIntent.getForegroundService(
                this, 4, retryIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        } else {
            PendingIntent.getService(
                this, 4, retryIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        }

        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }

        val notification = builder
            .setContentTitle(getString(R.string.shizuku_start_failed_title))
            .setContentText(getString(R.string.shizuku_start_failed_text))
            .setStyle(Notification.BigTextStyle().bigText(getString(R.string.shizuku_start_failed_text)))
            .setSmallIcon(R.drawable.ic_shield_off)
            .setOngoing(false)
            .setContentIntent(pendingIntent)
            .addAction(
                Notification.Action.Builder(
                    null, getString(R.string.vpn_stopped_action_enable), retryPendingIntent
                ).build()
            )
            .build()

        val notificationManager = getSystemService(NotificationManager::class.java)
        notificationManager.notify(NOTIFICATION_ID, notification)
    }

    /**
     * Shown when the device/ROM refuses shell-level netfilter access on every
     * backend. Unlike the generic start-failed notification, this tells the
     * user the exact cause and the two ways out (root backend / Direct mode).
     */
    private fun showIptablesBlockedNotification() {
        createNotificationChannel()

        val intent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            this, 0, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }

        val notification = builder
            .setContentTitle(getString(R.string.shizuku_iptables_blocked_title))
            .setContentText(getString(R.string.shizuku_iptables_blocked_text))
            .setStyle(Notification.BigTextStyle().bigText(getString(R.string.shizuku_iptables_blocked_text)))
            .setSmallIcon(R.drawable.ic_shield_off)
            .setOngoing(false)
            .setContentIntent(pendingIntent)
            .build()

        val notificationManager = getSystemService(NotificationManager::class.java)
        notificationManager.notify(NOTIFICATION_ID, notification)
    }

    private fun startNotificationUpdates() {
        notificationUpdateJob?.cancel()

        notificationUpdateJob = serviceScope.launch {
            val powerManager = getSystemService(Context.POWER_SERVICE) as android.os.PowerManager
            while (isActive && isRunning) {
                try {
                    todayBlockedCount = dnsLogDao.getBlockedCountSinceSync(startOfDayMillis())
                    delay(30_000L)
                    if (isRunning && powerManager.isInteractive) {
                        updateNotification()
                    }
                } catch (e: Exception) {
                    Timber.e(e, "Error updating notification in ShizukuProxyService")
                    break
                }
            }
        }
    }

    private fun stopNotificationUpdates() {
        notificationUpdateJob?.cancel()
        notificationUpdateJob = null
    }

    private fun updateNotification() {
        val notification = buildNotification()
        val notificationManager = getSystemService(NotificationManager::class.java)
        notificationManager.notify(NOTIFICATION_ID, notification)
    }

    private fun formatUptime(millis: Long): String {
        val totalSeconds = millis / 1000
        val hours = totalSeconds / 3600
        val minutes = (totalSeconds % 3600) / 60
        val seconds = totalSeconds % 60
        return if (hours > 0) {
            String.format(Locale.getDefault(), "%d:%02d:%02d", hours, minutes, seconds)
        } else {
            String.format(Locale.getDefault(), "%d:%02d", minutes, seconds)
        }
    }
}

