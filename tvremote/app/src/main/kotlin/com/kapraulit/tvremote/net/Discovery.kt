package com.kapraulit.tvremote.net

import android.content.Context
import android.net.ConnectivityManager
import android.net.wifi.WifiManager
import java.net.Inet4Address
import java.net.InetAddress
import java.util.concurrent.Executors
import javax.jmdns.JmDNS
import javax.jmdns.ServiceEvent
import javax.jmdns.ServiceListener
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

data class FoundDevice(val serviceName: String, val host: String, val port: Int, val bluetoothMac: String?)

/**
 * mDNS discovery of `_androidtvremote2._tcp` with jmDNS rather than NsdManager (flaky resolves,
 * callbacks on odd threads, listener leaks). Everything jmDNS does runs on one private thread,
 * and every failure is caught and turned into [status], so a bad network never blocks the UI.
 */
class Discovery(private val context: Context, private val log: (String) -> Unit) {
    private val worker = Executors.newSingleThreadExecutor { Thread(it, "mdns").apply { isDaemon = true } }
    private val _found = MutableStateFlow<Map<String, FoundDevice>>(emptyMap())
    val found: StateFlow<Map<String, FoundDevice>> = _found
    private val _status = MutableStateFlow("Not searching")
    val status: StateFlow<String> = _status

    private var jmdns: JmDNS? = null
    private var lock: WifiManager.MulticastLock? = null
    private var boundTo: InetAddress? = null

    /** Starts, or restarts if the phone's address changed. Safe to call repeatedly. */
    fun start() = worker.execute {
        val address = localIpv4()
        if (address == null) {
            stopNow()
            _status.value = "Not on Wi-Fi"
            return@execute
        }
        if (jmdns != null && address == boundTo) return@execute
        stopNow()
        try {
            lock = (context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager)
                .createMulticastLock("tvremote-mdns").apply { setReferenceCounted(false); acquire() }
            val dns = JmDNS.create(address, "tvremote-phone")
            dns.addServiceListener(TYPE, listener)
            jmdns = dns
            boundTo = address
            _status.value = "Searching on ${address.hostAddress}"
            log("discovery: listening for $TYPE on ${address.hostAddress}")
        } catch (e: Exception) {
            _status.value = "Discovery unavailable (${e.javaClass.simpleName}); add the device by IP"
            log("discovery: failed to start: $e")
            stopNow()
        }
    }

    fun stop() = worker.execute { stopNow(); _status.value = "Not searching" }

    private fun stopNow() {
        val dns = jmdns
        jmdns = null
        boundTo = null
        if (dns != null) runCatching { dns.removeServiceListener(TYPE, listener); dns.close() }
        runCatching { lock?.release() }
        lock = null
    }

    private val listener = object : ServiceListener {
        override fun serviceAdded(event: ServiceEvent) {
            log("discovery: saw \"${event.name}\", resolving")
            event.dns.requestServiceInfo(event.type, event.name, true)
        }

        override fun serviceRemoved(event: ServiceEvent) {
            log("discovery: \"${event.name}\" went away")
            _found.value = _found.value - event.name
        }

        override fun serviceResolved(event: ServiceEvent) {
            val info = event.info
            val ip = info.inet4Addresses.firstOrNull()?.hostAddress ?: return
            val device = FoundDevice(event.name, ip, info.port, info.getPropertyString("bt"))
            if (_found.value[event.name] != device) log("discovery: \"${event.name}\" at $ip:${info.port}")
            _found.value = _found.value + (event.name to device)
        }
    }

    private fun localIpv4(): InetAddress? {
        val cm = context.getSystemService(ConnectivityManager::class.java)
        val network = cm.activeNetwork ?: return null
        if (!NetworkMonitor.isLocal(cm.getNetworkCapabilities(network))) return null
        return cm.getLinkProperties(network)?.linkAddresses
            ?.map { it.address }
            ?.firstOrNull { it is Inet4Address && !it.isLoopbackAddress }
    }

    private companion object {
        const val TYPE = "_androidtvremote2._tcp.local."
    }
}
