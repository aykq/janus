/*
 * SPDX-License-Identifier: Apache-2.0
 */

package org.amnezia.awg.util

/**
 * Decides which network updates mean that running tunnels should reconnect.
 */
internal class NetworkTracker<N : Any> {
    private var network: N? = null
    private var lost = false
    var type = NetworkType.NONE
        private set
    var validated = false
        private set

    /** Returns the old and new type once a different network is usable, or null if nothing has to happen. */
    fun onCapabilities(newNetwork: N, newType: NetworkType, isValidated: Boolean): Pair<NetworkType, NetworkType>? {
        val first = network == null && !lost
        val changed = network != newNetwork || type != newType
        val oldType = type
        val becameValidated = isValidated && (changed || !validated)
        network = newNetwork
        type = newType
        validated = if (changed) isValidated else validated || isValidated
        lost = false
        return if (becameValidated && !first) oldType to newType else null
    }

    /** Returns the type of the lost network, or null if it was not the current one. */
    fun onLost(lostNetwork: N): NetworkType? {
        if (network != lostNetwork) return null
        val oldType = type
        network = null
        type = NetworkType.NONE
        validated = false
        lost = true
        return oldType
    }

    fun reset() {
        network = null
        type = NetworkType.NONE
        validated = false
        lost = false
    }
}
