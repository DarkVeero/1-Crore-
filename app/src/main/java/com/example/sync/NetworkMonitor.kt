package com.example.sync

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.distinctUntilChanged

object NetworkMonitor {
    // FIX: INTERNET capability only — do NOT require VALIDATED. A working
    // connection often has INTERNET but is not yet VALIDATED; gating on
    // VALIDATED made the app report "offline" and never sync.
    private fun hasInternet(caps: NetworkCapabilities?): Boolean {
        if (caps == null) return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    private fun isActiveNetworkOnline(cm: ConnectivityManager): Boolean {
        val network = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(network) ?: return false
        return hasInternet(caps)
    }

    fun isCurrentlyOnline(context: Context): Boolean {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return false
        return isActiveNetworkOnline(cm)
    }

    // hasNetworkConnection reports ANY interface with INTERNET capability - not
    // necessarily the active/default route. Prefer isCurrentlyOnline for sync gating.
    fun hasNetworkConnection(context: Context): Boolean {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return false
        val activeCaps = cm.activeNetwork?.let { cm.getNetworkCapabilities(it) }
        if (activeCaps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true) {
            return true
        }
        @Suppress("DEPRECATION")
        val allNetworks = runCatching { cm.allNetworks }.getOrNull().orEmpty()
        return allNetworks.any { net ->
            cm.getNetworkCapabilities(net)
                ?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
        }
    }

    /**
     * Round 10 Area A P3-4: the event network's own state counts
     * only when it IS the active/default network (or none is
     * active yet — it is becoming the default); otherwise the
     * active network's state is the answer, whatever happened to
     * the event network. A null [eventOnline] (capabilities not
     * yet readable) falls back to the active state.
     */
    internal fun resolveCallbackOnline(
        eventIsActiveOrNoActive: Boolean,
        eventOnline: Boolean?,
        activeOnline: Boolean
    ): Boolean =
        if (eventIsActiveOrNoActive && eventOnline != null) {
            eventOnline
        } else {
            activeOnline
        }

    /**
     * Round 13 Area A P3-7: registerNetworkCallback can throw
     * (SecurityException / callback limit) — unguarded, it
     * crashed the collector. Returns false on failure; the
     * caller falls back to the last known state.
     */
    internal fun tryRegisterNetworkCallback(
        register: () -> Unit
    ): Boolean = try {
        register()
        true
    } catch (_: Exception) {
        false
    }

    fun observeOnline(context: Context): Flow<Boolean> = callbackFlow {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        if (cm == null) {
            trySend(false)
            close()
            return@callbackFlow
        }

        val lastKnownOnline = isActiveNetworkOnline(cm)
        trySend(lastKnownOnline)

        val callback = object : ConnectivityManager.NetworkCallback() {
            // Round 10 Area A P3-4: only the active/default
            // network drives the state, in every callback.
            // onLost used to emit false unconditionally (losing a
            // non-active network while Wi-Fi was up flipped the
            // app offline), and onAvailable reported a non-active
            // network's capability as the device state.
            override fun onAvailable(network: Network) {
                val caps = cm.getNetworkCapabilities(network)
                trySend(
                    resolveCallbackOnline(
                        eventIsActiveOrNoActive =
                            cm.activeNetwork.let { it == null || it == network },
                        eventOnline = caps?.let { hasInternet(it) },
                        activeOnline = isActiveNetworkOnline(cm)
                    )
                )
            }

            override fun onLost(network: Network) {
                trySend(
                    resolveCallbackOnline(
                        eventIsActiveOrNoActive =
                            cm.activeNetwork.let { it == null || it == network },
                        eventOnline = false,
                        activeOnline = isActiveNetworkOnline(cm)
                    )
                )
            }

            override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
                trySend(
                    resolveCallbackOnline(
                        eventIsActiveOrNoActive =
                            cm.activeNetwork.let { it == null || it == network },
                        eventOnline = hasInternet(networkCapabilities),
                        activeOnline = isActiveNetworkOnline(cm)
                    )
                )
            }
        }

        val request = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()
        // P3-7: registration failure falls back to the last
        // known state instead of crashing the collector. The
        // flow closes with that value; direct
        // isCurrentlyOnline checks still gate every sync.
        val registered = tryRegisterNetworkCallback {
            cm.registerNetworkCallback(request, callback)
        }
        if (!registered) {
            trySend(lastKnownOnline)
            close()
            return@callbackFlow
        }

        awaitClose {
            try {
                cm.unregisterNetworkCallback(callback)
            } catch (_: Exception) {
            }
        }
    }.distinctUntilChanged()
}
