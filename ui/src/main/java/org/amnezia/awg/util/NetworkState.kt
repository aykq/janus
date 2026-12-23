/*
 * Copyright © 2025 AmneziaWG. All Rights conneserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package org.amnezia.awg.util

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.ConnectivityManager.NetworkCallback
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET
import android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED
import android.net.NetworkCapabilities.TRANSPORT_CELLULAR
import android.net.NetworkCapabilities.TRANSPORT_WIFI
import android.net.NetworkRequest
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.core.content.getSystemService
import org.amnezia.awg.backend.UnderlyingNetwork
import kotlinx.coroutines.delay

private const val TAG = "AmneziaWG/NetworkState"
private const val BIND_NETWORK_RETRY_ATTEMPTS = 5

enum class NetworkType {
    NONE, WIFI, CELLULAR, OTHER
}

class NetworkState(
    private val context: Context,
    private val onNetworkChange: (NetworkType, NetworkType) -> Unit
) {
    private val tracker = NetworkTracker<Network>()
    private var isListenerBound = false

    private val handler: Handler by lazy {
        Handler(Looper.getMainLooper())
    }

    private val connectivityManager: ConnectivityManager by lazy {
        context.getSystemService<ConnectivityManager>()!!
    }

    private val networkRequest: NetworkRequest by lazy {
        NetworkRequest.Builder()
            .addCapability(NET_CAPABILITY_INTERNET)
            .addTransportType(TRANSPORT_WIFI)
            .addTransportType(TRANSPORT_CELLULAR)
            .build()
    }

    private val networkCallback: NetworkCallback by lazy {
        object : NetworkCallback() {
            override fun onAvailable(network: Network) {
                Log.d(TAG, "onAvailable: $network")
            }

            override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
                val networkType = getNetworkType(networkCapabilities)
                val isValidated = networkCapabilities.hasCapability(NET_CAPABILITY_VALIDATED)
                Log.d(TAG, "onCapabilitiesChanged: network=$network, type=$networkType, validated=$isValidated")
                // Older versions report every matching network here, not only the best one.
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) UnderlyingNetwork.setPreferred(network)
                tracker.onCapabilities(network, networkType, isValidated)?.let { (oldType, newType) ->
                    Log.d(TAG, "Network changed: $oldType -> $newType")
                    handler.post { onNetworkChange(oldType, newType) }
                }
            }

            private fun getNetworkType(capabilities: NetworkCapabilities): NetworkType {
                return when {
                    capabilities.hasTransport(TRANSPORT_WIFI) -> NetworkType.WIFI
                    capabilities.hasTransport(TRANSPORT_CELLULAR) -> NetworkType.CELLULAR
                    else -> NetworkType.OTHER
                }
            }

            override fun onLost(network: Network) {
                Log.d(TAG, "onLost: $network")
                tracker.onLost(network)?.let { oldType ->
                    UnderlyingNetwork.setPreferred(null)
                    Log.d(TAG, "Network lost: $oldType -> NONE")
                    handler.post { onNetworkChange(oldType, NetworkType.NONE) }
                }
            }
        }
    }

    suspend fun bindNetworkListener() {
        if (isListenerBound) {
            Log.d(TAG, "Network listener already bound")
            return
        }

        // Check if we have the required permission
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_NETWORK_STATE) != PackageManager.PERMISSION_GRANTED) {
            Log.e(TAG, "ACCESS_NETWORK_STATE permission not granted, cannot bind network listener")
            return
        }

        Log.i(TAG, "Binding network listener (SDK ${Build.VERSION.SDK_INT})")

        var attemptCount = 0
        while (true) {
            try {
                when {
                    Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> {
                        connectivityManager.registerBestMatchingNetworkCallback(networkRequest, networkCallback, handler)
                    }
                    Build.VERSION.SDK_INT >= Build.VERSION_CODES.O -> {
                        connectivityManager.registerNetworkCallback(networkRequest, networkCallback, handler)
                    }
                    else -> {
                        connectivityManager.registerNetworkCallback(networkRequest, networkCallback)
                    }
                }
                isListenerBound = true
                Log.i(TAG, "Network listener bound successfully")
                break
            } catch (e: SecurityException) {
                Log.e(TAG, "Failed to bind network listener: $e")
                // Android 11 bug: https://issuetracker.google.com/issues/175055271
                if (e.message?.startsWith("Package android does not belong to") == true) {
                    if (++attemptCount >= BIND_NETWORK_RETRY_ATTEMPTS) {
                        throw e
                    }
                    delay(1000)
                    continue
                } else {
                    throw e
                }
            } catch (e: Exception) {
                Log.e(TAG, "Failed to bind network listener", e)
                throw e
            }
        }
    }

    fun unbindNetworkListener() {
        if (!isListenerBound) {
            Log.d(TAG, "Network listener not bound, nothing to unbind")
            return
        }
        Log.d(TAG, "Unbind network listener")

        try {
            connectivityManager.unregisterNetworkCallback(networkCallback)
            Log.d(TAG, "Network listener unbound successfully")
        } catch (e: SecurityException) {
            Log.e(TAG, "SecurityException while unbinding network listener", e)
        } catch (e: IllegalArgumentException) {
            // Callback was not registered, ignore
            Log.w(TAG, "Callback was not registered", e)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to unbind network listener", e)
        }

        isListenerBound = false
        tracker.reset()
        UnderlyingNetwork.setPreferred(null)
    }

    fun getCurrentNetworkType(): NetworkType = tracker.type

    fun isConnected(): Boolean = tracker.validated && tracker.type != NetworkType.NONE
}

