package com.kapraulit.tvremote.protocol

import com.google.polo.wire.protobuf.PoloProto.Options
import com.google.polo.wire.protobuf.PoloProto.OuterMessage
import com.google.polo.wire.protobuf.PoloProto.PairingRequestAck
import com.google.polo.wire.protobuf.PoloProto.SecretAck
import com.kapraulit.tvremote.proto.RemoteProto.RemoteConfigure
import com.kapraulit.tvremote.proto.RemoteProto.RemoteDeviceInfo
import com.kapraulit.tvremote.proto.RemoteProto.RemoteMessage
import com.kapraulit.tvremote.proto.RemoteProto.RemotePingRequest
import com.kapraulit.tvremote.proto.RemoteProto.RemoteSetActive
import com.kapraulit.tvremote.proto.RemoteProto.RemoteStart
import java.security.KeyStore
import java.security.PrivateKey
import java.security.cert.X509Certificate
import java.security.interfaces.RSAPublicKey
import java.util.Collections
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509TrustManager
import kotlin.concurrent.thread

fun loadP12(name: String): Pair<PrivateKey, X509Certificate> {
    val ks = KeyStore.getInstance("PKCS12")
    FakeTv::class.java.getResourceAsStream("/$name.p12")!!.use { ks.load(it, "test".toCharArray()) }
    val alias = ks.aliases().nextElement()
    return ks.getKey(alias, "test".toCharArray()) as PrivateKey to ks.getCertificate(alias) as X509Certificate
}

fun clientKeyManager(name: String = "client"): ClientKeyManager {
    val (key, cert) = loadP12(name)
    return ClientKeyManager(key, arrayOf(cert))
}

/**
 * Server side of both ports, written from the androidtvremote2 client's expectations.
 * Accepts any client certificate on the pairing port; on the remote port only clients that paired.
 */
class FakeTv(private val pingIntervalMs: Long = 100) : AutoCloseable {
    val serverCert: X509Certificate
    private val context: SSLContext
    private val pairingServer: SSLServerSocket
    private val remoteServer: SSLServerSocket
    private val pairedKeys = Collections.synchronizedSet(mutableSetOf<String>())

    /** The 4 secret hex digits the fake "shows"; the checksum is derived per client. */
    var secretDigits = "C0DE"
    var lastShownCode: String? = null
    val keysReceived = CopyOnWriteArrayList<Int>()
    val textsReceived = CopyOnWriteArrayList<String>()
    val pongs = AtomicInteger()
    /** When false, the fake stops answering anything on the remote port (simulates a hang). */
    @Volatile var silent = false

    init {
        val ks = KeyStore.getInstance("PKCS12")
        FakeTv::class.java.getResourceAsStream("/server.p12")!!.use { ks.load(it, "test".toCharArray()) }
        serverCert = ks.getCertificate(ks.aliases().nextElement()) as X509Certificate
        val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
        kmf.init(ks, "test".toCharArray())
        val trustAnyClient = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<out X509Certificate>, authType: String?) {}
            override fun checkServerTrusted(chain: Array<out X509Certificate>, authType: String?) {}
            override fun getAcceptedIssuers() = emptyArray<X509Certificate>()
        }
        context = SSLContext.getInstance("TLS").apply { init(kmf.keyManagers, arrayOf(trustAnyClient), null) }
        pairingServer = (context.serverSocketFactory.createServerSocket(0) as SSLServerSocket).apply { needClientAuth = true }
        remoteServer = (context.serverSocketFactory.createServerSocket(0) as SSLServerSocket).apply { needClientAuth = true }
        thread(isDaemon = true) { acceptLoop(pairingServer, ::servePairing) }
        thread(isDaemon = true) { acceptLoop(remoteServer, ::serveRemote) }
    }

    val pairingPort get() = pairingServer.localPort
    val remotePort get() = remoteServer.localPort

    private fun acceptLoop(server: SSLServerSocket, serve: (SSLSocket) -> Unit) {
        while (!server.isClosed) {
            val s = runCatching { server.accept() as SSLSocket }.getOrNull() ?: return
            thread(isDaemon = true) { runCatching { s.use { it.startHandshake(); serve(it) } } }
        }
    }

    private fun clientCert(s: SSLSocket) = s.session.peerCertificates[0] as X509Certificate

    private fun servePairing(s: SSLSocket) {
        val out = s.outputStream
        fun reply(b: OuterMessage.Builder) {
            b.setProtocolVersion(2).setStatus(OuterMessage.Status.STATUS_OK).build().writeDelimitedTo(out); out.flush()
        }
        val client = clientCert(s)
        while (true) {
            val msg = OuterMessage.parseDelimitedFrom(s.inputStream) ?: return
            when {
                msg.hasPairingRequest() -> reply(OuterMessage.newBuilder().setPairingRequestAck(PairingRequestAck.newBuilder().setServerName("FakeTV")))
                msg.hasOptions() -> reply(
                    OuterMessage.newBuilder().setOptions(
                        Options.newBuilder().setPreferredRole(Options.RoleType.ROLE_TYPE_INPUT).addInputEncodings(
                            Options.Encoding.newBuilder().setType(Options.Encoding.EncodingType.ENCODING_TYPE_HEXADECIMAL).setSymbolLength(6),
                        ),
                    ),
                )
                msg.hasConfiguration() -> {
                    val probe = PairingSecret.compute(client.publicKey as RSAPublicKey, serverCert.publicKey as RSAPublicKey, "00$secretDigits")
                    lastShownCode = "%02X".format(probe[0].toInt() and 0xFF) + secretDigits
                    reply(OuterMessage.newBuilder().setConfigurationAck(com.google.polo.wire.protobuf.PoloProto.ConfigurationAck.getDefaultInstance()))
                }
                msg.hasSecret() -> {
                    val expected = PairingSecret.compute(client.publicKey as RSAPublicKey, serverCert.publicKey as RSAPublicKey, lastShownCode!!)
                    if (expected.contentEquals(msg.secret.secret.toByteArray())) {
                        pairedKeys += publicKeyPin(client)
                        reply(OuterMessage.newBuilder().setSecretAck(SecretAck.newBuilder().setSecret(msg.secret.secret)))
                    } else {
                        OuterMessage.newBuilder().setProtocolVersion(2).setStatus(OuterMessage.Status.STATUS_BAD_SECRET).build().writeDelimitedTo(out)
                        out.flush()
                        return
                    }
                }
                else -> return
            }
        }
    }

    private fun serveRemote(s: SSLSocket) {
        if (publicKeyPin(clientCert(s)) !in pairedKeys) return // real TVs drop unknown clients
        val out = s.outputStream
        val lock = Any()
        fun send(m: RemoteMessage) = synchronized(lock) { m.writeDelimitedTo(out); out.flush() }
        send(
            RemoteMessage.newBuilder().setRemoteConfigure(
                RemoteConfigure.newBuilder().setCode1(0x267).setDeviceInfo(RemoteDeviceInfo.newBuilder().setVendor("Fake").setModel("TV")),
            ).build(),
        )
        var pinger: Thread? = null
        while (true) {
            val msg = RemoteMessage.parseDelimitedFrom(s.inputStream) ?: return
            when {
                msg.hasRemoteConfigure() -> send(RemoteMessage.newBuilder().setRemoteSetActive(RemoteSetActive.getDefaultInstance()).build())
                msg.hasRemoteSetActive() -> {
                    send(RemoteMessage.newBuilder().setRemoteStart(RemoteStart.newBuilder().setStarted(true)).build())
                    pinger = thread(isDaemon = true) {
                        var n = 0
                        while (!s.isClosed) {
                            Thread.sleep(pingIntervalMs)
                            if (silent) continue
                            runCatching { send(RemoteMessage.newBuilder().setRemotePingRequest(RemotePingRequest.newBuilder().setVal1(++n)).build()) }
                        }
                    }
                }
                msg.hasRemotePingResponse() -> pongs.incrementAndGet()
                msg.hasRemoteKeyInject() -> keysReceived += msg.remoteKeyInject.keyCodeValue
                msg.hasRemoteImeBatchEdit() -> textsReceived += msg.remoteImeBatchEdit.getEditInfo(0).textFieldStatus.value
            }
        }
    }

    /** Simulates the device going away (reboot, sleep): closes everything. */
    override fun close() {
        pairingServer.close()
        remoteServer.close()
    }
}
