package com.kapraulit.tvremote.net

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkAddress
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import javax.jmdns.JmDNS
import javax.jmdns.ServiceEvent
import javax.jmdns.ServiceListener
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

enum class Source { MDNS, NSD, SCAN }

/**
 * A device seen on the network. [serviceName] is the mDNS instance name when known (it lets us
 * find the device again after a DHCP change); a device found only by the port scan has none.
 */
data class FoundDevice(val serviceName: String?, val host: String, val port: Int, val source: Source) {
    val key: String get() = serviceName ?: "ip:$host"
    val displayName: String get() = serviceName ?: "Android TV device at $host"
}

/**
 * Three independent ways to find devices, merged, because any one of them can fail on a
 * given phone or router:
 *  1. jmDNS (our own multicast listener),
 *  2. Android's NsdManager (the system resolver, which most remote apps use),
 *  3. a sweep of the local subnet for the remote port 6466, which needs no multicast at all.
 * jmDNS and the sweep run on private threads; every failure becomes [status] text and a log
 * line, never an exception in the UI.
 */
class Discovery(private val context: Context, private val log: (String) -> Unit) {
    private val worker = Executors.newSingleThreadExecutor { Thread(it, "mdns").apply { isDaemon = true } }
    private val cm = context.getSystemService(ConnectivityManager::class.java)
    private val nsd = context.getSystemService(NsdManager::class.java)
    private val _found = MutableStateFlow<Map<String, FoundDevice>>(emptyMap())
    val found: StateFlow<Map<String, FoundDevice>> = _found
    private val _status = MutableStateFlow("Not searching")
    val status: StateFlow<String> = _status
    private val _scanning = MutableStateFlow(false)
    val scanning: StateFlow<Boolean> = _scanning

    private var jmdns: JmDNS? = null
    private var lock: WifiManager.MulticastLock? = null
    private var bound: LinkAddress? = null
    private var nsdListener: NsdManager.DiscoveryListener? = null
    private val resolveQueue = ConcurrentLinkedQueue<NsdServiceInfo>()
    private val resolving = AtomicBoolean(false)

    /** Starts, or restarts if the phone's address changed. Safe to call repeatedly. */
    fun start() = worker.execute {
        val link = localLink()
        if (link == null) {
            stopNow()
            _status.value = "The phone isn't on Wi-Fi"
            log("discovery: no Wi-Fi/Ethernet IPv4 address on this phone")
            return@execute
        }
        if (jmdns != null && link == bound) return@execute
        stopNow()
        bound = link
        val address = link.address
        _status.value = "Searching on ${address.hostAddress}/${link.prefixLength}"
        try {
            lock = (context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager)
                .createMulticastLock("tvremote-mdns").apply { setReferenceCounted(false); acquire() }
        } catch (e: Exception) {
            log("discovery: multicast lock failed: $e")
        }
        try {
            val dns = JmDNS.create(address, "tvremote-phone")
            dns.addServiceListener(TYPE_JMDNS, jmdnsListener)
            jmdns = dns
            log("discovery: jmDNS listening on ${address.hostAddress}")
        } catch (e: Exception) {
            log("discovery: jmDNS failed to start: $e")
        }
        startNsd()
        // If multicast finds nothing within a few seconds, sweep the subnet for port 6466.
        Thread {
            Thread.sleep(4_000)
            if (_found.value.isEmpty() && bound == link) scan()
        }.apply { isDaemon = true }.start()
    }

    fun stop() = worker.execute { stopNow(); _status.value = "Not searching" }

    /** Tries every address on the phone's subnet for the remote port. Takes a few seconds. */
    fun scan() {
        if (!_scanning.compareAndSet(false, true)) return
        Thread({
            try {
                sweep()
            } catch (e: Exception) {
                log("scan: failed: $e")
            } finally {
                _scanning.value = false
            }
        }, "subnet-scan").apply { isDaemon = true }.start()
    }

    private fun sweep() {
        val link = localLink() ?: return log("scan: not on Wi-Fi")
        val self = link.address as Inet4Address
        val prefix = link.prefixLength.coerceIn(22, 30) // never sweep more than 1022 addresses
        val ip = self.address.fold(0L) { acc, b -> (acc shl 8) or (b.toLong() and 0xFF) }
        val mask = (0xFFFFFFFFL shl (32 - prefix)) and 0xFFFFFFFFL
        val network = ip and mask
        val count = (1L shl (32 - prefix)) - 2
        log("scan: checking $count addresses around ${self.hostAddress} for port $REMOTE_PORT")
        val pool = Executors.newFixedThreadPool(48)
        var hits = 0
        val lockObj = Any()
        for (i in 1..count) {
            val candidate = network + i
            if (candidate == ip) continue
            pool.execute {
                val host = listOf(24, 16, 8, 0).joinToString(".") { ((candidate shr it) and 0xFF).toString() }
                val open = runCatching { Socket().use { it.connect(InetSocketAddress(host, REMOTE_PORT), 500); true } }.getOrDefault(false)
                if (open) {
                    synchronized(lockObj) { hits++ }
                    log("scan: port $REMOTE_PORT open on $host")
                    val known = _found.value.values.any { it.host == host }
                    if (!known) put(FoundDevice(null, host, REMOTE_PORT, Source.SCAN))
                }
            }
        }
        pool.shutdown()
        pool.awaitTermination(30, java.util.concurrent.TimeUnit.SECONDS)
        log("scan: done, $hits device(s) with the remote port open")
        if (hits == 0) _status.value = "No device with the remote port found on ${self.hostAddress}/${link.prefixLength}"
    }

    private fun put(d: FoundDevice) {
        // A named (mDNS/NSD) entry replaces an anonymous scan hit for the same address.
        var map = _found.value
        if (d.serviceName != null) map = map.filterValues { !(it.serviceName == null && it.host == d.host) }
        if (map[d.key] != d) {
            log("discovery: ${d.source} found \"${d.displayName}\" at ${d.host}:${d.port}")
            _found.value = map + (d.key to d)
        }
    }

    private fun stopNow() {
        val dns = jmdns
        jmdns = null
        bound = null
        if (dns != null) runCatching { dns.removeServiceListener(TYPE_JMDNS, jmdnsListener); dns.close() }
        nsdListener?.let { l -> runCatching { nsd.stopServiceDiscovery(l) } }
        nsdListener = null
        resolveQueue.clear()
        runCatching { lock?.release() }
        lock = null
    }

    // ---- jmDNS ----------------------------------------------------------------------------

    private val jmdnsListener = object : ServiceListener {
        override fun serviceAdded(event: ServiceEvent) {
            log("discovery: jmDNS saw \"${event.name}\", resolving")
            event.dns.requestServiceInfo(event.type, event.name, true)
        }

        override fun serviceRemoved(event: ServiceEvent) {
            log("discovery: jmDNS says \"${event.name}\" went away")
        }

        override fun serviceResolved(event: ServiceEvent) {
            val ip = event.info.inet4Addresses.firstOrNull()?.hostAddress
            if (ip == null) {
                log("discovery: jmDNS resolved \"${event.name}\" without an IPv4 address")
                return
            }
            put(FoundDevice(event.name, ip, event.info.port, Source.MDNS))
        }
    }

    // ---- NsdManager -----------------------------------------------------------------------

    private fun startNsd() {
        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(serviceType: String) = log("discovery: NSD started")
            override fun onDiscoveryStopped(serviceType: String) {}
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) = log("discovery: NSD failed to start ($errorCode)")
            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {}
            override fun onServiceFound(info: NsdServiceInfo) {
                log("discovery: NSD saw \"${info.serviceName}\", resolving")
                resolveQueue.add(info)
                resolveNext()
            }
            override fun onServiceLost(info: NsdServiceInfo) {}
        }
        try {
            nsd.discoverServices(TYPE_NSD, NsdManager.PROTOCOL_DNS_SD, listener)
            nsdListener = listener
        } catch (e: Exception) {
            log("discovery: NSD unavailable: $e")
        }
    }

    /** NsdManager allows one resolve at a time on older Android versions, so they are queued. */
    private fun resolveNext() {
        if (!resolving.compareAndSet(false, true)) return
        val info = resolveQueue.poll() ?: run { resolving.set(false); return }
        val done = { resolving.set(false); resolveNext() }
        try {
            @Suppress("DEPRECATION")
            nsd.resolveService(info, object : NsdManager.ResolveListener {
                override fun onResolveFailed(info: NsdServiceInfo, errorCode: Int) {
                    log("discovery: NSD could not resolve \"${info.serviceName}\" ($errorCode)")
                    done()
                }

                override fun onServiceResolved(info: NsdServiceInfo) {
                    @Suppress("DEPRECATION")
                    val ip = (info.host as? Inet4Address)?.hostAddress
                    if (ip != null) put(FoundDevice(info.serviceName, ip, info.port, Source.NSD))
                    else log("discovery: NSD resolved \"${info.serviceName}\" without an IPv4 address")
                    done()
                }
            })
        } catch (e: Exception) {
            log("discovery: NSD resolve error: $e")
            done()
        }
    }

    // ---- local network --------------------------------------------------------------------

    /** The phone's IPv4 address on Wi-Fi or Ethernet, even when a VPN is the default network. */
    @Suppress("DEPRECATION")
    private fun localLink(): LinkAddress? = cm.allNetworks
        .filter { NetworkMonitor.isLocal(cm.getNetworkCapabilities(it)) }
        .firstNotNullOfOrNull { n ->
            cm.getLinkProperties(n)?.linkAddresses?.firstOrNull { it.address is Inet4Address && !it.address.isLoopbackAddress }
        }

    private companion object {
        const val TYPE_JMDNS = "_androidtvremote2._tcp.local."
        const val TYPE_NSD = "_androidtvremote2._tcp."
        const val REMOTE_PORT = 6466
    }
}
