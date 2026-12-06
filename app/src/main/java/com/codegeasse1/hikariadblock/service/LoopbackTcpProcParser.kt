package com.codegeasse1.hikariadblock.service

/**
 * Parses Linux/Android `/proc/net/tcp` and `/proc/net/tcp6` output to map
 * client loopback source ports connected to `127.0.0.1:<proxyPort>` (or `::1`)
 * back to the owning Linux UID.
 */
object LoopbackTcpProcParser {
    private val LOOPBACK_ADDRS = setOf(
        "0100007F", // 127.0.0.1 (little-endian)
        "7F000001", // 127.0.0.1 (big-endian)
        "0000000000000000FFFF00000100007F", // ::ffff:127.0.0.1 (LE words)
        "00000000000000000000FFFF7F000001", // ::ffff:127.0.0.1 (BE)
        "00000000000000000000000001000000", // ::1 (LE words)
        "00000000000000000000000000000001", // ::1 (BE)
    )

    fun parseClientPortUids(procOutput: String, proxyPort: Int): Map<Int, Int> {
        if (proxyPort <= 0 || procOutput.isBlank()) return emptyMap()
        val result = HashMap<Int, Int>()
        val targetHexPort = proxyPort.toString(16).uppercase().padStart(4, '0')
        for (rawLine in procOutput.lineSequence()) {
            val line = rawLine.trim()
            if (line.isEmpty() || line.startsWith("sl")) continue
            val parts = line.split(Regex("\\s+"))
            if (parts.size < 8) continue

            val remParts = parts[2].split(':')
            if (remParts.size != 2) continue
            val remAddr = remParts[0].uppercase()
            val remPortHex = remParts[1].uppercase().padStart(4, '0')
            if (remPortHex != targetHexPort || remAddr !in LOOPBACK_ADDRS) continue

            val localParts = parts[1].split(':')
            if (localParts.size != 2) continue
            val localAddr = localParts[0].uppercase()
            if (localAddr !in LOOPBACK_ADDRS) continue

            val localPort = localParts[1].toIntOrNull(16) ?: continue
            val uid = parts[7].toIntOrNull() ?: continue
            if (localPort > 0 && uid >= 0) {
                result[localPort] = uid
            }
        }
        return result
    }
}
