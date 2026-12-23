package org.amnezia.awg.util

import org.amnezia.awg.util.NetworkType.CELLULAR
import org.amnezia.awg.util.NetworkType.NONE
import org.amnezia.awg.util.NetworkType.WIFI
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NetworkTrackerTest {
    private val tracker = NetworkTracker<String>()

    @Test
    fun firstNetworkIsOnlyTheStartingPoint() {
        assertNull(tracker.onCapabilities("wifi", WIFI, true))
        assertNull(tracker.onCapabilities("wifi", WIFI, true))
        assertTrue(tracker.validated)
    }

    @Test
    fun switchingToAWorkingNetworkReconnects() {
        tracker.onCapabilities("wifi", WIFI, true)
        assertEquals(WIFI to CELLULAR, tracker.onCapabilities("cell", CELLULAR, true))
        assertNull(tracker.onCapabilities("cell", CELLULAR, true))
    }

    @Test
    fun aNetworkWithoutInternetWaitsUntilItWorks() {
        tracker.onCapabilities("wifi", WIFI, true)
        assertNull(tracker.onCapabilities("cell", CELLULAR, false))
        assertFalse(tracker.validated)
        assertEquals(CELLULAR to CELLULAR, tracker.onCapabilities("cell", CELLULAR, true))
    }

    @Test
    fun aWorkingNetworkAfterACompleteLossReconnects() {
        tracker.onCapabilities("wifi", WIFI, true)
        assertEquals(WIFI, tracker.onLost("wifi"))
        assertEquals(NONE to CELLULAR, tracker.onCapabilities("cell", CELLULAR, true))
    }

    @Test
    fun aNetworkThatStartsWorkingLaterAfterALossReconnects() {
        tracker.onCapabilities("wifi", WIFI, true)
        tracker.onLost("wifi")
        assertNull(tracker.onCapabilities("wifi2", WIFI, false))
        assertEquals(WIFI to WIFI, tracker.onCapabilities("wifi2", WIFI, true))
    }

    @Test
    fun losingAnotherNetworkChangesNothing() {
        tracker.onCapabilities("wifi", WIFI, true)
        assertNull(tracker.onLost("cell"))
        assertTrue(tracker.validated)
    }

    @Test
    fun aBriefValidationLossOnTheSameNetworkDoesNotReconnect() {
        tracker.onCapabilities("wifi", WIFI, true)
        assertNull(tracker.onCapabilities("wifi", WIFI, false))
        assertNull(tracker.onCapabilities("wifi", WIFI, true))
    }
}
