package org.amnezia.awg.split

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SplitInputTest {
    @Test
    fun typedSitesAreReducedToAHostOrNetwork() {
        mapOf(
            "  HTTPS://Example.COM/path?q=1#f " to "example.com",
            "user:pw@example.com:8443" to "example.com",
            "*.example.com" to "example.com",
            "example.com." to "example.com",
            "example.com?x" to "example.com",
            "10.1.2.0/24" to "10.1.2.0/24",
            "203.0.113.7" to "203.0.113.7/32",
            "http://203.0.113.7/login" to "203.0.113.7/32",
        ).forEach { (raw, expected) -> assertEquals(raw, expected, SplitStore.normalize(raw)) }
    }

    @Test
    fun unusableInputIsRefused() {
        for (raw in listOf("", "   ", "localhost", "https://[2001:db8::1]/", "exa_mple.com", "-a.com", "a..com"))
            assertNull(raw, SplitStore.normalize(raw))
    }

    @Test
    fun disabledSplitTunnelIgnoresIncludeMode() {
        val plan = SplitPlanner.plan(
            SplitPlanner.Input(
                enabled = false,
                appsMode = SplitMode.INCLUDE,
                apps = setOf("org.a"),
                sitesMode = SplitMode.INCLUDE,
                siteNetworks = listOf("10.1.2.0/24"),
                resolved = emptyMap(),
                bypassIps = emptyList(),
                dnsServers = listOf("10.2.0.1"),
                privateDnsIps = emptyList(),
                localNetworks = emptyList(),
                ownPackage = "tr.aykq.janus",
                isInstalled = { true },
            )
        )
        assertNull(plan.includedRoutes)
        assertEquals(emptySet<String>(), plan.includedApps)
        assertEquals(emptyList<String>(), plan.excludedRoutes)
    }
}
