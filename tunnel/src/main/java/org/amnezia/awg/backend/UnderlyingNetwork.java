/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.backend;

import android.annotation.SuppressLint;
import android.content.Context;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;

import org.amnezia.awg.util.NonNullForAll;

import androidx.annotation.Nullable;

/**
 * Finds the network below the VPN, which stays usable while the tunnel itself is dead.
 */
@NonNullForAll
public final class UnderlyingNetwork {
    private UnderlyingNetwork() {
    }

    @SuppressLint("MissingPermission")
    @Nullable
    public static Network find(final Context context) {
        final ConnectivityManager manager = (ConnectivityManager) context.getSystemService(Context.CONNECTIVITY_SERVICE);
        if (manager == null)
            return null;
        Network best = null;
        int bestScore = -1;
        for (final Network network : manager.getAllNetworks()) {
            final NetworkCapabilities caps = manager.getNetworkCapabilities(network);
            if (caps == null || caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
                    || !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    || !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_RESTRICTED))
                continue;
            final int score = (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) ? 2 : 0)
                    + (caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) ? 0 : 1);
            if (score > bestScore) {
                best = network;
                bestScore = score;
            }
        }
        return best;
    }
}
