package com.codegeasse1.hikariadblock.service

import android.content.Context
import com.codegeasse1.hikariadblock.data.datastore.AppPreferences
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking

/**
 * Unified service controller that dispatches restart/stop requests
 * to the correct service based on the current routing mode.
 *
 * This avoids the need to check routing mode at every ViewModel callsite.
 */
object ServiceController {

    /**
     * Request a restart of whichever ad-blocking service is currently running.
     * If Root Proxy mode is active, restarts RootProxyService.
     * If Shizuku mode is active, restarts ShizukuProxyService.
     * If VPN mode is active, restarts AdBlockVpnService.
     * Safe to call from any thread.
     */
    fun requestRestart(context: Context) {
        // Check all services — at least one might be running/starting
        if (RootProxyService.isActiveOrStarting) {
            RootProxyService.requestRestart(context)
        }
        if (ShizukuProxyService.isActiveOrStarting) {
            ShizukuProxyService.requestRestart(context)
        }
        if (AdBlockVpnService.isActiveOrStarting) {
            AdBlockVpnService.requestRestart(context)
        }
    }

    /**
     * Start the VPN, Root Proxy or Shizuku Proxy depending on AppPreferences.
     */
    fun requestStart(context: Context) {
        CoroutineScope(Dispatchers.IO).launch {
            val appPrefs = AppPreferences(context)
            val routingMode = appPrefs.routingMode.first()

            when (routingMode) {
                AppPreferences.ROUTING_MODE_ROOT -> RootProxyService.start(context)
                AppPreferences.ROUTING_MODE_SHIZUKU -> ShizukuProxyService.start(context)
                else -> AdBlockVpnService.start(context)
            }
        }
    }

    /**
     * Stop whichever service is currently running.
     */
    fun requestStop(context: Context) {
        if (RootProxyService.isActiveOrStarting) {
            RootProxyService.stop(context)
        }
        if (ShizukuProxyService.isActiveOrStarting) {
            ShizukuProxyService.stop(context)
        }
        if (AdBlockVpnService.isActiveOrStarting) {
            AdBlockVpnService.stop(context)
        }
    }
}
