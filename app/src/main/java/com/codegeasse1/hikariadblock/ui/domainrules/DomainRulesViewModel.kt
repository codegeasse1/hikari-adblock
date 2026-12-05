package com.codegeasse1.hikariadblock.ui.domainrules

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.codegeasse1.hikariadblock.R
import com.codegeasse1.hikariadblock.data.dao.CustomDnsRuleDao
import com.codegeasse1.hikariadblock.data.dao.WhitelistDomainDao
import com.codegeasse1.hikariadblock.data.entities.CustomDnsRule
import com.codegeasse1.hikariadblock.data.entities.RuleType
import com.codegeasse1.hikariadblock.data.entities.WhitelistDomain
import com.codegeasse1.hikariadblock.data.repository.FilterListRepository
import com.codegeasse1.hikariadblock.ui.event.UiEvent
import com.codegeasse1.hikariadblock.ui.event.toast
import com.codegeasse1.hikariadblock.utils.DomainSanitizer
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

class DomainRulesViewModel(
    private val whitelistDomainDao: WhitelistDomainDao,
    private val customDnsRuleDao: CustomDnsRuleDao,
    private val filterRepo: FilterListRepository,
    application: Application
) : AndroidViewModel(application) {

    val whitelistDomains: StateFlow<List<WhitelistDomain>> = whitelistDomainDao.getAll()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val blocklistDomains: StateFlow<List<CustomDnsRule>> = customDnsRuleDao.getAllFlow()
        .map { rules -> rules.filter { it.ruleType == RuleType.BLOCK } }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    private val _events = MutableSharedFlow<UiEvent>(extraBufferCapacity = 1)
    val events: SharedFlow<UiEvent> = _events.asSharedFlow()

    // ── Whitelist ────────────────────────────────────────────

    fun addWhitelistDomain(domain: String) {
        viewModelScope.launch {
            val cleanDomain = DomainSanitizer.sanitizeDomain(domain)
            if (cleanDomain.isNotBlank()) {
                val exists = whitelistDomainDao.exists(cleanDomain)
                if (exists == 0) {
                    // Remove conflicting exact block rule so the user's latest intent wins immediately
                    customDnsRuleDao.deleteBlockRuleByDomain(cleanDomain)
                    whitelistDomainDao.insert(WhitelistDomain(domain = cleanDomain))
                    filterRepo.loadCustomRules()
                    filterRepo.loadWhitelist()
                    _events.toast(R.string.whitelist_domain_added, listOf(cleanDomain))
                } else {
                    _events.toast(R.string.filter_domain_already_whitelisted)
                }
            }
        }
    }

    fun removeWhitelistDomain(domain: WhitelistDomain) {
        viewModelScope.launch {
            whitelistDomainDao.delete(domain)
            filterRepo.loadWhitelist()
            _events.toast(R.string.whitelist_domain_removed)
        }
    }

    // ── Blocklist ────────────────────────────────────────────

    fun addBlocklistDomain(domain: String) {
        viewModelScope.launch {
            val cleanDomain = DomainSanitizer.sanitizeDomain(domain)
            if (cleanDomain.isNotBlank()) {
                val allRules = customDnsRuleDao.getAll()
                val exists = allRules.any {
                    it.ruleType == RuleType.BLOCK && it.domain.equals(cleanDomain, ignoreCase = true)
                }
                if (!exists) {
                    // Remove conflicting exact whitelist entry so blocking takes effect immediately
                    whitelistDomainDao.deleteByDomain(cleanDomain)
                    customDnsRuleDao.insert(
                        CustomDnsRule(
                            rule = "||$cleanDomain^",
                            ruleType = RuleType.BLOCK,
                            domain = cleanDomain
                        )
                    )
                    filterRepo.loadWhitelist()
                    filterRepo.loadCustomRules()
                    _events.toast(R.string.blocklist_domain_added, listOf(cleanDomain))
                } else {
                    _events.toast(R.string.blocklist_domain_already_exists)
                }
            }
        }
    }

    fun removeBlocklistDomain(rule: CustomDnsRule) {
        viewModelScope.launch {
            customDnsRuleDao.delete(rule)
            filterRepo.loadCustomRules()
            _events.toast(R.string.blocklist_domain_removed)
        }
    }
}
