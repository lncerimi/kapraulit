package com.kapraulit.tvremote.net

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

enum class NetState { LOCAL, CELLULAR_ONLY, NONE }

/** Tracks whether the phone is on a local network at all, and calls [onChange] when that changes. */
class NetworkMonitor(context: Context, private val onChange: (NetState) -> Unit) {
    private val cm = context.getSystemService(ConnectivityManager::class.java)
    private val _state = MutableStateFlow(current())
    val state: StateFlow<NetState> = _state

    init {
        cm.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) = publish()
            override fun onLost(network: Network) = publish()
            override fun onAvailable(network: Network) = publish()
        })
    }

    private fun publish() {
        val now = current()
        if (now != _state.value) {
            _state.value = now
            onChange(now)
        }
    }

    private fun current(): NetState {
        val caps = cm.getNetworkCapabilities(cm.activeNetwork ?: return NetState.NONE) ?: return NetState.NONE
        return when {
            isLocal(caps) -> NetState.LOCAL
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> NetState.CELLULAR_ONLY
            else -> NetState.NONE
        }
    }

    companion object {
        fun isLocal(caps: NetworkCapabilities?) = caps != null &&
            (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) || caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET))
    }
}
