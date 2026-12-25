/*
 * Copyright © 2026 AykQ. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package org.amnezia.awg.split

import org.amnezia.awg.config.InetNetwork
import java.net.InetAddress

object LocalNetworks {
    private val PRIVATE_RANGES = listOf("10.0.0.0/8", "172.16.0.0/12", "192.168.0.0/16", "fc00::/7").map(InetNetwork::parse)

    fun routes(linkAddresses: List<InetNetwork>, allowedIps: List<InetNetwork>): List<String> {
        val tunnelNetworks = allowedIps.filter(::isPrivate)
        return linkAddresses
            // The access point picks the subnet: accepting a public one would let it pull internet traffic out of the tunnel.
            .filter(::isPrivate)
            .filter { link -> tunnelNetworks.none { contains(it, link.address) || contains(link, it.address) } }
            .map { "${masked(it).hostAddress}/${it.mask}" }
            .distinct()
    }

    fun contains(network: InetNetwork, address: InetAddress): Boolean {
        val a = network.address.address
        val b = address.address
        if (a.size != b.size) return false
        return (0 until network.mask).all { bit(a, it) == bit(b, it) }
    }

    private fun isPrivate(network: InetNetwork) =
        PRIVATE_RANGES.any { network.mask >= it.mask && contains(it, network.address) }

    private fun bit(bytes: ByteArray, index: Int) = (bytes[index / 8].toInt() shr (7 - index % 8)) and 1

    private fun masked(network: InetNetwork): InetAddress {
        val bytes = network.address.address
        for (i in network.mask until bytes.size * 8)
            bytes[i / 8] = (bytes[i / 8].toInt() and (1 shl (7 - i % 8)).inv()).toByte()
        return InetAddress.getByAddress(bytes)
    }
}
