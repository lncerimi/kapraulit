package com.kapraulit.tvremote

import android.content.Context
import android.os.Build
import com.kapraulit.tvremote.data.ClientIdentity
import com.kapraulit.tvremote.data.Device
import com.kapraulit.tvremote.data.DeviceStore
import com.kapraulit.tvremote.data.EventLog
import com.kapraulit.tvremote.net.Discovery
import com.kapraulit.tvremote.net.NetState
import com.kapraulit.tvremote.net.NetworkMonitor
import com.kapraulit.tvremote.protocol.DeviceState
import com.kapraulit.tvremote.protocol.PairingClient
import com.kapraulit.tvremote.protocol.PairingSecret
import com.kapraulit.tvremote.protocol.RemoteSession
import com.kapraulit.tvremote.protocol.SessionFailure
import com.kapraulit.tvremote.protocol.publicKeyPin
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** Connection status of one paired device, as shown in the UI. */
sealed class Conn {
    data object Idle : Conn()
    data object Connecting : Conn()
    data class Connected(val state: DeviceState) : Conn()
    data class Unreachable(val reason: String, val retryInMs: Long) : Conn()
    data object NoNetwork : Conn()
    /** The device's key differs from the pinned one. We never reconnect on our own after this. */
    data class KeyChanged(val observedPin: String) : Conn()
    /** The device refused our certificate: it has probably forgotten this phone. */
    data class NeedsPairing(val reason: String) : Conn()
}

data class PairTarget(val name: String, val serviceName: String?, val host: String, val replaceId: String? = null)

sealed class Pairing {
    data object Idle : Pairing()
    data class Connecting(val target: PairTarget) : Pairing()
    data class AwaitingCode(val target: PairTarget, val error: String? = null) : Pairing()
    data class Verifying(val target: PairTarget) : Pairing()
    data class Failed(val target: PairTarget, val message: String) : Pairing()
    data class Done(val deviceId: String) : Pairing()
}

/**
 * Owns everything that talks to the network: one [RemoteSession] per paired device, kept alive
 * while the app is in the foreground and reconnected with backoff when it drops. Every command
 * names the device it is for, so a press can only ever reach the device whose tab it came from.
 */
class RemoteController(context: Context) {
    private val app = context.applicationContext
    val log = EventLog()
    val store = DeviceStore(app)
    private val identity = ClientIdentity(app)
    val discovery = Discovery(app, log::add)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val sessions = ConcurrentHashMap<String, RemoteSession>()
    private val loops = ConcurrentHashMap<String, Job>()
    private val _conn = MutableStateFlow<Map<String, Conn>>(emptyMap())
    val conn: StateFlow<Map<String, Conn>> = _conn
    private val _pairing = MutableStateFlow<Pairing>(Pairing.Idle)
    val pairing: StateFlow<Pairing> = _pairing
    private var pairingClient: PairingClient? = null
    @Volatile private var foreground = false
    private var backgroundJob: Job? = null

    // Declared after the fields its callback touches: the callback can fire as soon as it registers.
    val network = NetworkMonitor(app) { state ->
        log.add("network: $state")
        if (state == NetState.LOCAL) { discovery.start(); reconnectAll(immediately = true) } else markAll(Conn.NoNetwork)
    }

    init {
        log.add("app: started, ${store.devices.value.size} paired device(s), Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}), ${Build.MANUFACTURER} ${Build.MODEL}")
        scope.launch { discovery.found.collect { found -> adoptAddresses(found.values.toList()) } }
    }

    // ---- lifecycle ------------------------------------------------------------------------

    fun onForeground() {
        foreground = true
        backgroundJob?.cancel()
        discovery.start()
        reconnectAll(immediately = true)
    }

    /** Sessions stay up briefly so flipping to another app and back doesn't cost a reconnect. */
    fun onBackground() {
        foreground = false
        backgroundJob?.cancel()
        backgroundJob = scope.launch {
            delay(30_000)
            if (foreground) return@launch
            log.add("app: in background for 30 s, closing sessions")
            loops.values.forEach { it.cancel() }
            loops.clear()
            sessions.values.forEach { it.close() }
            sessions.clear()
            discovery.stop()
            _conn.value = emptyMap()
        }
    }

    // ---- commands -------------------------------------------------------------------------

    /** Sends one key to exactly this device. False when it isn't connected (nothing is queued). */
    fun sendKey(deviceId: String, keyCode: Int, direction: RemoteSession.KeyDirection = RemoteSession.KeyDirection.SHORT): Boolean {
        val s = sessions[deviceId]
        if (s == null || !s.isOpen) {
            log.add("key $keyCode dropped: ${nameOf(deviceId)} not connected")
            ensureConnected(deviceId, immediately = true)
            return false
        }
        return s.sendKey(keyCode, direction)
    }

    fun sendText(deviceId: String, text: String): Boolean = sessions[deviceId]?.takeIf { it.isOpen }?.sendText(text) ?: false

    fun keysSent(deviceId: String): Long = sessions[deviceId]?.keysSent?.get() ?: 0

    fun forget(deviceId: String) {
        loops.remove(deviceId)?.cancel()
        sessions.remove(deviceId)?.close()
        store.remove(deviceId)
        _conn.value = _conn.value - deviceId
    }

    fun retry(deviceId: String) = ensureConnected(deviceId, immediately = true)

    // ---- pairing --------------------------------------------------------------------------

    fun startPairing(target: PairTarget) {
        cancelPairing()
        _pairing.value = Pairing.Connecting(target)
        scope.launch {
            val client = try {
                PairingClient(target.host.trim(), identity.keyManager(log::add), clientName = "Phone remote (${Build.MODEL})", log = log::add)
            } catch (e: Exception) {
                log.add("pairing: client key unavailable: $e")
                _pairing.value = Pairing.Failed(target, "This phone's remote key couldn't be loaded: ${e.message}")
                return@launch
            }
            pairingClient = client
            try {
                client.start()
                _pairing.value = Pairing.AwaitingCode(target)
            } catch (e: Exception) {
                client.close()
                log.add("pairing: start failed: $e")
                _pairing.value = Pairing.Failed(target, friendly(e))
            }
        }
    }

    fun submitCode(code: String) {
        val current = _pairing.value as? Pairing.AwaitingCode ?: return
        val client = pairingClient ?: return
        _pairing.value = Pairing.Verifying(current.target)
        scope.launch {
            try {
                client.finish(code)
                val pin = publicKeyPin(client.serverCertificate!!)
                client.close()
                pairingClient = null
                current.target.replaceId?.let { old -> sessions.remove(old)?.close(); loops.remove(old)?.cancel(); store.remove(old) }
                val device = store.add(current.target.name, current.target.serviceName, current.target.host.trim(), pin)
                log.add("pairing: saved \"${device.name}\", pinned key ${pin.take(16)}…")
                _pairing.value = Pairing.Done(device.id)
                ensureConnected(device.id, immediately = true)
            } catch (e: PairingSecret.InvalidCode) {
                _pairing.value = Pairing.AwaitingCode(current.target, e.message)
            } catch (e: Exception) {
                client.close()
                pairingClient = null
                log.add("pairing: finish failed: $e")
                _pairing.value = Pairing.Failed(current.target, friendly(e))
            }
        }
    }

    fun cancelPairing() {
        pairingClient?.let { c -> scope.launch { c.close() } }
        pairingClient = null
        _pairing.value = Pairing.Idle
    }

    // ---- connection loop ------------------------------------------------------------------

    private fun reconnectAll(immediately: Boolean) {
        store.devices.value.forEach { ensureConnected(it.id, immediately) }
    }

    private fun markAll(c: Conn) {
        _conn.value = store.devices.value.associate { it.id to (if (sessions[it.id]?.isOpen == true) _conn.value[it.id] ?: c else c) }
    }

    @Synchronized
    private fun ensureConnected(deviceId: String, immediately: Boolean) {
        if (!foreground) return
        val running = loops[deviceId]
        if (running != null && running.isActive) {
            // A loop that is only waiting out a backoff restarts now; one that is connecting is left alone.
            if (immediately && _conn.value[deviceId] is Conn.Unreachable) running.cancel() else return
        }
        val c = _conn.value[deviceId]
        if (c is Conn.KeyChanged || c is Conn.NeedsPairing) if (!immediately) return
        loops[deviceId] = scope.launch { connectLoop(deviceId) }
    }

    private suspend fun connectLoop(deviceId: String) {
        var backoff = 1_000L
        var rejections = 0
        while (scope.isActive && foreground) {
            val device = store.devices.value.firstOrNull { it.id == deviceId } ?: return
            if (network.state.value != NetState.LOCAL) { set(deviceId, Conn.NoNetwork); return }
            sessions[deviceId]?.takeIf { it.isOpen }?.let { return } // already up
            set(deviceId, Conn.Connecting)
            val host = addressFor(device)
            val closed = CompletableDeferred<SessionFailure>()
            val session = RemoteSession(
                host = host,
                keyManager = try { identity.keyManager(log::add) } catch (e: Exception) {
                    set(deviceId, Conn.NeedsPairing("This phone's remote key couldn't be loaded: ${e.message}")); return
                },
                pin = device.pin,
                listener = object : RemoteSession.Listener {
                    override fun onState(state: DeviceState) {
                        if (_conn.value[deviceId] is Conn.Connected) set(deviceId, Conn.Connected(state))
                    }
                    override fun onClosed(failure: SessionFailure) { closed.complete(failure) }
                },
                log = { log.add("[${device.name}] $it") },
            )
            try {
                session.connect()
            } catch (e: SessionFailure.KeyChanged) {
                if (System.currentTimeMillis() - device.pairedAt < 60_000) {
                    // Seconds after pairing, the remote port shows a different key than the pairing
                    // port did. Reported loudly in the log rather than hidden; adopted once, here only.
                    log.add("NOTE [${device.name}]: port 6466 presents a different key than port 6467 did at pairing. Pinning the 6466 key. Please report this.")
                    store.update(deviceId) { it.copy(pin = e.mismatch.observed) }
                    continue
                }
                log.add("SECURITY [${device.name}]: device key changed (pinned ${device.pin.take(16)}…, got ${e.mismatch.observed.take(16)}…). Not connecting.")
                set(deviceId, Conn.KeyChanged(e.mismatch.observed))
                return
            } catch (e: SessionFailure.Rejected) {
                rejections++
                if (rejections >= 3) {
                    set(deviceId, Conn.NeedsPairing("${device.name} refused this phone. It may have been reset or had its remote service data cleared."))
                    return
                }
                set(deviceId, Conn.Unreachable("Connection refused during security check", backoff))
                delay(backoff); backoff = (backoff * 2).coerceAtMost(10_000); continue
            } catch (e: SessionFailure) {
                set(deviceId, Conn.Unreachable(unreachableReason(device), backoff))
                delay(backoff); backoff = (backoff * 2).coerceAtMost(10_000); continue
            }
            if (host != device.host) store.update(deviceId) { it.copy(host = host) }
            sessions[deviceId] = session
            set(deviceId, Conn.Connected(session.state))
            backoff = 1_000L
            rejections = 0
            val failure = closed.await()
            sessions.remove(deviceId, session)
            log.add("[${device.name}] dropped: ${failure.message}; reconnecting")
            set(deviceId, Conn.Connecting)
        }
    }

    /** Prefer the address mDNS reports for the device's service name; DHCP may have moved it. */
    private fun addressFor(device: Device): String {
        val found = device.serviceName?.let { name -> discovery.found.value.values.firstOrNull { it.serviceName == name } }
        if (found != null && found.host != device.host) log.add("[${device.name}] using discovered address ${found.host} (stored ${device.host})")
        return found?.host ?: device.host
    }

    private fun adoptAddresses(found: List<com.kapraulit.tvremote.net.FoundDevice>) {
        for (device in store.devices.value) {
            val match = (if (device.serviceName != null) found.firstOrNull { it.serviceName == device.serviceName } else null)
                // A device added by IP picks up its mDNS name once discovery sees that address.
                ?: found.firstOrNull { device.serviceName == null && it.serviceName != null && it.host == device.host }
                ?: continue
            if (match.host != device.host || match.serviceName != device.serviceName) {
                log.add("[${device.name}] mDNS: now \"${match.serviceName}\" at ${match.host} (was ${device.host})")
                store.update(device.id) { it.copy(host = match.host, serviceName = match.serviceName) }
                ensureConnected(device.id, immediately = true)
            }
        }
    }

    private fun unreachableReason(device: Device): String {
        val seen = discovery.found.value.values.any { (device.serviceName != null && it.serviceName == device.serviceName) || it.host == device.host }
        return if (seen) "Visible on the network but not answering. It may be starting up."
        else "Not answering. It may be asleep or off, or the phone is on a different network (guest Wi-Fi often blocks this)."
    }

    private fun set(deviceId: String, c: Conn) {
        _conn.value = _conn.value + (deviceId to c)
    }

    private fun nameOf(id: String) = store.devices.value.firstOrNull { it.id == id }?.name ?: id

    private fun friendly(e: Exception): String = when {
        e is java.net.ConnectException -> "Nothing answered on the pairing port. Is the device on and awake, and is the address right?"
        e is java.net.SocketTimeoutException -> "The device didn't answer in time. It may be asleep, or the phone can't reach it on this network."
        e is java.net.NoRouteToHostException -> "No route to that address. Check the phone is on the same Wi-Fi."
        e is java.net.UnknownHostException -> "That address isn't valid."
        e is PairingClient.PairingFailed -> "${e.message}. Start again to get a new code."
        else -> "${e.javaClass.simpleName}: ${e.message}"
    }
}
