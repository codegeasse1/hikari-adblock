package com.codegeasse1.hikariadblock

import com.codegeasse1.hikariadblock.service.VpnRouteHelper
import com.codegeasse1.hikariadblock.ui.httpsfiltering.PwaPackageDetector
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GithubIssuesFixTest {

    @Test
    fun detectsChromeEdgeAndSamsungWebApkPwas() {
        assertTrue(PwaPackageDetector.isWebApkPackage("org.chromium.webapk.a91f3b2c1"))
        assertTrue(PwaPackageDetector.isWebApkPackage("com.sec.android.app.sbrowser.webapk.123"))
        assertTrue(
            PwaPackageDetector.isWebApkPackage(
                "com.example.customwrapper",
                listOf("org.chromium.webapk.shell_apk.runtimeHost", "org.chromium.webapk.shell_apk.startUrl"),
            )
        )
        assertFalse(PwaPackageDetector.isWebApkPackage("com.banking.app"))
        assertFalse(PwaPackageDetector.isWebApkPackage("com.whatsapp"))

        assertEquals(
            "com.android.chrome",
            PwaPackageDetector.resolveRuntimeHost("com.android.chrome", "org.chromium.webapk.a1")
        )
        assertEquals(
            "com.sec.android.app.sbrowser",
            PwaPackageDetector.resolveRuntimeHost(null, "com.sec.android.app.sbrowser.webapk.xyz")
        )
        assertNull(PwaPackageDetector.resolveRuntimeHost(null, "org.chromium.webapk.a1"))
    }

    @Test
    fun publicIpv4RoutesExcludeLanAndCoverPublicIpsCleanly() {
        val routes = VpnRouteHelper.publicIpv4RoutesExcludingLan()
        assertTrue(routes.isNotEmpty())

        // Helper to test if an IPv4 string matches any returned CIDR
        fun matchesRoutes(ip: String): Boolean {
            val target = ipToUInt(ip)
            return routes.any { cidr ->
                val net = ipToUInt(cidr.address)
                val mask = if (cidr.prefixLength == 0) 0L else (-1L shl (32 - cidr.prefixLength)) and 0xFFFFFFFFL
                (target and mask) == (net and mask)
            }
        }

        // Private / LAN / router / multicast IPs MUST be excluded (no 100% LAN ping loss)
        assertFalse(matchesRoutes("192.168.1.1"))
        assertFalse(matchesRoutes("192.168.0.254"))
        assertFalse(matchesRoutes("10.0.0.1"))
        assertFalse(matchesRoutes("10.20.30.40"))
        assertFalse(matchesRoutes("172.16.0.1"))
        assertFalse(matchesRoutes("172.31.255.254"))
        assertFalse(matchesRoutes("169.254.1.1"))
        assertFalse(matchesRoutes("127.0.0.1"))
        assertFalse(matchesRoutes("224.0.0.1"))

        // Public internet IPs MUST still be covered
        assertTrue(matchesRoutes("1.1.1.1"))
        assertTrue(matchesRoutes("8.8.8.8"))
        assertTrue(matchesRoutes("9.9.9.9"))
        assertTrue(matchesRoutes("94.140.14.14"))
        assertTrue(matchesRoutes("142.250.190.78"))
        assertTrue(matchesRoutes("172.32.0.1"))
        assertTrue(matchesRoutes("192.169.0.1"))
    }

    private fun ipToUInt(ip: String): Long {
        val parts = ip.split('.')
        var res = 0L
        for (p in parts) res = (res shl 8) or (p.toLong() and 0xFFL)
        return res
    }
}
