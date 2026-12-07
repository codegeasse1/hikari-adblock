package com.codegeasse1.hikariadblock.service

/**
 * Pure-Kotlin IPv4 CIDR helper used to exclude private/LAN/router IP ranges from
 * `0.0.0.0/0` VPN routing even on Android < 13 where `VpnService.Builder.excludeRoute`
 * is unavailable.
 *
 * Keeping LAN/router IPs (`192.168.x.x`, `10.x.x.x`, `172.16.x.x`) outside the
 * non-root TUN allows router pings (`WiFiman`, LAN diagnostics) and local device
 * discovery to reach the physical gateway without 100% ICMP packet loss.
 */
object VpnRouteHelper {

    data class Ipv4Cidr(val address: String, val prefixLength: Int)

    private data class PrefixRange(val network: Long, val prefixLen: Int) {
        val size: Long get() = 1L shl (32 - prefixLen)
        val endInclusive: Long get() = network + size - 1L
    }

    private val LAN_EXCLUDED_CIDRS = listOf(
        PrefixRange(ipToLong("10.0.0.0"), 8),
        PrefixRange(ipToLong("127.0.0.0"), 8),
        PrefixRange(ipToLong("169.254.0.0"), 16),
        PrefixRange(ipToLong("172.16.0.0"), 12),
        PrefixRange(ipToLong("192.168.0.0"), 16),
        PrefixRange(ipToLong("224.0.0.0"), 4), // multicast + reserved Class E (224.0.0.0-239.x / 240+)
    )

    /**
     * Exact CIDRs accepted by `VpnService.Builder.excludeRoute` on Android 13+.
     */
    val LAN_EXCLUDE_PREFIXES: List<Ipv4Cidr> = listOf(
        Ipv4Cidr("10.0.0.0", 8),
        Ipv4Cidr("127.0.0.0", 8),
        Ipv4Cidr("169.254.0.0", 16),
        Ipv4Cidr("172.16.0.0", 12),
        Ipv4Cidr("192.168.0.0", 16),
        Ipv4Cidr("224.0.0.0", 4),
    )

    private val cachedPublicRoutes: List<Ipv4Cidr> by lazy {
        val acc = mutableListOf<PrefixRange>()
        subtractRanges(PrefixRange(0L, 0), LAN_EXCLUDED_CIDRS, acc)
        acc.map { Ipv4Cidr(longToIp(it.network), it.prefixLen) }
    }

    fun publicIpv4RoutesExcludingLan(): List<Ipv4Cidr> = cachedPublicRoutes

    private fun subtractRanges(
        node: PrefixRange,
        exclusions: List<PrefixRange>,
        out: MutableList<PrefixRange>,
    ) {
        // Check if completely covered by any exclusion
        for (ex in exclusions) {
            if (node.network >= ex.network && node.endInclusive <= ex.endInclusive) {
                return
            }
        }
        // Check if completely disjoint from all exclusions
        val overlapsAny = exclusions.any { ex ->
            node.network <= ex.endInclusive && node.endInclusive >= ex.network
        }
        if (!overlapsAny) {
            out.add(node)
            return
        }
        if (node.prefixLen >= 32) return

        val nextPrefix = node.prefixLen + 1
        val halfSize = 1L shl (32 - nextPrefix)
        subtractRanges(PrefixRange(node.network, nextPrefix), exclusions, out)
        subtractRanges(PrefixRange(node.network + halfSize, nextPrefix), exclusions, out)
    }

    internal fun ipToLong(ip: String): Long {
        val parts = ip.split('.')
        require(parts.size == 4) { "Invalid IPv4: $ip" }
        var res = 0L
        for (p in parts) {
            res = (res shl 8) or (p.toLong() and 0xFFL)
        }
        return res
    }

    internal fun longToIp(value: Long): String =
        "${(value ushr 24) and 0xFF}.${(value ushr 16) and 0xFF}.${(value ushr 8) and 0xFF}.${value and 0xFF}"
}
