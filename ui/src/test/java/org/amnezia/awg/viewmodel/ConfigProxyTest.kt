package org.amnezia.awg.viewmodel

import org.amnezia.awg.config.Config
import org.amnezia.awg.config.InetNetwork
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Ignore
import org.junit.Test
import java.io.BufferedReader
import java.io.StringReader

class ConfigProxyTest {
    private val private = "TFlmmEUC7V7VtiDYLKsbP5rySTKLIZq1yn8lMqK83wo="
    private val public = "vBN7qyUTb5lJtWYJ8LhbPio1Z4RcyBPGnqFBGn6O6Qg="
    private val other = "AQIDBAUGBwgJCgsMDQ4PEBESExQVFhcYGRobHB0eHyA="

    private fun parse(text: String) = Config.parse(BufferedReader(StringReader(text)))

    private fun config(dns: String, allowed: String = "0.0.0.0/0, ::/0", extra: String = "") = parse(
        "[Interface]\nPrivateKey = $private\nDNS = $dns\n$extra\n[Peer]\nPublicKey = $public\nAllowedIPs = $allowed\n"
    )

    @Test
    fun openingAndSavingInTheEditorChangesNothing() {
        val settings = listOf(
            "Address = 10.0.0.2/32", "ListenPort = 51820", "MTU = 1380", "Jc = 4", "Jmin = 40", "Jmax = 70",
            "S1 = 11", "S2 = 12", "S3 = 13", "S4 = 14", "H1 = 101", "H2 = 102", "H3 = 103", "H4 = 104",
            "I1 = a", "I2 = b", "I3 = c", "I4 = d", "I5 = e", "HeaderProtectionKey = $other",
            "ContentPaddingAddition = 1-9", "RekeyAfterTime = 120", "RekeyTimeout = 5", "RejectAfterTime = 180",
            "KeepaliveTimeout = 10", "MaxHandshakeAttempts = 18", "RandomTrailers = on", "DisableCookies = off",
        ).joinToString("\n")
        for (apps in listOf("ExcludedApplications = org.a, org.b", "IncludedApplications = org.c")) {
            val original = parse(
                "[Interface]\nPrivateKey = $private\nDNS = 10.0.0.1, corp.example\n$settings\n$apps\n" +
                    "[Peer]\nPublicKey = $public\nPreSharedKey = $other\nPersistentKeepalive = 25\n" +
                    "Endpoint = 192.0.2.1:51820\nAllowedIPs = 0.0.0.0/0\n" +
                    "[Peer]\nPublicKey = $other\nAllowedIPs = 10.9.0.0/16\n"
            )
            val saved = ConfigProxy(original).resolve()
            assertEquals(original.toAwgQuickString(), saved.toAwgQuickString())
            assertEquals(original.toAwgUserspaceString(), saved.toAwgUserspaceString())
        }
    }

    @Test
    fun excludingPrivateIpsRoutesPublicNetworksAndTunnelDns() {
        val proxy = ConfigProxy(config("10.0.0.1"))
        val peer = proxy.peers[0]
        assertTrue(peer.isAbleToExcludePrivateIps)
        peer.setExcludingPrivateIps(true)
        val routes = proxy.resolve().peers[0].allowedIps
        assertFalse(InetNetwork.parse("0.0.0.0/0") in routes)
        assertFalse(InetNetwork.parse("192.168.0.0/16") in routes)
        assertTrue(InetNetwork.parse("128.0.0.0/3") in routes)
        assertTrue(InetNetwork.parse("10.0.0.1/32") in routes)
        assertTrue(InetNetwork.parse("::/0") in routes)

        proxy.`interface`.dnsServers = "10.0.0.53"
        val changed = proxy.resolve().peers[0].allowedIps
        assertTrue(InetNetwork.parse("10.0.0.53/32") in changed)
        assertFalse(InetNetwork.parse("10.0.0.1/32") in changed)

        peer.setExcludingPrivateIps(false)
        assertEquals(
            setOf(InetNetwork.parse("0.0.0.0/0"), InetNetwork.parse("::/0")),
            proxy.resolve().peers[0].allowedIps
        )
    }

    @Test
    fun privateIpExclusionIsOfferedOnlyForASinglePeer() {
        val proxy = ConfigProxy(config("10.0.0.1"))
        proxy.addPeer()
        assertFalse(proxy.peers[0].isAbleToExcludePrivateIps)
    }

    @Ignore("BUG: without a DNS line '/32' is added to AllowedIPs and the config cannot be saved")
    @Test
    fun excludingPrivateIpsWorksWithoutDns() {
        val proxy = ConfigProxy(parse("[Interface]\nPrivateKey = $private\n[Peer]\nPublicKey = $public\nAllowedIPs = 0.0.0.0/0\n"))
        proxy.peers[0].setExcludingPrivateIps(true)
        proxy.resolve()
    }

    @Ignore("BUG: a DNS search domain becomes 'corp.example/32' in AllowedIPs and the config cannot be saved")
    @Test
    fun excludingPrivateIpsWorksWithADnsSearchDomain() {
        val proxy = ConfigProxy(config("10.0.0.1, corp.example"))
        proxy.peers[0].setExcludingPrivateIps(true)
        proxy.resolve()
    }
}
