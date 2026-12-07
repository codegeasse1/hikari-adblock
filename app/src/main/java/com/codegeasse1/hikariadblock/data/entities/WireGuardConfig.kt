package com.codegeasse1.hikariadblock.data.entities

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * Represents a parsed WireGuard or AmneziaWG configuration file.
 * Strictly separates the [Interface] and [Peer] sections.
 *
 * Field names match Go `tunnel/internal/wireguard/config.go` (`WgConfig`)
 * 1-to-1 for native `amneziawg-go/v3` initialization.
 */
@Serializable
data class WireGuardConfig(
    val interfaceConfig: WireGuardInterface,
    val peers: List<WireGuardPeer>
) {
    val isAmnezia: Boolean
        get() = interfaceConfig.isAmnezia

    val isAmneziaWg: Boolean
        get() = interfaceConfig.isAmnezia

    fun toJson(): String = json.encodeToString(this)

    companion object {
        private val json = Json { ignoreUnknownKeys = true }

        fun fromJson(jsonStr: String): WireGuardConfig =
            json.decodeFromString<WireGuardConfig>(jsonStr)
    }
}

/**
 * Represents the `[Interface]` section of a WireGuard / AmneziaWG `.conf` file.
 */
@Serializable
data class WireGuardInterface(
    val privateKey: String,
    val address: List<String>,
    val listenPort: Int? = null,
    val dns: List<String> = emptyList(),
    // AmneziaWG 1.0 / 1.5 / 2.0 obfuscation parameters (flat JSON matching Go WgInterface)
    val jc: Int? = null,
    val jmin: Int? = null,
    val jmax: Int? = null,
    val s1: Int? = null,
    val s2: Int? = null,
    val s3: Int? = null,
    val s4: Int? = null,
    val h1: Long? = null,
    val h2: Long? = null,
    val h3: Long? = null,
    val h4: Long? = null,
    val headerProtectionKey: String? = null,
    val randomTrailers: Boolean? = null,
    val disableCookies: Boolean? = null,
    val contentPaddingAddition: String? = null,
    val rekeyAfterTime: String? = null,
    val rekeyTimeout: String? = null,
    val rejectAfterTime: String? = null,
    val keepaliveTimeout: String? = null,
    val maxHandshakeAttempts: String? = null,
    val i1: String? = null,
    val i2: String? = null,
    val i3: String? = null,
    val i4: String? = null,
    val i5: String? = null,
) {
    val isAmnezia: Boolean
        get() = jc != null || jmin != null || jmax != null ||
            s1 != null || s2 != null || s3 != null || s4 != null ||
            h1 != null || h2 != null || h3 != null || h4 != null ||
            headerProtectionKey != null || i1 != null || i2 != null ||
            i3 != null || i4 != null || i5 != null
}

/**
 * Represents a `[Peer]` section of a WireGuard / AmneziaWG `.conf` file.
 * A config may contain multiple peers.
 */
@Serializable
data class WireGuardPeer(
    val publicKey: String,
    val presharedKey: String? = null,
    val endpoint: String? = null,
    @SerialName("allowedIPs")
    val allowedIPs: List<String> = emptyList(),
    val persistentKeepalive: Int? = null
)
