package com.codegeasse1.hikariadblock

import com.codegeasse1.hikariadblock.service.DnsPacketTtlRewriter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream

class DnsPacketTtlRewriterTest {

    private fun buildHeader(id: Int, flags: Int, qd: Int, an: Int, ns: Int, ar: Int): ByteArray =
        byteArrayOf(
            (id ushr 8).toByte(), (id and 0xFF).toByte(),
            (flags ushr 8).toByte(), (flags and 0xFF).toByte(),
            (qd ushr 8).toByte(), (qd and 0xFF).toByte(),
            (an ushr 8).toByte(), (an and 0xFF).toByte(),
            (ns ushr 8).toByte(), (ns and 0xFF).toByte(),
            (ar ushr 8).toByte(), (ar and 0xFF).toByte(),
        )

    private fun writeQName(out: ByteArrayOutputStream, domain: String) {
        for (label in domain.split('.')) {
            out.write(label.length)
            out.write(label.toByteArray(Charsets.US_ASCII))
        }
        out.write(0)
    }

    private fun writeUint16(out: ByteArrayOutputStream, v: Int) {
        out.write((v ushr 8) and 0xFF)
        out.write(v and 0xFF)
    }

    private fun writeUint32(out: ByteArrayOutputStream, v: Long) {
        out.write(((v ushr 24) and 0xFF).toInt())
        out.write(((v ushr 16) and 0xFF).toInt())
        out.write(((v ushr 8) and 0xFF).toInt())
        out.write((v and 0xFF).toInt())
    }

    private fun readUint32(buf: ByteArray, offset: Int): Long =
        ((buf[offset].toLong() and 0xFF) shl 24) or
            ((buf[offset + 1].toLong() and 0xFF) shl 16) or
            ((buf[offset + 2].toLong() and 0xFF) shl 8) or
            (buf[offset + 3].toLong() and 0xFF)

    @Test
    fun blockedZeroIpResponseHasTtlPatchedToOneSecond() {
        val out = ByteArrayOutputStream()
        out.write(buildHeader(0x1234, 0x8180, 1, 1, 0, 0))
        writeQName(out, "ads.example.com")
        writeUint16(out, 1) // A
        writeUint16(out, 1) // IN
        // Answer with compression pointer 0xC0 0x0C, TTL 300, A 0.0.0.0
        out.write(0xC0)
        out.write(0x0C)
        writeUint16(out, 1) // A
        writeUint16(out, 1) // IN
        val ttlOffset = out.size()
        writeUint32(out, 300L)
        writeUint16(out, 4)
        out.write(byteArrayOf(0, 0, 0, 0))

        val pkt = out.toByteArray()
        assertTrue(DnsPacketTtlRewriter.rewriteResponseTtl(pkt))
        assertEquals(1L, readUint32(pkt, ttlOffset))
    }

    @Test
    fun blockedZeroIpv6ResponseHasTtlPatchedToOneSecond() {
        val out = ByteArrayOutputStream()
        out.write(buildHeader(0x2222, 0x8180, 1, 1, 0, 0))
        writeQName(out, "ads.example.com")
        writeUint16(out, 28) // AAAA
        writeUint16(out, 1)  // IN
        out.write(0xC0)
        out.write(0x0C)
        writeUint16(out, 28)
        writeUint16(out, 1)
        val ttlOffset = out.size()
        writeUint32(out, 300L)
        writeUint16(out, 16)
        out.write(ByteArray(16)) // ::

        val pkt = out.toByteArray()
        assertTrue(DnsPacketTtlRewriter.rewriteResponseTtl(pkt))
        assertEquals(1L, readUint32(pkt, ttlOffset))
    }

    @Test
    fun nxdomainResponseCapsAuthoritySoaTtlToOneSecond() {
        val out = ByteArrayOutputStream()
        out.write(buildHeader(0x3333, 0x8183, 1, 0, 1, 0)) // RCODE=3 NXDOMAIN
        writeQName(out, "tracker.example.com")
        writeUint16(out, 1)
        writeUint16(out, 1)
        out.write(0xC0)
        out.write(0x0C)
        writeUint16(out, 6) // SOA
        writeUint16(out, 1)
        val ttlOffset = out.size()
        writeUint32(out, 300L)
        writeUint16(out, 4)
        out.write(byteArrayOf(1, 2, 3, 4))

        val pkt = out.toByteArray()
        assertTrue(DnsPacketTtlRewriter.rewriteResponseTtl(pkt))
        assertEquals(1L, readUint32(pkt, ttlOffset))
    }

    @Test
    fun allowedResponseCapsTtlAndPreservesOptRecord() {
        val out = ByteArrayOutputStream()
        out.write(buildHeader(0x4444, 0x8180, 1, 1, 0, 1))
        writeQName(out, "example.com")
        writeUint16(out, 1)
        writeUint16(out, 1)
        // Answer: 93.184.216.34 with TTL 3600
        out.write(0xC0)
        out.write(0x0C)
        writeUint16(out, 1)
        writeUint16(out, 1)
        val ansTtlOffset = out.size()
        writeUint32(out, 3600L)
        writeUint16(out, 4)
        out.write(byteArrayOf(93, 184.toByte(), 216.toByte(), 34))
        // Additional OPT (type 41) with extended RCODE/DO flags in TTL field
        out.write(0) // root name
        writeUint16(out, 41) // OPT
        writeUint16(out, 4096) // UDP payload size
        val optFlagsOffset = out.size()
        val optFlags = 0x00008000L // DO bit set
        writeUint32(out, optFlags)
        writeUint16(out, 0)

        val pkt = out.toByteArray()
        assertTrue(DnsPacketTtlRewriter.rewriteResponseTtl(pkt))
        assertEquals(5L, readUint32(pkt, ansTtlOffset))
        assertEquals(optFlags, readUint32(pkt, optFlagsOffset))
    }

    @Test
    fun dnsQueryIsNotModified() {
        val out = ByteArrayOutputStream()
        out.write(buildHeader(0x5555, 0x0100, 1, 0, 0, 0)) // QR=0
        writeQName(out, "example.com")
        writeUint16(out, 1)
        writeUint16(out, 1)
        val pkt = out.toByteArray()
        assertFalse(DnsPacketTtlRewriter.rewriteResponseTtl(pkt))
    }
}
