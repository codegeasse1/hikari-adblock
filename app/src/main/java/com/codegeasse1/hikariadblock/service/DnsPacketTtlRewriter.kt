package com.codegeasse1.hikariadblock.service

/**
 * Pure RFC 1035 wire-format DNS response TTL rewriter.
 *
 * The Go tunnel engine synthesizes blocked DNS answers (`0.0.0.0` / `::`) with a
 * hardcoded 300-second TTL, which causes Android's system resolver (`com.android.resolv`)
 * and browsers (Chrome HostCache) to keep a blocked site dead for up to 5 minutes
 * after the user turns off protection or whitelists the domain.
 *
 * Patching blocked answers to a 1-second TTL (and capping allowed answers to a short
 * TTL while protection is active) ensures both OS and browser caches expire almost
 * immediately when protection is turned off, whitelisted, or blacklisted.
 */
object DnsPacketTtlRewriter {

    private const val DNS_HEADER_SIZE = 12
    private const val TYPE_A = 1
    private const val TYPE_AAAA = 28
    private const val TYPE_OPT = 41
    private const val RCODE_NXDOMAIN = 3
    private const val RCODE_REFUSED = 5

    /**
     * Rewrite TTLs in [packet] (up to [length] bytes) in place.
     * Returns true if the packet was parsed as a valid DNS response, false if untouched.
     */
    fun rewriteResponseTtl(
        packet: ByteArray,
        length: Int = packet.size,
        blockedTtlSeconds: Long = 1L,
        allowedMaxTtlSeconds: Long = 5L,
    ): Boolean {
        if (length < DNS_HEADER_SIZE) return false
        val flagsHigh = packet[2].toInt() and 0xFF
        val isResponse = (flagsHigh and 0x80) != 0
        if (!isResponse) return false

        val rcode = packet[3].toInt() and 0x0F
        val qdCount = readUint16(packet, 4)
        val anCount = readUint16(packet, 6)
        val nsCount = readUint16(packet, 8)
        val arCount = readUint16(packet, 10)

        var pos = DNS_HEADER_SIZE
        for (i in 0 until qdCount) {
            pos = skipDnsName(packet, pos, length)
            if (pos < 0 || pos + 4 > length) return false
            pos += 4 // QTYPE + QCLASS
        }

        val totalRRs = anCount + nsCount + arCount
        if (totalRRs == 0) return true

        // First pass: collect RR TTL offsets and detect whether this response is a sinkhole block
        val ttlOffsets = IntArray(totalRRs)
        var ttlCount = 0
        var isSinkhole = (rcode == RCODE_NXDOMAIN || rcode == RCODE_REFUSED)

        for (i in 0 until totalRRs) {
            pos = skipDnsName(packet, pos, length)
            if (pos < 0 || pos + 10 > length) return false

            val type = readUint16(packet, pos)
            val ttlOffset = pos + 4
            val rdLength = readUint16(packet, pos + 8)
            val rdataOffset = pos + 10
            if (rdataOffset + rdLength > length) return false

            if (type != TYPE_OPT) {
                ttlOffsets[ttlCount++] = ttlOffset
                if (i < anCount) {
                    if (type == TYPE_A && rdLength == 4 && isZeroBytes(packet, rdataOffset, 4)) {
                        isSinkhole = true
                    } else if (type == TYPE_AAAA && rdLength == 16 && isZeroBytes(packet, rdataOffset, 16)) {
                        isSinkhole = true
                    }
                }
            }
            pos = rdataOffset + rdLength
        }

        val capTtl = if (isSinkhole) blockedTtlSeconds else allowedMaxTtlSeconds
        for (i in 0 until ttlCount) {
            val offset = ttlOffsets[i]
            val origTtl = readUint32(packet, offset)
            val newTtl = if (isSinkhole) {
                minOf(origTtl, capTtl).coerceAtLeast(if (capTtl > 0) 1L else 0L)
            } else {
                minOf(origTtl, capTtl)
            }
            if (newTtl != origTtl) {
                writeUint32(packet, offset, newTtl)
            }
        }

        return true
    }

    private fun skipDnsName(buf: ByteArray, start: Int, limit: Int): Int {
        var pos = start
        var steps = 0
        while (pos < limit && steps < 128) {
            val len = buf[pos].toInt() and 0xFF
            if (len == 0) return pos + 1
            if ((len and 0xC0) == 0xC0) {
                return if (pos + 2 <= limit) pos + 2 else -1
            }
            if ((len and 0xC0) != 0) return -1
            pos += 1 + len
            steps++
        }
        return -1
    }

    private fun isZeroBytes(buf: ByteArray, offset: Int, count: Int): Boolean {
        for (i in 0 until count) {
            if (buf[offset + i].toInt() != 0) return false
        }
        return true
    }

    private fun readUint16(buf: ByteArray, offset: Int): Int =
        ((buf[offset].toInt() and 0xFF) shl 8) or (buf[offset + 1].toInt() and 0xFF)

    private fun readUint32(buf: ByteArray, offset: Int): Long =
        ((buf[offset].toLong() and 0xFF) shl 24) or
            ((buf[offset + 1].toLong() and 0xFF) shl 16) or
            ((buf[offset + 2].toLong() and 0xFF) shl 8) or
            (buf[offset + 3].toLong() and 0xFF)

    private fun writeUint32(buf: ByteArray, offset: Int, value: Long) {
        buf[offset] = ((value ushr 24) and 0xFF).toByte()
        buf[offset + 1] = ((value ushr 16) and 0xFF).toByte()
        buf[offset + 2] = ((value ushr 8) and 0xFF).toByte()
        buf[offset + 3] = (value and 0xFF).toByte()
    }
}
