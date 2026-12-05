package com.codegeasse1.hikariadblock.service

import android.annotation.SuppressLint
import android.content.Intent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.app.PendingIntent
import com.codegeasse1.hikariadblock.MainActivity
import com.codegeasse1.hikariadblock.R
import com.codegeasse1.hikariadblock.utils.VpnUtils

import org.koin.android.ext.android.inject
import com.codegeasse1.hikariadblock.data.datastore.AppPreferences
import kotlinx.coroutines.runBlocking

class AdBlockTileService : TileService() {

    private val appPrefs: AppPreferences by inject()

    override fun onStartListening() {
        super.onStartListening()
        updateTileState()
    }

    @SuppressLint("StartActivityAndCollapseDeprecated")
    override fun onClick() {
        super.onClick()

        // Don't allow toggling while a service is still tearing down
        if (AdBlockVpnService.isStopping ||
            RootProxyService.state.value == VpnState.STOPPING ||
            ShizukuProxyService.state.value == VpnState.STOPPING
        ) return

        val anyActive = ShizukuProxyService.isActiveOrStarting ||
            RootProxyService.isActiveOrStarting ||
            AdBlockVpnService.isActiveOrStarting

        if (anyActive) {
            ServiceController.requestStop(this)
        } else {
            val routingMode = runBlocking { appPrefs.getRoutingModeSnapshot() }
            when (routingMode) {
                AppPreferences.ROUTING_MODE_ROOT -> {
                    RootProxyService.start(this)
                }
                AppPreferences.ROUTING_MODE_SHIZUKU -> {
                    ShizukuProxyService.start(this)
                }
                else -> {
                    if (VpnUtils.isOtherVpnActive(this)) {
                        val intent = Intent(this, MainActivity::class.java).apply {
                            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                            putExtra(MainActivity.EXTRA_SHOW_VPN_CONFLICT_DIALOG, true)
                        }
                        val pendingIntent = PendingIntent.getActivity(
                            this, 0, intent,
                            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                        )
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                            startActivityAndCollapse(pendingIntent)
                        } else {
                            startActivityAndCollapse(intent)
                        }
                        return
                    }

                    AdBlockVpnService.start(this)
                }
            }
        }

        // Update tile immediately to reflect toggled target state
        qsTile?.let { tile ->
            tile.state = if (anyActive) Tile.STATE_INACTIVE else Tile.STATE_ACTIVE
            tile.updateTile()
        }
    }

    private fun updateTileState() {
        qsTile?.let { tile ->
            val isRunning = AdBlockVpnService.isRunning || RootProxyService.isRunning || ShizukuProxyService.isRunning
            if (isRunning) {
                tile.state = Tile.STATE_ACTIVE
                tile.label = getString(R.string.app_name)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    val isShizuku = ShizukuProxyService.isRunning
                    val isRoot = RootProxyService.isRunning
                    tile.subtitle = when {
                        isShizuku -> "Shizuku"
                        isRoot -> "Root Proxy"
                        else -> "Protected"
                    }
                }
            } else {
                tile.state = Tile.STATE_INACTIVE
                tile.label = getString(R.string.app_name)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    tile.subtitle = "Disabled"
                }
            }
            tile.updateTile()
        }
    }
}
