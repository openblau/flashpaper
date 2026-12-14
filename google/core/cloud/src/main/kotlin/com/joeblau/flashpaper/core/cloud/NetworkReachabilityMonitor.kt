package com.joeblau.flashpaper.core.cloud

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import com.joeblau.flashpaper.core.model.ReachabilityMonitor
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 1:1 mirror of Apple's `ReachabilityStatus` (`apple/Flashpaper/Types/World/Reachability/Reachability.swift`).
 */
enum class ReachabilityStatus {
    UNKNOWN,
    OFFLINE,
    ONLINE_WIFI,
    ONLINE_CELLULAR,
    ;

    val isOnline: Boolean
        get() = this == ONLINE_WIFI || this == ONLINE_CELLULAR
}

/**
 * Android [ConnectivityManager.NetworkCallback] implementation of [ReachabilityMonitor]
 * mirroring Apple's `NWPathMonitor`-based `Reachability.swift`.
 *
 * Gracefully degrades in JVM unit tests or restricted contexts when [ConnectivityManager]
 * is unavailable, defaulting to `isOnline = true` until explicitly updated.
 */
class NetworkReachabilityMonitor(
    context: Context? = null,
    initialOnline: Boolean = true,
    private val onStatusTransition: ((previous: ReachabilityStatus, current: ReachabilityStatus) -> Unit)? = null,
) : ReachabilityMonitor {

    private val connectivityManager: ConnectivityManager? = runCatching {
        context?.applicationContext?.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
    }.getOrNull()

    private val initialStatus = resolveInitialStatus(connectivityManager, initialOnline)
    private val _status = MutableStateFlow(initialStatus)
    val status: StateFlow<ReachabilityStatus> = _status.asStateFlow()

    private val _isOnline = MutableStateFlow(initialStatus != ReachabilityStatus.OFFLINE)
    override val isOnline: StateFlow<Boolean> = _isOnline.asStateFlow()

    private val registered = AtomicBoolean(false)

    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            refreshFromSystem()
        }

        override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
            updateStatus(classifyCapabilities(networkCapabilities))
        }

        override fun onLost(network: Network) {
            refreshFromSystem()
        }

        override fun onUnavailable() {
            updateStatus(ReachabilityStatus.OFFLINE)
        }
    }

    init {
        if (connectivityManager != null) {
            // initialStatus was just resolved above; avoid duplicating the ConnectivityManager IPC.
            startInternal(refreshImmediately = false)
        }
    }

    fun start() {
        startInternal(refreshImmediately = true)
    }

    private fun startInternal(refreshImmediately: Boolean) {
        val cm = connectivityManager ?: return
        if (!registered.compareAndSet(false, true)) return
        runCatching {
            cm.registerDefaultNetworkCallback(networkCallback)
            if (refreshImmediately) {
                refreshFromSystem()
            }
        }.onFailure { error ->
            registered.set(false)
            FirebaseRuntime.safeLogWarn(TAG, "Unable to register ConnectivityManager callback: ${error.message}")
        }
    }

    fun stop() {
        val cm = connectivityManager ?: return
        if (!registered.compareAndSet(true, false)) return
        runCatching {
            cm.unregisterNetworkCallback(networkCallback)
        }
    }

    /**
     * Re-evaluates the active network capabilities synchronously.
     */
    fun refreshFromSystem() {
        val cm = connectivityManager ?: return
        val next = runCatching {
            val active = cm.activeNetwork
            val caps = if (active != null) cm.getNetworkCapabilities(active) else null
            classifyCapabilities(caps)
        }.getOrElse { ReachabilityStatus.UNKNOWN }
        updateStatus(next)
    }

    /**
     * Test & offline-simulation hook to drive exact reachability transitions deterministically.
     */
    fun setStatusForTesting(nextStatus: ReachabilityStatus) {
        updateStatus(nextStatus)
    }

    fun setOnlineForTesting(online: Boolean) {
        updateStatus(if (online) ReachabilityStatus.ONLINE_WIFI else ReachabilityStatus.OFFLINE)
    }

    private fun updateStatus(next: ReachabilityStatus) {
        val previous = _status.value
        if (previous == next) return
        _status.value = next
        _isOnline.value = next != ReachabilityStatus.OFFLINE
        onStatusTransition?.invoke(previous, next)
    }

    companion object {
        private const val TAG = "NetworkReachability"

        internal fun classifyCapabilities(caps: NetworkCapabilities?): ReachabilityStatus {
            if (caps == null) return ReachabilityStatus.OFFLINE
            val hasInternet = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            val isValidated = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
            if (!hasInternet) return ReachabilityStatus.OFFLINE
            // Treat unvalidated networks with active transport as online unless clearly absent;
            // if validated or Wi-Fi/cellular/ethernet present, classify transport type.
            if (!isValidated &&
                !caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
                !caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) &&
                !caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
            ) {
                return ReachabilityStatus.OFFLINE
            }
            return if (caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) &&
                !caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
            ) {
                ReachabilityStatus.ONLINE_CELLULAR
            } else {
                ReachabilityStatus.ONLINE_WIFI
            }
        }

        private fun resolveInitialStatus(
            cm: ConnectivityManager?,
            fallbackOnline: Boolean,
        ): ReachabilityStatus {
            if (cm == null) {
                return if (fallbackOnline) ReachabilityStatus.ONLINE_WIFI else ReachabilityStatus.OFFLINE
            }
            return runCatching {
                val active = cm.activeNetwork
                if (active == null) {
                    if (fallbackOnline) ReachabilityStatus.UNKNOWN else ReachabilityStatus.OFFLINE
                } else {
                    classifyCapabilities(cm.getNetworkCapabilities(active))
                }
            }.getOrElse {
                if (fallbackOnline) ReachabilityStatus.ONLINE_WIFI else ReachabilityStatus.OFFLINE
            }
        }
    }
}
