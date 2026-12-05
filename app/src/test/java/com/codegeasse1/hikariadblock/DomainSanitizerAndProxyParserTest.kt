package com.codegeasse1.hikariadblock

import com.codegeasse1.hikariadblock.service.HttpProxyRequestParser
import com.codegeasse1.hikariadblock.utils.DomainSanitizer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DomainSanitizerAndProxyParserTest {

    @Test
    fun sanitizesUrlsAndAdblockRules() {
        assertEquals("ads.example.com", DomainSanitizer.sanitizeDomain("https://Ads.Example.com/banner?id=1#top"))
        assertEquals("example.com", DomainSanitizer.sanitizeDomain("http://user:pass@example.com:8080/index.html"))
        assertEquals("tracker.net", DomainSanitizer.sanitizeDomain("||tracker.net^"))
        assertEquals("allowed.org", DomainSanitizer.sanitizeDomain("@@||allowed.org^"))
        assertEquals("*.ads.test.io", DomainSanitizer.sanitizeDomain("*.ads.test.io."))
        assertEquals("", DomainSanitizer.sanitizeDomain("   "))
        assertEquals("", DomainSanitizer.sanitizeDomain("not a domain!"))
    }

    @Test
    fun parsesConnectRequest() {
        val parsed = HttpProxyRequestParser.parseHeaderText(
            "CONNECT doubleclick.net:443 HTTP/1.1\r\nHost: doubleclick.net:443\r\n\r\n"
        )
        assertNotNull(parsed)
        assertTrue(parsed!!.isConnect)
        assertEquals("doubleclick.net", parsed.host)
        assertEquals(443, parsed.port)
    }

    @Test
    fun parsesIpv6ConnectRequest() {
        val parsed = HttpProxyRequestParser.parseHeaderText(
            "CONNECT [2001:db8::1]:8443 HTTP/1.1\r\n\r\n"
        )
        assertNotNull(parsed)
        assertTrue(parsed!!.isConnect)
        assertEquals("2001:db8::1", parsed.host)
        assertEquals(8443, parsed.port)
    }

    @Test
    fun rewritesPlainHttpProxyRequestAndForcesConnectionClose() {
        val parsed = HttpProxyRequestParser.parseHeaderText(
            "GET http://example.org:8080/ads/js?a=1 HTTP/1.1\r\n" +
                "Host: example.org:8080\r\n" +
                "Proxy-Connection: keep-alive\r\n" +
                "User-Agent: Test\r\n\r\n"
        )
        assertNotNull(parsed)
        assertFalse(parsed!!.isConnect)
        assertEquals("example.org", parsed.host)
        assertEquals(8080, parsed.port)
        val forwarded = String(parsed.forwardedHeaderBytes, Charsets.ISO_8859_1)
        assertTrue(forwarded.startsWith("GET /ads/js?a=1 HTTP/1.1\r\n"))
        assertFalse(forwarded.contains("Proxy-Connection"))
        assertTrue(forwarded.contains("Connection: close\r\n"))
    }

    @Test
    fun rejectsEmptyRequest() {
        assertNull(HttpProxyRequestParser.parseHeaderText("\r\n"))
    }
}
