package org.amnezia.awg.split

import org.amnezia.awg.config.InetNetwork
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalNetworksTest {
    private val everything = listOf("0.0.0.0/0", "::/0")

    private fun routes(vararg links: String, allowedIps: List<String> = everything) =
        LocalNetworks.routes(links.map(InetNetwork::parse), allowedIps.map(InetNetwork::parse))

    @Test
    fun privateSubnetsAreReducedToTheirNetworkAddress() {
        assertEquals(listOf("192.168.1.0/24"), routes("192.168.1.37/24"))
        assertEquals(listOf("172.20.16.0/20"), routes("172.20.30.4/20"))
        assertEquals(listOf("10.0.0.0/8"), routes("10.9.8.7/8"))
        assertEquals(listOf("fd12:3456:789a:1:0:0:0:0/64"), routes("fd12:3456:789a:1::5/64"))
    }

    @Test
    fun publicSubnetsStayInTheTunnel() {
        assertTrue(routes("8.8.8.20/24", "172.32.0.5/16", "100.64.3.2/10", "2a02:ff0::5/64").isEmpty())
    }

    @Test
    fun subnetsWiderThanAPrivateRangeStayInTheTunnel() {
        assertTrue(routes("192.168.1.5/8", "172.16.0.5/11", "10.0.0.5/7", "10.0.0.5/0", "fd00::1/0").isEmpty())
    }

    @Test
    fun linkLocalAddressesAreIgnored() {
        assertTrue(routes("fe80::1/64", "169.254.3.4/16").isEmpty())
    }

    @Test
    fun severalAddressesInOneSubnetGiveOneRoute() {
        assertEquals(listOf("fd00:0:0:0:0:0:0:0/64"), routes("fd00::5/64", "fd00::6/64"))
    }

    @Test
    fun privateNetworkBehindTheTunnelWins() {
        assertTrue(routes("192.168.1.37/24", allowedIps = everything + "192.168.1.0/24").isEmpty())
        assertTrue(routes("192.168.1.37/24", allowedIps = listOf("192.168.0.0/16")).isEmpty())
        assertTrue(routes("10.0.0.5/8", allowedIps = everything + "10.7.0.0/24").isEmpty())
        assertEquals(listOf("192.168.1.0/24"), routes("192.168.1.37/24", allowedIps = everything + "10.0.0.0/8"))
        assertEquals(listOf("192.168.1.0/24"), routes("192.168.1.37/24", allowedIps = listOf("0.0.0.0/1", "128.0.0.0/1")))
    }

    @Test
    fun containsComparesOnlyTheSameFamily() {
        val lan = InetNetwork.parse("10.0.0.0/8")
        assertTrue(LocalNetworks.contains(lan, InetNetwork.parse("10.2.0.1").address))
        assertFalse(LocalNetworks.contains(lan, InetNetwork.parse("11.2.0.1").address))
        assertFalse(LocalNetworks.contains(InetNetwork.parse("0.0.0.0/0"), InetNetwork.parse("fd00::1").address))
    }
}
