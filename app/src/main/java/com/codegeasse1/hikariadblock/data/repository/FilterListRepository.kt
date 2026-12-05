package com.codegeasse1.hikariadblock.data.repository

import android.content.Context
import com.codegeasse1.hikariadblock.data.dao.CustomDnsRuleDao
import com.codegeasse1.hikariadblock.data.dao.FilterListDao
import com.codegeasse1.hikariadblock.data.dao.WhitelistDomainDao
import com.codegeasse1.hikariadblock.data.entities.FilterList
import com.codegeasse1.hikariadblock.data.remote.FilterDownloadManager
import com.codegeasse1.hikariadblock.service.GoTunnelAdapter
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsChannel
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

class FilterListRepository(
    private val context: Context,
    private val filterListDao: FilterListDao,
    private val whitelistDomainDao: WhitelistDomainDao,
    private val customDnsRuleDao: CustomDnsRuleDao,
    private val client: HttpClient,
    private val downloadManager: FilterDownloadManager
) {

    companion object {
        private const val CACHE_DIR = "filter_cache"
        const val BLOCK_REASON_CUSTOM_RULE = "CUSTOM_RULE"
        const val BLOCK_REASON_FILTER_LIST = "FILTER_LIST"
        const val BLOCK_REASON_SECURITY = "SECURITY"
        const val BLOCK_REASON_FIREWALL = "FIREWALL"
        const val BLOCK_REASON_UPSTREAM_DNS = "upstream_dns"
        const val BLOCK_REASON_YOUTUBE_ADS = "YOUTUBE_ADS"

        private const val FILTER_LIST_JSON_URL =
            "https://raw.githubusercontent.com/pass-with-high-score/blockads-default-filter/refs/heads/main/output/filter_lists.json"
    }

    // Paths to pre-compiled binary files for Go Native Engine (CSV strings)
    @Volatile
    private var adTriePaths: String = ""

    @Volatile
    private var securityTriePaths: String = ""

    @Volatile
    private var adBloomPaths: String = ""

    @Volatile
    private var securityBloomPaths: String = ""

    private val loadMutex = Mutex()

    init {
        File(context.filesDir, "remote_filters").mkdirs()
    }

    private val whitelistedDomainsLock = Any()

    @Volatile
    private var whitelistedDomains: Set<String> = emptySet()

    @Volatile
    private var customBlockDomains: Set<String> = emptySet()

    @Volatile
    private var customAllowDomains: Set<String> = emptySet()

    @Volatile
    private var youtubeAdDomains: Set<String> = emptySet()

    private class CompiledMatcher(
        val category: String,
        val bloom: tunnel.BloomFilter?,
        val trie: tunnel.MmapTrie
    ) {
        fun close() {
            try { bloom?.close() } catch (_: Exception) {}
            try { trie.close() } catch (_: Exception) {}
        }
    }

    @Volatile
    private var proxyMatchers: List<CompiledMatcher> = emptyList()

    @Volatile
    private var proxyMatcherActive: Boolean = false

    private val proxyMatcherLock = Any()

    /**
     * Curated DNS-level YouTube ad blocklist. These are the ad-decision,
     * ad-creative and ad-tracking endpoints YouTube's ad pipeline resolves:
     * blocking them makes the ad system unable to serve/fetch ads (the same
     * technique as the classic hosts-file YouTube ad blocks). googlevideo.com
     * is deliberately NOT included — it also carries the actual video content.
     * Parent-domain matching in [checkDomainAndParents] covers all subdomains
     * of these networks (e.g. googleads.g.doubleclick.net).
     */
    private val YOUTUBE_AD_DOMAINS = listOf(
        "doubleclick.net",
        "googlesyndication.com",
        "googleadservices.com",
        "googletagservices.com",
        "adservice.google.com",
        "ads.youtube.com",
        "s.youtube.com"
    )

    /**
     * Curated cosmetic CSS that hides YouTube's first-party "sponsor" ad
     * surfaces — the ones served by youtube.com itself (and thus invisible
     * to DNS blocking): in-feed promoted cards on the home tab, promoted
     * videos in the right-hand "Up next" rail below the player, banner
     * promos, masthead ads and in-player overlay/promo slots. Injected via
     * the HTTPS/cosmetic filtering pipeline (requires root CA + selected
     * browser). Each rule is a complete "selector { display: none }".
     */
    private val YOUTUBE_COSMETIC_CSS = """
        ytd-ad-slot-renderer, ytd-in-feed-ad-layout-renderer, ytd-promoted-sparkles-web-renderer, ytd-promoted-video-renderer, ytd-grid-promoted-video-renderer { display: none !important; }
        ytd-statement-banner-renderer, ytd-banner-promo-renderer, ytd-video-masthead-ad-v3-renderer, ytd-masthead-ad { display: none !important; }
        #masthead-ad, #player-ads, #player-ads-ad, #related #player-ads { display: none !important; }
        ytd-compact-promoted-video-renderer, ytd-display-ad-renderer, ytd-video-ad, ytd-ad-slot-renderer ytd-promoted-sparkles-text-search-renderer { display: none !important; }
        ytd-engagement-panel-section-list-renderer[target-id="engagement-panel-ads"], ytd-engagement-panel-section-list-renderer[target-id="engagement-panel-ads-transparency"] { display: none !important; }
        yt-mealbar-promo-renderer, ytd-popup-container ytd-display-ad-renderer, ytd-popup-container ytd-mealbar-promo-renderer { display: none !important; }
        ytd-player-legacy-desktop-watch-ads-renderer, ytd-ad-slot-renderer[is-masthead-v2], ytd-banner-promo-renderer { display: none !important; }
        .ytp-ad-module, .ytp-ad-player-overlay, .ytp-ad-overlay-container, .ytp-ad-image-overlay, .ytp-ad-text-overlay { display: none !important; }
        ytd-rich-item-renderer:has(ytd-ad-slot-renderer), ytd-rich-item-renderer:has(ytd-in-feed-ad-layout-renderer), ytd-rich-item-renderer:has(ytd-promoted-video-renderer) { display: none !important; }
    """.trimIndent()

    /**
     * Instantly enable/disable YouTube ad blocking. Edits the in-memory set
     * so DNS-level blocking takes effect on the very next DNS query, and
     * recompiles the cosmetic CSS (first-party feed/related ads) then pushes
     * it live to the running Go engine — no restart required.
     */
    suspend fun setYoutubeAdBlocking(enabled: Boolean) {
        youtubeAdDomains = if (enabled) YOUTUBE_AD_DOMAINS.toSet() else emptySet()
        Timber.d("YouTube ad blocking ${if (enabled) "ENABLED" else "disabled"} (${youtubeAdDomains.size} domains)")
        try {
            recompileCosmeticCss()
            GoTunnelAdapter.activeAdapter?.updateCosmeticRules()
        } catch (e: Exception) {
            Timber.e(e, "Failed to live-apply YouTube cosmetic rules")
        }
        _filterVersionFlow.value = _filterVersionFlow.value + 1
    }

    private suspend fun recompileCosmeticCss() = withContext(Dispatchers.IO) {
        compileCosmeticRules(filterListDao.getEnabled())
    }

    private val _domainCountFlow = MutableStateFlow(0)
    val domainCountFlow: StateFlow<Int> = _domainCountFlow.asStateFlow()
    val domainCount: Int get() = _domainCountFlow.value

    private val _filterVersionFlow = MutableStateFlow(0L)
    val filterVersionFlow: StateFlow<Long> = _filterVersionFlow.asStateFlow()

    fun getAdTriePath(): String = adTriePaths
    fun getSecurityTriePath(): String = securityTriePaths
    fun getAdBloomPath(): String = adBloomPaths
    fun getSecurityBloomPath(): String = securityBloomPaths

    fun getScriptletsPath(): String? {
        val file = File(context.filesDir, "$CACHE_DIR/scriptlets_combined.txt")
        return if (file.exists() && file.length() > 0) file.absolutePath else null
    }

    fun getCosmeticCssPath(): String? {
        val file = File(context.filesDir, "$CACHE_DIR/cosmetic_rules.css")
        return if (file.exists() && file.length() > 0) file.absolutePath else null
    }

    private fun normalizeDomain(domain: String): String =
        domain.trim().trimEnd('.').lowercase()

    private inline fun checkDomainAndParents(
        domain: String,
        checker: (String) -> Boolean
    ): Boolean {
        if (checker(domain)) return true
        var d = domain
        while (d.contains('.')) {
            d = d.substringAfter('.')
            if (checker(d)) return true
            if (checker("*.$d")) return true
        }
        return false
    }

    fun isBlocked(domain: String): Boolean {
        val d = normalizeDomain(domain)
        if (d.isEmpty()) return false
        val allow = customAllowDomains
        val whitelist = whitelistedDomains
        if (checkDomainAndParents(d) { allow.contains(it) }) return false
        if (checkDomainAndParents(d) { whitelist.contains(it) }) return false
        val block = customBlockDomains
        if (checkDomainAndParents(d) { block.contains(it) }) return true
        val yt = youtubeAdDomains
        if (checkDomainAndParents(d) { yt.contains(it) }) return true
        return false
    }

    fun hasCustomRule(domain: String): Long {
        val d = normalizeDomain(domain)
        if (d.isEmpty()) return -1L
        val allow = customAllowDomains
        val whitelist = whitelistedDomains
        if (checkDomainAndParents(d) { allow.contains(it) }) return 0L
        if (checkDomainAndParents(d) { whitelist.contains(it) }) return 0L
        val block = customBlockDomains
        if (checkDomainAndParents(d) { block.contains(it) }) return 1L
        val yt = youtubeAdDomains
        if (checkDomainAndParents(d) { yt.contains(it) }) return 1L
        return -1L
    }

    fun getBlockReason(domain: String): String {
        val d = normalizeDomain(domain)
        if (d.isEmpty()) return ""
        val allow = customAllowDomains
        val whitelist = whitelistedDomains
        if (checkDomainAndParents(d) { allow.contains(it) }) return ""
        if (checkDomainAndParents(d) { whitelist.contains(it) }) return ""
        val block = customBlockDomains
        if (checkDomainAndParents(d) { block.contains(it) }) return BLOCK_REASON_CUSTOM_RULE
        val yt = youtubeAdDomains
        if (checkDomainAndParents(d) { yt.contains(it) }) return BLOCK_REASON_YOUTUBE_ADS
        return ""
    }

    suspend fun loadCustomRules() {
        val blockDomains = customDnsRuleDao.getBlockDomains()
        val allowDomains = customDnsRuleDao.getAllowDomains()
        customBlockDomains = blockDomains.asSequence()
            .map { normalizeDomain(it) }
            .filter { it.isNotEmpty() }
            .toHashSet()
        customAllowDomains = allowDomains.asSequence()
            .map { normalizeDomain(it) }
            .filter { it.isNotEmpty() }
            .toHashSet()
        Timber.d("Loaded ${customBlockDomains.size} block + ${customAllowDomains.size} allow custom rules")
    }

    suspend fun loadWhitelist() {
        val domains = whitelistDomainDao.getAllDomains()
        whitelistedDomains = domains.asSequence()
            .map { normalizeDomain(it) }
            .filter { it.isNotEmpty() }
            .toHashSet()
        Timber.d("Loaded ${whitelistedDomains.size} whitelisted domains")
    }

    /**
     * Load mmap'd tries and bloom filters for direct Kotlin-side evaluation
     * (used by Shizuku HTTP Proxy mode). Safe to call repeatedly.
     */
    fun activateProxyMatchers() {
        proxyMatcherActive = true
        reloadProxyMatchersInternal()
    }

    fun releaseProxyMatchers() {
        proxyMatcherActive = false
        synchronized(proxyMatcherLock) {
            val old = proxyMatchers
            proxyMatchers = emptyList()
            old.forEach { it.close() }
        }
    }

    private fun reloadProxyMatchersInternal() {
        synchronized(proxyMatcherLock) {
            val newMatchers = mutableListOf<CompiledMatcher>()
            fun loadCategory(trieCsv: String, bloomCsv: String, category: String) {
                if (trieCsv.isEmpty()) return
                val tries = trieCsv.split(',').filter { it.isNotEmpty() }
                val blooms = bloomCsv.split(',')
                for (i in tries.indices) {
                    try {
                        val trie = tunnel.Tunnel.loadMmapTrie(tries[i])
                        val bloomPath = blooms.getOrNull(i)?.takeIf { it.isNotEmpty() }
                        val bloom = bloomPath?.let {
                            try { tunnel.Tunnel.loadBloomFilter(it) } catch (_: Exception) { null }
                        }
                        newMatchers.add(CompiledMatcher(category, bloom, trie))
                    } catch (e: Exception) {
                        Timber.w(e, "Failed to load proxy matcher for ${tries[i]}")
                    }
                }
            }
            loadCategory(adTriePaths, adBloomPaths, FilterList.CATEGORY_AD)
            loadCategory(securityTriePaths, securityBloomPaths, FilterList.CATEGORY_SECURITY)
            val old = proxyMatchers
            proxyMatchers = newMatchers
            old.forEach { it.close() }
            Timber.d("Loaded ${newMatchers.size} proxy filter matchers")
        }
    }

    /**
     * Full domain check for Shizuku HTTP Proxy mode: checks custom allow/whitelist,
     * custom block, YouTube ads, and all enabled filter list tries/bloom filters.
     * Returns Pair(isBlocked, blockReason).
     */
    fun evaluateDomainForProxy(domain: String): Pair<Boolean, String> {
        val d = normalizeDomain(domain)
        if (d.isEmpty()) return false to ""

        val custom = hasCustomRule(d)
        if (custom == 0L) return false to ""
        if (custom == 1L) return true to getBlockReason(d)

        for (matcher in proxyMatchers) {
            try {
                val maybeHit = matcher.bloom == null || matcher.bloom.mightContainDomainOrParent(d)
                if (maybeHit && matcher.trie.containsOrParent(d)) {
                    val reason = if (matcher.category == FilterList.CATEGORY_SECURITY) {
                        BLOCK_REASON_SECURITY
                    } else {
                        BLOCK_REASON_FILTER_LIST
                    }
                    return true to reason
                }
            } catch (e: Exception) {
                Timber.w(e, "Proxy matcher error for $d")
            }
        }
        return false to ""
    }

    // ────────────────────────────────────────────────────────────────────
    // Seeding & Remote Sync
    // ────────────────────────────────────────────────────────────────────

    /**
     * Seeds default filter lists by fetching from the remote JSON URL.
     * Updates existing entries so bloomUrl/trieUrl/cssUrl/ruleCount stay current.
     */
    suspend fun seedDefaultsIfNeeded() {
        fetchAndSyncRemoteFilterLists()
    }

    /**
     * Fetches the remote filter_lists.json and syncs pre-compiled URLs to the local DB.
     * Keeps bloomUrl/trieUrl/cssUrl/ruleCount fresh when the server regenerates binaries.
     */
    suspend fun fetchAndSyncRemoteFilterLists() = withContext(Dispatchers.IO) {
        try {
            val channel = client.get(FILTER_LIST_JSON_URL).bodyAsChannel()
            val buffer = ByteArray(256 * 1024)
            val output = java.io.ByteArrayOutputStream()
            while (!channel.isClosedForRead) {
                val read = channel.readAvailable(buffer)
                if (read > 0) output.write(buffer, 0, read)
            }
            val jsonString = output.toString(Charsets.UTF_8.name())
            val remoteLists = parseRemoteFilterJson(jsonString)
            if (remoteLists.isEmpty()) return@withContext

            val existingLists = filterListDao.getAllSync()
            val existingByName = existingLists.associateBy { it.name }

            for (remote in remoteLists) {
                val existing = existingByName[remote.name]
                val category = if (remote.category == "security") FilterList.CATEGORY_SECURITY else FilterList.CATEGORY_AD
                if (existing != null) {
                    val needsUpdate = existing.url != (remote.originalUrl ?: "") ||
                        existing.description != (remote.description ?: "") ||
                        existing.category != category ||
                        existing.bloomUrl != remote.bloomUrl ||
                        existing.trieUrl != remote.trieUrl ||
                        existing.cssUrl != (remote.cssUrl ?: "") ||
                        existing.scriptletsUrl != (remote.scriptletsUrl ?: "") ||
                        existing.ruleCount != remote.ruleCount ||
                        existing.domainCount != remote.ruleCount ||
                        existing.originalUrl != (remote.originalUrl ?: existing.originalUrl) ||
                        !existing.isBuiltIn

                    if (needsUpdate) {
                        filterListDao.update(
                            existing.copy(
                                url = remote.originalUrl ?: "",
                                description = remote.description ?: "",
                                category = category,
                                bloomUrl = remote.bloomUrl,
                                trieUrl = remote.trieUrl,
                                domainCount = remote.ruleCount,
                                cssUrl = remote.cssUrl ?: "",
                                scriptletsUrl = remote.scriptletsUrl ?: "",
                                ruleCount = remote.ruleCount,
                                originalUrl = remote.originalUrl ?: existing.originalUrl,
                                isBuiltIn = true
                            )
                        )
                        Timber.d("Updated remote filter: ${remote.name}")
                    }
                } else {
                    filterListDao.insert(
                        FilterList(
                            name = remote.name,
                            url = remote.originalUrl ?: "",
                            description = remote.description ?: "",
                            isEnabled = remote.isEnabled,
                            isBuiltIn = remote.isBuiltIn,
                            category = category,
                            ruleCount = remote.ruleCount,
                            bloomUrl = remote.bloomUrl,
                            trieUrl = remote.trieUrl,
                            cssUrl = remote.cssUrl ?: "",
                            scriptletsUrl = remote.scriptletsUrl ?: "",
                            originalUrl = remote.originalUrl ?: ""
                        )
                    )
                    Timber.d("Inserted new remote filter: ${remote.name}")
                }
            }

            val remoteNames = remoteLists.map { it.name }.toSet()
            val obsolete = existingLists.filter { it.isBuiltIn && it.name !in remoteNames }
            for (o in obsolete) {
                filterListDao.delete(o)
                Timber.d("Removed obsolete built-in filter: ${o.name}")
            }

            Timber.d("Synced ${remoteLists.size} filters from remote JSON")
        } catch (e: Exception) {
            Timber.e(e, "Failed to fetch remote filter list JSON")
        }
    }

    /**
     * Simple JSON parser for the filter_lists.json array.
     */
    private fun parseRemoteFilterJson(json: String): List<com.codegeasse1.hikariadblock.data.remote.models.FilterList> {
        return try {
            val results = mutableListOf<com.codegeasse1.hikariadblock.data.remote.models.FilterList>()
            val objects = json.split("},").map {
                it.trim().removePrefix("[").removeSuffix("]").trim() + "}"
            }

            for (obj in objects) {
                val cleaned = obj.trim().removePrefix("{").removeSuffix("}").removeSuffix("},")
                if (cleaned.isBlank()) continue

                fun extractString(key: String): String? {
                    val pattern = "\"$key\"\\s*:\\s*\"(.*?)\"".toRegex()
                    return pattern.find(cleaned)?.groupValues?.get(1)
                        ?.replace("\\u0026", "&")
                }

                fun extractInt(key: String): Int {
                    val pattern = "\"$key\"\\s*:\\s*(\\d+)".toRegex()
                    return pattern.find(cleaned)?.groupValues?.get(1)?.toIntOrNull() ?: 0
                }

                fun extractBoolean(key: String): Boolean {
                    val pattern = "\"$key\"\\s*:\\s*(true|false)".toRegex()
                    return pattern.find(cleaned)?.groupValues?.get(1) == "true"
                }

                val name = extractString("name") ?: continue
                val bloomUrl = extractString("bloomUrl") ?: continue
                val trieUrl = extractString("trieUrl") ?: continue

                results.add(
                    com.codegeasse1.hikariadblock.data.remote.models.FilterList(
                        name = name,
                        id = extractString("id") ?: name.lowercase().replace(" ", "_"),
                        description = extractString("description"),
                        isEnabled = extractBoolean("isEnabled"),
                        isBuiltIn = extractBoolean("isBuiltIn"),
                        category = extractString("category"),
                        ruleCount = extractInt("ruleCount"),
                        bloomUrl = bloomUrl,
                        trieUrl = trieUrl,
                        cssUrl = extractString("cssUrl"),
                        scriptletsUrl = extractString("scriptletsUrl"),
                        originalUrl = extractString("originalUrl")
                    )
                )
            }
            results
        } catch (e: Exception) {
            Timber.e(e, "Failed to parse remote filter JSON")
            emptyList()
        }
    }

    // ────────────────────────────────────────────────────────────────────
    // Filter Loading & Download
    // ────────────────────────────────────────────────────────────────────

    /**
     * Load all enabled filter lists using FilterDownloadManager.
     * Downloads pre-compiled .bloom/.trie files and collects paths as CSV strings for the Go engine.
     */
    suspend fun loadAllEnabledFilters(): Result<Int> = withContext(Dispatchers.IO) {
        loadMutex.withLock {
            try {
                val enabledLists = filterListDao.getEnabled()
                if (enabledLists.isEmpty()) {
                    adTriePaths = ""
                    securityTriePaths = ""
                    adBloomPaths = ""
                    securityBloomPaths = ""
                    File(context.filesDir, "$CACHE_DIR/cosmetic_rules.css").delete()
                    if (proxyMatcherActive) reloadProxyMatchersInternal()
                    _domainCountFlow.value = 0
                    _filterVersionFlow.value = _filterVersionFlow.value + 1
                    return@withContext Result.success(0)
                }

                val startTime = System.currentTimeMillis()
                val adTrieSb = StringBuilder()
                val secTrieSb = StringBuilder()
                val adBloomSb = StringBuilder()
                val secBloomSb = StringBuilder()
                var totalCount = 0

                for (filter in enabledLists) {
                    if (filter.bloomUrl.isEmpty() || filter.trieUrl.isEmpty()) {
                        Timber.d("Skipping ${filter.name}: no pre-compiled URLs")
                        continue
                    }
                    val result = downloadManager.downloadFilterList(filter, forceUpdate = false)
                    if (result.isSuccess) {
                        val paths = result.getOrNull() ?: continue
                        if (filter.category == FilterList.CATEGORY_SECURITY) {
                            paths.triePath?.let { secTrieSb.append(it).append(",") }
                            paths.bloomPath?.let { secBloomSb.append(it).append(",") }
                        } else {
                            paths.triePath?.let { adTrieSb.append(it).append(",") }
                            paths.bloomPath?.let { adBloomSb.append(it).append(",") }
                        }
                        // Update per-filter domainCount so UI shows the correct value
                        if (filter.domainCount != filter.ruleCount) {
                            filterListDao.updateStats(
                                id = filter.id,
                                count = filter.ruleCount,
                                timestamp = System.currentTimeMillis()
                            )
                        }
                        totalCount += filter.ruleCount
                    } else {
                        Timber.e("Failed to download filter: ${filter.name}")
                    }
                }

                adTriePaths = adTrieSb.toString().trimEnd(',')
                securityTriePaths = secTrieSb.toString().trimEnd(',')
                adBloomPaths = adBloomSb.toString().trimEnd(',')
                securityBloomPaths = secBloomSb.toString().trimEnd(',')

                compileCosmeticRules(enabledLists)
                compileScriptletRules(enabledLists)
                if (proxyMatcherActive) reloadProxyMatchersInternal()

                _domainCountFlow.value = totalCount
                _filterVersionFlow.value = _filterVersionFlow.value + 1
                val elapsed = System.currentTimeMillis() - startTime
                Timber.d("Filter paths loaded in ${elapsed}ms, totalRules=$totalCount")
                Result.success(totalCount)
            } catch (e: Exception) {
                Timber.e(e, "Failed to load filters")
                Result.failure(e)
            }
        }
    }

    private suspend fun compileScriptletRules(enabledLists: List<FilterList>) =
        withContext(Dispatchers.IO) {
            try {
                val validLists = enabledLists.filter { it.category != FilterList.CATEGORY_SECURITY }
                if (validLists.isEmpty()) {
                    File(context.filesDir, "$CACHE_DIR/scriptlets_combined.txt").delete()
                    return@withContext
                }

                val sb = StringBuilder()
                var added = 0
                for (filter in validLists) {
                    if (filter.scriptletsUrl.isEmpty()) continue
                    val f = File(context.filesDir, "remote_filters/${filter.id}.scriptlets")
                    if (f.exists() && f.length() > 0) {
                        sb.append(f.readText())
                        if (!sb.endsWith("\n")) sb.append("\n")
                        added++
                    }
                }

                val outFile = File(context.filesDir, "$CACHE_DIR/scriptlets_combined.txt")
                if (added > 0) {
                    outFile.parentFile?.mkdirs()
                    outFile.writeText(sb.toString())
                    Timber.d("Wrote scriptlets ($added lists, ${sb.length} bytes)")
                } else {
                    outFile.delete()
                }
            } catch (e: Exception) {
                Timber.e(e, "Failed to compile scriptlet rules")
            }
        }

    private suspend fun compileCosmeticRules(enabledLists: List<FilterList>) =
        withContext(Dispatchers.IO) {
            try {
                val validLists = enabledLists.filter { it.category != FilterList.CATEGORY_SECURITY }

                val cssBuilder = StringBuilder()
                var rulesAdded = 0

                // Always inject the curated YouTube "sponsor" ad surface rules
                // when YouTube ad blocking is enabled — even if the user has
                // no remote cosmetic filter lists enabled.
                if (youtubeAdDomains.isNotEmpty()) {
                    cssBuilder.append(YOUTUBE_COSMETIC_CSS).append("\n")
                    rulesAdded++
                }

                for (filter in validLists) {
                    if (filter.cssUrl.isEmpty()) continue
                    val cssFile = File(context.filesDir, "remote_filters/${filter.id}.css")
                    if (cssFile.exists() && cssFile.length() > 0) {
                        val cssSnippet = downloadManager.getInjectableCss(cssFile)
                        if (cssSnippet.isNotEmpty()) {
                            cssBuilder.append(cssSnippet)
                            rulesAdded++
                        }
                    }
                }

                if (rulesAdded > 0) {
                    val finalCssFile = File(context.filesDir, "$CACHE_DIR/cosmetic_rules.css")
                    finalCssFile.parentFile?.mkdirs()
                    finalCssFile.writeText(cssBuilder.toString())
                    Timber.d("Wrote cosmetic CSS (${cssBuilder.length} bytes)")
                } else {
                    File(context.filesDir, "$CACHE_DIR/cosmetic_rules.css").delete()
                }
            } catch (e: Exception) {
                Timber.e(e, "Failed to compile cosmetic rules")
            }
        }

    suspend fun forceUpdateAllEnabledFilters(): Result<Int> = withContext(Dispatchers.IO) {
        try {
            // Sync the latest metadata for all built-in filters to the DB
            fetchAndSyncRemoteFilterLists()

            // Fetch the enabled built-in filters (now with updated ruleCounts and URLs)
            val enabledBuiltIn = filterListDao.getEnabled().filter { it.isBuiltIn }

            var totalCount = 0

            for (filter in enabledBuiltIn) {
                // Force download the binary files from the remote server
                val result = downloadManager.downloadFilterList(filter, forceUpdate = true)
                if (result.isSuccess) {
                    filterListDao.updateStats(
                        id = filter.id,
                        count = filter.ruleCount,
                        timestamp = System.currentTimeMillis()
                    )
                    totalCount += filter.ruleCount
                } else {
                    Timber.e("Failed to force update built-in filter: ${filter.name}")
                }
            }

            // Reload into the Go engine
            loadAllEnabledFilters()
            Result.success(totalCount)
        } catch (e: Exception) {
            Timber.e(e, "Failed to force update all enabled filters")
            Result.failure(e)
        }
    }

    suspend fun updateSingleFilter(filter: FilterList): Result<Int> = withContext(Dispatchers.IO) {
        try {
            if (filter.isBuiltIn) {
                // Fetch the latest remote configs
                fetchAndSyncRemoteFilterLists()

                // Get the updated entity from DB to have the latest ruleCount & URLs
                val updatedFilter = filterListDao.getById(filter.id) ?: filter

                val result = downloadManager.downloadFilterList(updatedFilter, forceUpdate = true)
                if (result.isSuccess) {
                    filterListDao.updateStats(
                        id = updatedFilter.id,
                        count = updatedFilter.ruleCount,
                        timestamp = System.currentTimeMillis()
                    )
                    loadAllEnabledFilters()
                    Result.success(updatedFilter.ruleCount)
                } else {
                    Result.failure(result.exceptionOrNull() ?: Exception("Unknown error"))
                }
            } else {
                val result = downloadManager.downloadFilterList(filter, forceUpdate = true)
                if (result.isSuccess) {
                    filterListDao.updateStats(
                        id = filter.id,
                        count = filter.ruleCount,
                        timestamp = System.currentTimeMillis()
                    )
                    loadAllEnabledFilters()
                    Result.success(filter.ruleCount)
                } else {
                    Result.failure(result.exceptionOrNull() ?: Exception("Unknown error"))
                }
            }
        } catch (e: Exception) {
            Timber.d("Failed to update ${filter.name}: $e")
            Result.failure(e)
        }
    }

    suspend fun findBlockingFilterLists(targetDomain: String): List<String> =
        withContext(Dispatchers.IO) {
            val enabledLists = filterListDao.getEnabled()
            if (enabledLists.isEmpty()) return@withContext emptyList()

            val matchedListNames = mutableListOf<String>()
            for (filter in enabledLists) {
                val trieFile = File(context.filesDir, "remote_filters/${filter.id}.trie")
                if (!trieFile.exists() || trieFile.length() == 0L) continue
                try {
                    if (tunnel.Tunnel.checkDomainInTrieFile(trieFile.absolutePath, targetDomain)) {
                        matchedListNames.add(filter.name)
                    }
                } catch (e: Exception) {
                    Timber.e(e, "Error scanning trie for ${filter.name}")
                }
            }
            return@withContext matchedListNames
        }

    suspend fun checkDomainInFilter(filterId: Long, domain: String): Boolean =
        withContext(Dispatchers.IO) {
            val trieFile = File(context.filesDir, "remote_filters/$filterId.trie")
            if (!trieFile.exists() || trieFile.length() == 0L) return@withContext false

            return@withContext try {
                tunnel.Tunnel.checkDomainInTrieFile(trieFile.absolutePath, domain)
            } catch (e: Exception) {
                Timber.e(e, "Error scanning trie for $filterId regarding $domain")
                false
            }
        }

}
