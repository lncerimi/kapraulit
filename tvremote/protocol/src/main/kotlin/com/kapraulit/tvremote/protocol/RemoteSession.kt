package com.kapraulit.tvremote.protocol

import com.kapraulit.tvremote.proto.RemoteProto.RemoteAppLinkLaunchRequest
import com.kapraulit.tvremote.proto.RemoteProto.RemoteConfigure
import com.kapraulit.tvremote.proto.RemoteProto.RemoteDeviceInfo
import com.kapraulit.tvremote.proto.RemoteProto.RemoteDirection
import com.kapraulit.tvremote.proto.RemoteProto.RemoteEditInfo
import com.kapraulit.tvremote.proto.RemoteProto.RemoteImeBatchEdit
import com.kapraulit.tvremote.proto.RemoteProto.RemoteImeObject
import com.kapraulit.tvremote.proto.RemoteProto.RemoteKeyInject
import com.kapraulit.tvremote.proto.RemoteProto.RemoteMessage
import com.kapraulit.tvremote.proto.RemoteProto.RemotePingResponse
import com.kapraulit.tvremote.proto.RemoteProto.RemoteSetActive
import java.io.BufferedOutputStream
import java.io.IOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import javax.net.ssl.SSLException
import javax.net.ssl.SSLSocket

/** What the TV tells us about itself during a session. Null means "not reported yet". */
data class DeviceState(
    val vendor: String? = null,
    val model: String? = null,
    val softwareVersion: String? = null,
    val features: Int = 0,
    val poweredOn: Boolean? = null,
    val currentApp: String? = null,
    val volumeLevel: Int? = null,
    val volumeMax: Int? = null,
    val muted: Boolean? = null,
)

/** Why a session could not start or ended. */
sealed class SessionFailure(message: String, cause: Throwable? = null) : IOException(message, cause) {
    /** Nothing answered at that address: asleep, off, wrong address or not on this network. */
    class Unreachable(cause: Throwable) : SessionFailure("Device not reachable", cause)

    /** The device presented a different key from the one pinned at pairing. Never accepted silently. */
    class KeyChanged(val mismatch: PinMismatchException) : SessionFailure("The device's security key changed", mismatch)

    /** TLS failed for another reason; most often the device no longer accepts our certificate. */
    class Rejected(cause: Throwable) : SessionFailure("The device refused the connection; it may need pairing again", cause)

    /** The session dropped after it was up. */
    class Lost(message: String, cause: Throwable? = null) : SessionFailure(message, cause)
}

/**
 * The remote session on port 6466, ported from androidtvremote2 `remote.py`.
 *
 * The TV sends remote_configure and remote_set_active, which we answer with the features we use,
 * then remote_start. It pings every ~5 s while idle; unanswered pings make it drop us, so pings
 * are answered on the reader thread straight away. If nothing arrives for 16 s we treat the
 * session as dead, as the reference does.
 *
 * All writes go through one single-threaded executor, so key events leave in exactly the order
 * they were requested, and are never duplicated. A key requested while the session is down is
 * refused ([sendKey] returns false), never queued for later.
 */
class RemoteSession(
    private val host: String,
    private val keyManager: ClientKeyManager,
    private val pin: String,
    private val listener: Listener,
    private val port: Int = REMOTE_PORT,
    private val connectTimeoutMs: Int = 4_000,
    private val readyTimeoutMs: Long = 6_000,
    private val idleTimeoutMs: Int = 16_000,
    private val log: (String) -> Unit = {},
) {
    interface Listener {
        fun onState(state: DeviceState) {}
        /** Called at most once, from a background thread, when a session that [connect]ed ends. */
        fun onClosed(failure: SessionFailure) {}
    }

    @Volatile var state = DeviceState()
        private set

    /** Key events written to the socket and flushed. Compare with what the TV received. */
    val keysSent = AtomicLong()
    val pingsAnswered = AtomicLong()

    val isOpen: Boolean get() = open.get()

    private val open = AtomicBoolean(false)
    private val closedReported = AtomicBoolean(false)
    @Volatile private var started = false
    private val ready = CountDownLatch(1)
    private val writer = Executors.newSingleThreadExecutor { Thread(it, "remote-writer-$host").apply { isDaemon = true } }
    private var socket: SSLSocket? = null
    private var out: BufferedOutputStream? = null
    private var activeFeatures = Feature.PING or Feature.KEY or Feature.IME or Feature.POWER or Feature.VOLUME or Feature.APP_LINK
    private var imeCounter = 0
    private var imeFieldCounter = 0
    private var hasImeCounter = false
    private var hasImeFieldCounter = false
    private var lastPingLog = 0L

    /** Blocks until the TV has sent remote_start. Throws [SessionFailure]. Call once. */
    fun connect() {
        val trust = PinningTrustManager(pin)
        log("remote: connecting to $host:$port")
        val s = try {
            openTls(host, port, keyManager, trust, connectTimeoutMs)
        } catch (e: Exception) {
            writer.shutdown()
            trust.mismatch?.let { throw SessionFailure.KeyChanged(it) }
            throw when (e) {
                is ConnectException, is NoRouteToHostException, is SocketTimeoutException, is UnknownHostException -> SessionFailure.Unreachable(e)
                is SSLException -> SessionFailure.Rejected(e)
                is IOException -> SessionFailure.Unreachable(e)
                else -> SessionFailure.Rejected(e)
            }.also { log("remote: connect failed: ${it.message} (${e.javaClass.simpleName}: ${e.message})") }
        }
        s.soTimeout = idleTimeoutMs
        socket = s
        out = BufferedOutputStream(s.outputStream)
        open.set(true)
        log("remote: TLS up (${s.session.protocol}), key matches pin")
        Thread({ readLoop(s) }, "remote-reader-$host").apply { isDaemon = true }.start()
        if (!ready.await(readyTimeoutMs, TimeUnit.MILLISECONDS)) {
            close()
            throw SessionFailure.Lost("Connected, but the device never said it was ready")
        }
        started = true
        if (!open.get()) throw SessionFailure.Lost("The device closed the session while starting")
    }

    /** Queues one key event. False if the session is down: the press is dropped, not deferred. */
    fun sendKey(keyCode: Int, direction: KeyDirection = KeyDirection.SHORT): Boolean {
        if (!open.get()) return false
        val msg = RemoteMessage.newBuilder().setRemoteKeyInject(
            RemoteKeyInject.newBuilder().setKeyCodeValue(keyCode).setDirectionValue(direction.wire),
        ).build()
        return enqueue(msg, "key $keyCode ${direction.name}") { keysSent.incrementAndGet() }
    }

    /**
     * Inserts text into the focused field on the TV, like the reference `send_text`.
     * The counters come from the TV's IME messages; they are only right once a field is focused.
     */
    fun sendText(text: String): Boolean {
        if (text.isEmpty() || !open.get()) return false
        val msg = RemoteMessage.newBuilder().setRemoteImeBatchEdit(
            RemoteImeBatchEdit.newBuilder()
                .setImeCounter(imeCounter)
                .setFieldCounter(imeFieldCounter)
                .addEditInfo(
                    RemoteEditInfo.newBuilder().setInsert(1).setTextFieldStatus(
                        RemoteImeObject.newBuilder().setStart(text.length).setEnd(text.length).setValue(text),
                    ),
                ),
        ).build()
        return enqueue(msg, "text (${text.length} chars, ime=$imeCounter field=$imeFieldCounter)")
    }

    /** Opens an app by link, e.g. "https://www.netflix.com/title" or "market://launch?id=pkg". */
    fun launchApp(link: String): Boolean {
        if (!open.get()) return false
        val msg = RemoteMessage.newBuilder()
            .setRemoteAppLinkLaunchRequest(RemoteAppLinkLaunchRequest.newBuilder().setAppLink(link)).build()
        return enqueue(msg, "launch $link")
    }

    fun close() = shutdown(SessionFailure.Lost("Closed by the app"))

    private fun enqueue(msg: RemoteMessage, what: String?, afterWrite: () -> Unit = {}): Boolean = try {
        writer.execute {
            if (!open.get()) return@execute
            try {
                val o = out ?: return@execute
                msg.writeDelimitedTo(o)
                o.flush()
                afterWrite()
                if (what != null) log("remote -> $what")
            } catch (e: IOException) {
                shutdown(SessionFailure.Lost("Sending failed", e))
            }
        }
        true
    } catch (e: java.util.concurrent.RejectedExecutionException) {
        false
    }

    private fun readLoop(s: SSLSocket) {
        try {
            while (open.get()) {
                val msg = RemoteMessage.parseDelimitedFrom(s.inputStream)
                    ?: throw SessionFailure.Lost("The device closed the session")
                handle(msg)
            }
        } catch (e: SocketTimeoutException) {
            shutdown(SessionFailure.Lost("No message from the device for ${idleTimeoutMs / 1000} s", e))
        } catch (e: SessionFailure) {
            shutdown(e)
        } catch (e: IOException) {
            shutdown(SessionFailure.Lost("Connection lost: ${e.message}", e))
        } catch (e: RuntimeException) {
            shutdown(SessionFailure.Lost("Protocol error: ${e.message}", e))
        }
    }

    private fun handle(msg: RemoteMessage) {
        when {
            msg.hasRemotePingRequest() -> {
                val n = pingsAnswered.incrementAndGet()
                enqueue(
                    RemoteMessage.newBuilder().setRemotePingResponse(
                        RemotePingResponse.newBuilder().setVal1(msg.remotePingRequest.val1),
                    ).build(),
                    null,
                )
                val now = System.currentTimeMillis()
                if (n == 1L || now - lastPingLog > 60_000) {
                    lastPingLog = now
                    log("remote: keepalive ping answered ($n so far)")
                }
            }
            msg.hasRemoteConfigure() -> {
                val cfg = msg.remoteConfigure
                val supported = cfg.code1
                log("remote <- configure: ${cfg.deviceInfo.vendor} ${cfg.deviceInfo.model}, features ${Feature.describe(supported)}")
                if (supported and Feature.KEY == 0) log("remote: WARNING device says it does not support keys")
                activeFeatures = activeFeatures and supported
                update { it.copy(vendor = cfg.deviceInfo.vendor, model = cfg.deviceInfo.model, softwareVersion = cfg.deviceInfo.appVersion, features = supported) }
                enqueue(
                    RemoteMessage.newBuilder().setRemoteConfigure(
                        RemoteConfigure.newBuilder().setCode1(activeFeatures).setDeviceInfo(
                            RemoteDeviceInfo.newBuilder().setUnknown1(1).setUnknown2("1").setPackageName("atvremote").setAppVersion("1.0.0"),
                        ),
                    ).build(),
                    "configure features ${Feature.describe(activeFeatures)}",
                )
            }
            msg.hasRemoteSetActive() -> enqueue(
                RemoteMessage.newBuilder().setRemoteSetActive(RemoteSetActive.newBuilder().setActive(activeFeatures)).build(),
                "set_active",
            )
            msg.hasRemoteStart() -> {
                log("remote <- start(powered on: ${msg.remoteStart.started})")
                update { it.copy(poweredOn = msg.remoteStart.started) }
                ready.countDown()
            }
            msg.hasRemoteSetVolumeLevel() -> {
                val v = msg.remoteSetVolumeLevel
                update { it.copy(volumeLevel = v.volumeLevel, volumeMax = v.volumeMax, muted = v.volumeMuted) }
            }
            msg.hasRemoteImeKeyInject() -> {
                val inject = msg.remoteImeKeyInject
                imeCounter = inject.appInfo.counter
                imeFieldCounter = inject.textFieldStatus.counterField
                hasImeCounter = imeCounter != 0
                hasImeFieldCounter = imeFieldCounter != 0
                log("remote <- current app ${inject.appInfo.appPackage}")
                update { it.copy(currentApp = inject.appInfo.appPackage) }
            }
            msg.hasRemoteImeShowRequest() -> {
                if (msg.remoteImeShowRequest.hasRemoteTextFieldStatus()) {
                    imeFieldCounter = msg.remoteImeShowRequest.remoteTextFieldStatus.counterField
                    hasImeFieldCounter = true
                    log("remote <- text field focused")
                }
            }
            msg.hasRemoteImeBatchEdit() -> {
                if (!hasImeCounter) imeCounter = msg.remoteImeBatchEdit.imeCounter
                if (!hasImeFieldCounter) imeFieldCounter = msg.remoteImeBatchEdit.fieldCounter
            }
            msg.hasRemoteError() -> log("remote <- ERROR from device: ${msg.remoteError}")
            else -> log("remote <- unhandled message (fields ${msg.toString().take(120)})")
        }
    }

    private inline fun update(f: (DeviceState) -> DeviceState) {
        state = f(state)
        listener.onState(state)
    }

    private fun shutdown(failure: SessionFailure) {
        val wasOpen = open.getAndSet(false)
        runCatching { socket?.close() }
        writer.shutdown()
        ready.countDown()
        if (wasOpen) log("remote: session closed: ${failure.message}")
        // connect() reports failures while starting by throwing; onClosed is only for a live session.
        if (wasOpen && started && closedReported.compareAndSet(false, true)) listener.onClosed(failure)
    }

    enum class KeyDirection(val wire: Int) {
        SHORT(RemoteDirection.SHORT_VALUE),
        START_LONG(RemoteDirection.START_LONG_VALUE),
        END_LONG(RemoteDirection.END_LONG_VALUE),
    }

    /** Feature bits, from androidtvremote2 `remote.py`. */
    object Feature {
        const val PING = 1 shl 0
        const val KEY = 1 shl 1
        const val IME = 1 shl 2
        const val VOICE = 1 shl 3
        const val POWER = 1 shl 5
        const val VOLUME = 1 shl 6
        const val APP_LINK = 1 shl 9

        fun describe(bits: Int) = listOf(
            "ping" to PING, "key" to KEY, "ime" to IME, "voice" to VOICE,
            "power" to POWER, "volume" to VOLUME, "app_link" to APP_LINK,
        ).filter { bits and it.second != 0 }.joinToString(",", "[", "]") { it.first } + " (0x${bits.toString(16)})"
    }

    companion object {
        const val REMOTE_PORT = 6466
    }
}
