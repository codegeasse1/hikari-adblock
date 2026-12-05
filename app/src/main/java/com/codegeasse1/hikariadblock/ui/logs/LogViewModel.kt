package com.codegeasse1.hikariadblock.ui.logs

import android.app.Application
import androidx.core.content.FileProvider.getUriForFile
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.codegeasse1.hikariadblock.R
import com.codegeasse1.hikariadblock.data.dao.CustomDnsRuleDao
import com.codegeasse1.hikariadblock.data.dao.DnsLogDao
import com.codegeasse1.hikariadblock.data.dao.FilterListDao
import com.codegeasse1.hikariadblock.data.entities.DnsLogEntry
import com.codegeasse1.hikariadblock.data.repository.FilterListRepository
import com.codegeasse1.hikariadblock.data.entities.WhitelistDomain
import com.codegeasse1.hikariadblock.data.dao.WhitelistDomainDao
import com.codegeasse1.hikariadblock.ui.event.UiEvent
import com.codegeasse1.hikariadblock.ui.event.toast
import com.codegeasse1.hikariadblock.ui.logs.data.TimeRange
import com.codegeasse1.hikariadblock.utils.CustomRuleParser
import com.codegeasse1.hikariadblock.utils.DomainSanitizer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.io.PrintWriter
import java.text.SimpleDateFormat
import java.util.Locale

import com.codegeasse1.hikariadblock.data.datastore.AppPreferences
import kotlinx.coroutines.flow.map

class LogViewModel(
    private val dnsLogDao: DnsLogDao,
    private val filterListDao: FilterListDao,
    private val whitelistDomainDao: WhitelistDomainDao,
    private val customDnsRuleDao: CustomDnsRuleDao,
    private val filterListRepository: FilterListRepository,
    private val appPrefs: AppPreferences,
    private val application: Application,
) : AndroidViewModel(application) {

    private val _showBlockedOnly = MutableStateFlow(false)
    val showBlockedOnly: StateFlow<Boolean> = _showBlockedOnly.asStateFlow()

    private val _searchQuery = MutableStateFlow("")
    val searchQuery: StateFlow<String> = _searchQuery.asStateFlow()

    private val _events = MutableSharedFlow<UiEvent>(extraBufferCapacity = 1)
    val events: SharedFlow<UiEvent> = _events.asSharedFlow()

    private val _timeRange = MutableStateFlow(TimeRange.ALL)
    val timeRange: StateFlow<TimeRange> = _timeRange.asStateFlow()

    private val _appFilter = MutableStateFlow("")
    val appFilter: StateFlow<String> = _appFilter.asStateFlow()

    val recordDnsLogs: StateFlow<Boolean> = appPrefs.recordDnsLogs
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), true)

    private val _selectionMode = MutableStateFlow(false)
    val selectionMode: StateFlow<Boolean> = _selectionMode.asStateFlow()

    private val _selectedIds = MutableStateFlow<Set<Long>>(emptySet())
    val selectedIds: StateFlow<Set<Long>> = _selectedIds.asStateFlow()

    val whitelistedDomains: StateFlow<Set<String>> = whitelistDomainDao.getAll()
        .map { list -> list.map { it.domain.lowercase() }.toSet() }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptySet())

    val filterNames: StateFlow<Map<String, String>> = filterListDao.getAll()
        .map { list -> list.associate { it.id.toString() to it.name } }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyMap())

    val appNames: StateFlow<List<String>> = dnsLogDao.getDistinctAppNames()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    @OptIn(ExperimentalCoroutinesApi::class)
    val logs: StateFlow<List<DnsLogEntry>> = combine(
        _showBlockedOnly,
        _timeRange
    ) { blockedOnly, range -> Pair(blockedOnly, range) }
        .flatMapLatest { (blockedOnly, range) ->
            val since = if (range == TimeRange.ALL) 0L
            else System.currentTimeMillis() - range.millis
            when {
                blockedOnly && since > 0 -> dnsLogDao.getBlockedOnlySince(since)
                blockedOnly -> dnsLogDao.getBlockedOnly()
                since > 0 -> dnsLogDao.getAllSince(since)
                else -> dnsLogDao.getAll()
            }
        }
        .combine(_searchQuery) { logs, query ->
            if (query.isBlank()) logs
            else logs.filter {
                it.domain.contains(query.trim(), ignoreCase = true) ||
                        it.appName.contains(query.trim(), ignoreCase = true)
            }
        }
        .combine(_appFilter) { logs, app ->
            if (app.isBlank()) logs
            else logs.filter { it.appName.equals(app, ignoreCase = true) }
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    fun toggleFilter() {
        _showBlockedOnly.value = !_showBlockedOnly.value
    }

    fun setSearchQuery(query: String) {
        _searchQuery.value = query
    }

    fun setTimeRange(range: TimeRange) {
        _timeRange.value = range
    }

    fun setAppFilter(app: String) {
        _appFilter.value = app
    }

    fun toggleSelection(id: Long) {
        val current = _selectedIds.value.toMutableSet()
        if (current.contains(id)) current.remove(id) else current.add(id)
        _selectedIds.value = current
    }

    fun clearLogs() {
        viewModelScope.launch {
            dnsLogDao.clearAll()
        }
    }

    fun addToWhitelist(domain: String) {
        viewModelScope.launch {
            val cleanDomain = DomainSanitizer.sanitizeDomain(domain)
            if (cleanDomain.isEmpty()) return@launch
            val exists = whitelistDomainDao.exists(cleanDomain)
            if (exists == 0) {
                customDnsRuleDao.deleteBlockRuleByDomain(cleanDomain)
                whitelistDomainDao.insert(WhitelistDomain(domain = cleanDomain))
                filterListRepository.loadCustomRules()
                filterListRepository.loadWhitelist()
                _events.toast(R.string.log_whitelisted, listOf(": $cleanDomain"))
            } else {
                _events.toast(R.string.log_already_whitelisted)
            }
        }
    }

    fun addToCustomBlockRules(domain: String) {
        viewModelScope.launch {
            val cleanDomain = DomainSanitizer.sanitizeDomain(domain)
            if (cleanDomain.isEmpty()) return@launch
            val ruleText = CustomRuleParser.formatBlockRule(cleanDomain)
            val rule = CustomRuleParser.parseRule(ruleText)

            if (rule != null) {
                whitelistDomainDao.deleteByDomain(cleanDomain)
                if (customDnsRuleDao.exists(rule.rule) == 0) {
                    customDnsRuleDao.insert(rule)
                }
                filterListRepository.loadWhitelist()
                filterListRepository.loadCustomRules()
                _events.toast(R.string.rule_added)
            }
        }
    }

    fun getBlockingFilterLists(domain: String, onResult: (List<String>) -> Unit) {
        viewModelScope.launch {
            val lists = filterListRepository.findBlockingFilterLists(domain)
            onResult(lists)
        }
    }

    fun addWildcardWhitelist(domain: String) {
        viewModelScope.launch {
            val cleanDomain = domain.trim().lowercase()

            val domainRuleText = "@@||$cleanDomain^"
            val wildcardRuleText = "@@||*.$cleanDomain^"

            var addedAny = false

            if (customDnsRuleDao.exists(domainRuleText) == 0) {
                val domainRule = CustomRuleParser.parseRule(domainRuleText)
                if (domainRule != null) {
                    customDnsRuleDao.insert(domainRule)
                    addedAny = true
                }
            }

            if (customDnsRuleDao.exists(wildcardRuleText) == 0) {
                val wildcardRule = CustomRuleParser.parseRule(wildcardRuleText)
                if (wildcardRule != null) {
                    customDnsRuleDao.insert(wildcardRule)
                    addedAny = true
                }
            }

            if (addedAny) {
                filterListRepository.loadCustomRules()
                _events.toast(R.string.log_wildcard_whitelisted, listOf(cleanDomain))
            } else {
                _events.toast(R.string.log_wildcard_whitelisted, listOf(cleanDomain))
            }
        }
    }

    fun exportLogs() {
        viewModelScope.launch(Dispatchers.IO) {
            val context = getApplication<Application>().applicationContext
            try {
                val currentLogs = logs.value
                if (currentLogs.isEmpty()) {
                    _events.tryEmit(UiEvent.ToastRes(R.string.logs_empty))
                    return@launch
                }

                val logsDir = java.io.File(context.cacheDir, "logs")
                if (!logsDir.exists()) logsDir.mkdirs()

                val fileName = "hikari_logs_${System.currentTimeMillis()}.csv"
                val file = java.io.File(logsDir, fileName)

                PrintWriter(file).use { writer ->
                    writer.println("Time,Domain,App,Blocked")
                    val dateFormat = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault())
                    currentLogs.forEach { log ->
                        val timeStr = dateFormat.format(java.util.Date(log.timestamp))
                        writer.println("$timeStr,${log.domain},${log.appName},${log.isBlocked}")
                    }
                }

                val authority = "${context.packageName}.fileprovider"
                val uri = getUriForFile(context, authority, file)

                _events.tryEmit(UiEvent.ShareFile(uri, "text/csv"))
            } catch (e: Exception) {
                e.printStackTrace()
                _events.tryEmit(UiEvent.ToastText("Failed to export logs: ${e.message}"))
            }
        }
    }

    fun setRecordDnsLogs(enabled: Boolean) {
        viewModelScope.launch {
            appPrefs.setRecordDnsLogs(enabled)
        }
    }
}

