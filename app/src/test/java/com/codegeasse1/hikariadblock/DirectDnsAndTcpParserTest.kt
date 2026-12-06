package com.codegeasse1.hikariadblock

import com.codegeasse1.hikariadblock.service.DirectDnsResolver
import com.codegeasse1.hikariadblock.service.LoopbackTcpProcParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.net.Inet4Address
import java.net.Inet6Address

class DirectDnsAndTcpParserTest {

    @Test
    fun buildDnsQueryEncodesHeaderAndLabels() {
        val q = DirectDnsResolver.buildDnsQuery(0x1234, "ads.example.com", 1)
        assertEquals(0x12, q[0].toInt() and 0xFF)
        assertEquals(0x34, q[1].toInt() and 0xFF)
        assertEquals(0x01, q[2].toInt() and 0xFF) // RD=1
        assertEquals(0x00, q[3].toInt() and 0xFF)
        assertEquals(1, ((q[4].toInt() and 0xFF) shl 8) or (q[5].toInt() and 0xFF)) // QDCOUNT=1
        // Labels start at offset 12: 3,"ads",7,"example",3,"com",0
        assertEquals(3, q[12].toInt() and 0xFF)
        assertEquals("ads", String(q, 13, 3, Charsets.US_ASCII))
        assertEquals(7, q[16].toInt() and 0xFF)
        assertEquals("example", String(q, 17, 7, Charsets.US_ASCII))
    }

    @Test
    fun parseDnsResponseExtractsIpsAndFiltersSinkholes() {
        val resp = buildMockDnsResponse(
            txId = 0x5678,
            rcode = 0,
            answers = listOf(
                1 to byteArrayOf(0, 0, 0, 0), // sinkhole should be ignored
                28 to byteArrayOf(0x26, 0x06, 0x47, 0x00, 0, 0, 0, 0, 0, 0, 0, 0, 0x68, 0x10, 0x01, 0x01),
                1 to byteArrayOf(93.toByte(), 184.toByte(), 216.toByte(), 34.toByte()),
            ),
        )
        val parsed = DirectDnsResolver.parseDnsResponse(resp, resp.size, 0x5678)
        assertEquals(2, parsed.size)
        // IPv4 sorted before IPv6
        assertTrue(parsed[0] is Inet4Address)
        assertEquals("93.184.216.34", parsed[0].hostAddress)
        assertTrue(parsed[1] is Inet6Address)
    }

    @Test
    fun parseDnsResponseRejectsMismatchedTxIdAndNxdomain() {
        val resp = buildMockDnsResponse(
            txId = 0x5678,
            rcode = 3,
            answers = listOf(1 to byteArrayOf(1, 2, 3, 4)),
        )
        assertTrue(DirectDnsResolver.parseDnsResponse(resp, resp.size, 0x5678).isEmpty())

        val ok = buildMockDnsResponse(
            txId = 0x5678,
            rcode = 0,
            answers = listOf(1 to byteArrayOf(1, 2, 3, 4)),
        )
        assertTrue(DirectDnsResolver.parseDnsResponse(ok, ok.size, 0x9999).isEmpty())
    }

    @Test
    fun loopbackProcParserMapsIpv4AndIpv6ClientsToUids() {
        val procOutput = """
              sl  local_address rem_address   st tx_queue rx_queue tr tm->when retrnsmt   uid  timeout inode
               0: 0100007F:46A0 00000000:0000 0A 00000000:00000000 00:00000000 00000000  10234        0 111
               1: 0100007F:9A2B 0100007F:46A0 01 00000000:00000000 00:00000000 00000000  10185        0 222
               2: 0000000000000000FFFF00000100007F:A010 0000000000000000FFFF00000100007F:46A0 01 00000000:00000000 00:00000000 00000000  10210        0 333
               3: 0100007F:9A2C 08080808:01BB 01 00000000:00000000 00:00000000 00000000  10185        0 444
               4: 00000000000000000000000001000000:B001 00000000000000000000000001000000:46A0 01 00000000:00000000 00:00000000 00000000  10301        0 555
        """.trimIndent()

        val mapped = LoopbackTcpProcParser.parseClientPortUids(procOutput, proxyPort = 18080)
        assertEquals(3, mapped.size)
        assertEquals(10185, mapped[0x9A2B])
        assertEquals(10210, mapped[0xA010])
        assertEquals(10301, mapped[0xB001])
    }

    private fun buildMockDnsResponse(
        txId: Int,
        rcode: Int,
        answers: List<Pair<Int, ByteArray>>,
    ): ByteArray {
        val out = ByteArrayOutputStream()
        out.write((txId ushr 8) and 0xFF)
        out.write(txId and 0xFF)
        out.write(0x81) // QR=1, RD=1
        out.write(0x80 or (rcode and 0x0F))
        out.write(0); out.write(1) // QDCOUNT=1
        out.write(0); out.write(answers.size) // ANCOUNT
        out.write(0); out.write(0)
        out.write(0); out.write(0)
        // Question: "a.com" A IN
        out.write(1); out.write('a'.code)
        out.write(3); out.write("com".toByteArray(Charsets.US_ASCII))
        out.write(0)
        out.write(0); out.write(1)
        out.write(0); out.write(1)
        for ((type, rdata) in answers) {
            out.write(0xC0); out.write(0x0C) // name ptr
            out.write(0); out.write(type)
            out.write(0); out.write(1) // CLASS IN
            out.write(0); out.write(0); out.write(0); out.write(60) // TTL 60
            out.write((rdata.size ushr 8) and 0xFF)
            out.write(rdata.size and 0xFF)
            out.write(rdata)
        }
        return out.toByteArray()
    }
}
