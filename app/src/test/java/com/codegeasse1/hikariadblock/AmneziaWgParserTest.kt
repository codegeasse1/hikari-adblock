package com.codegeasse1.hikariadblock

import com.codegeasse1.hikariadblock.data.entities.WireGuardConfig
import com.codegeasse1.hikariadblock.utils.WireGuardConfigParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.charset.StandardCharsets
import java.util.Base64

class AmneziaWgParserTest {

    @Test
    fun parsesAmneziaWgParametersAndSerializesFlatForGoEngine() {
        val rawConf = """
            [Interface]
            PrivateKey = AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=
            Address = 10.8.0.2/32
            DNS = 1.1.1.1
            Jc = 4
            Jmin = 40
            Jmax = 70
            S1 = 15
            S2 = 25
            S3 = 10
            S4 = 20
            H1 = 1029384756
            H2 = 1122334455
            H3 = 1234567890
            H4 = 1987654321
            HeaderProtectionKey = hpkey123
            RandomTrailers = on
            DisableCookies = true
            I1 = <b 0xc0000000>

            [Peer]
            PublicKey = BBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBB=
            Endpoint = 198.51.100.10:51820
            AllowedIPs = 0.0.0.0/0, ::/0
            PersistentKeepalive = 25
        """.trimIndent()

        val cfg = WireGuardConfigParser.parse(rawConf)
        assertTrue(cfg.isAmnezia)
        assertEquals(4, cfg.interfaceConfig.jc)
        assertEquals(40, cfg.interfaceConfig.jmin)
        assertEquals(70, cfg.interfaceConfig.jmax)
        assertEquals(15, cfg.interfaceConfig.s1)
        assertEquals(25, cfg.interfaceConfig.s2)
        assertEquals(10, cfg.interfaceConfig.s3)
        assertEquals(20, cfg.interfaceConfig.s4)
        assertEquals(1029384756L, cfg.interfaceConfig.h1)
        assertEquals(1987654321L, cfg.interfaceConfig.h4)
        assertEquals("hpkey123", cfg.interfaceConfig.headerProtectionKey)
        assertEquals(true, cfg.interfaceConfig.randomTrailers)
        assertEquals(true, cfg.interfaceConfig.disableCookies)
        assertEquals("<b 0xc0000000>", cfg.interfaceConfig.i1)

        val json = cfg.toJson()
        assertTrue(json.contains("\"jc\":4"))
        assertTrue(json.contains("\"h1\":1029384756"))
        val roundTrip = WireGuardConfig.fromJson(json)
        assertEquals(cfg, roundTrip)
    }

    @Test
    fun parsesVpnAndAwgBase64Uris() {
        val conf = """
            # My Amnezia Node
            [Interface]
            PrivateKey = AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=
            Address = 10.9.0.2/32
            Jc = 3
            Jmin = 10
            Jmax = 50
            S1 = 12
            S2 = 24
            H1 = 100
            H2 = 200
            H3 = 300
            H4 = 400

            [Peer]
            PublicKey = BBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBB=
            Endpoint = 203.0.113.5:51820
            AllowedIPs = 0.0.0.0/0
        """.trimIndent()
        val b64 = Base64.getEncoder().encodeToString(conf.toByteArray(StandardCharsets.UTF_8))
        val profile = WireGuardConfigParser.parseVpnUri("awg://$b64#Work%20AWG")
        assertEquals("Work AWG", profile.name)
        assertTrue(profile.config.isAmnezia)
        assertEquals(3, profile.config.interfaceConfig.jc)
        assertEquals(100L, profile.config.interfaceConfig.h1)
    }

    @Test
    fun standardWireGuardReportsIsAmneziaFalse() {
        val std = """
            [Interface]
            PrivateKey = AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=
            Address = 10.0.0.2/32

            [Peer]
            PublicKey = BBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBB=
            Endpoint = 203.0.113.5:51820
            AllowedIPs = 0.0.0.0/0
        """.trimIndent()
        val cfg = WireGuardConfigParser.parse(std)
        assertFalse(cfg.isAmnezia)
    }
}
