package ru.charikov.ytmcar.vless

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Handler
import android.os.Looper

/**
 * Pure-Kotlin debounce & transition helper for network flapping in car environments
 * (tunnels, underground parking, Wi-Fi -> phone hotspot / 4G handoffs).
 */
class NetworkDebouncePolicy(
    private val settleWindowMs: Long = 1_800L
) {
    var hadNetworkLoss: Boolean = false
        private set
    var lastNetworkKey: String? = null
        private set
    var lastEventMs: Long = 0L
        private set
    var pendingReason: String? = null
        private set

    fun onNetworkLost(nowMs: Long) {
        hadNetworkLoss = true
        lastEventMs = nowMs
        pendingReason = null
    }

    /** Returns true if a debounced recovery should be scheduled for this transition. */
    fun onNetworkAvailable(networkKey: String, nowMs: Long): Boolean {
        val prev = lastNetworkKey
        if (prev == null) {
            lastNetworkKey = networkKey
            if (!hadNetworkLoss) {
                lastEventMs = nowMs
                return false
            }
        }
        val reason = when {
            hadNetworkLoss -> "Сеть восстановлена (" + networkKey + ")"
            prev != null && prev != networkKey -> "Смена сети: " + prev + " -> " + networkKey
            else -> return false
        }
        lastNetworkKey = networkKey
        lastEventMs = nowMs
        hadNetworkLoss = false
        pendingReason = reason
        return true
    }

    fun consumeIfSettled(nowMs: Long): String? {
        val reason = pendingReason ?: return null
        if (nowMs - lastEventMs < settleWindowMs) return null
        pendingReason = null
        return reason
    }
}

/**
 * Watches Android ConnectivityManager for network drops, recoveries, and Wi-Fi <-> Cellular switches,
 * debouncing rapid flaps before notifying the host activity.
 */
class NetworkRecoveryManager(
    context: Context,
    private val settleWindowMs: Long = 1_800L,
    private val onNetworkLostUi: () -> Unit,
    private val onNetworkRecoveredUi: (reason: String) -> Unit
) {
    private val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
    private val mainHandler = Handler(Looper.getMainLooper())
    private val policy = NetworkDebouncePolicy(settleWindowMs)
    private var registered = false

    private val fireRunnable = Runnable {
        val reason = policy.consumeIfSettled(System.currentTimeMillis()) ?: return@Runnable
        onNetworkRecoveredUi(reason)
    }

    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            val caps = cm?.getNetworkCapabilities(network)
            val label = describeNetwork(network, caps)
            mainHandler.post {
                if (policy.onNetworkAvailable(label, System.currentTimeMillis())) {
                    mainHandler.removeCallbacks(fireRunnable)
                    mainHandler.postDelayed(fireRunnable, settleWindowMs)
                }
            }
        }

        override fun onLost(network: Network) {
            mainHandler.post {
                val active = cm?.activeNetwork
                if (active == null || active == network) {
                    policy.onNetworkLost(System.currentTimeMillis())
                    mainHandler.removeCallbacks(fireRunnable)
                    onNetworkLostUi()
                }
            }
        }

        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
            if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) return
            val label = describeNetwork(network, caps)
            mainHandler.post {
                if (policy.onNetworkAvailable(label, System.currentTimeMillis())) {
                    mainHandler.removeCallbacks(fireRunnable)
                    mainHandler.postDelayed(fireRunnable, settleWindowMs)
                }
            }
        }
    }

    fun start() {
        if (registered || cm == null) return
        try {
            cm.registerDefaultNetworkCallback(callback)
            registered = true
        } catch (_: Throwable) {}
    }

    fun stop() {
        mainHandler.removeCallbacksAndMessages(null)
        if (!registered || cm == null) return
        try {
            cm.unregisterNetworkCallback(callback)
        } catch (_: Throwable) {}
        registered = false
    }

    private fun describeNetwork(network: Network, caps: NetworkCapabilities?): String {
        val transport = when {
            caps == null -> "net"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "Wi-Fi"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "4G/LTE"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "Ethernet"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> return policy.lastNetworkKey ?: "VPN"
            else -> "Net"
        }
        return transport + "#" + network.networkHandle
    }
}
