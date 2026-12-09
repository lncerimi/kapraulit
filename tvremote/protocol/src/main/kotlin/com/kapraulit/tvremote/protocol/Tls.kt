package com.kapraulit.tvremote.protocol

import java.net.InetSocketAddress
import java.net.Socket
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.Principal
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509ExtendedKeyManager
import javax.net.ssl.X509TrustManager

/**
 * Presents our one client certificate, whatever the server asks for.
 * The default key managers filter by the server's accepted issuers, which a self-signed
 * client certificate never matches, so they would send no certificate at all.
 */
class ClientKeyManager(
    private val key: PrivateKey,
    private val chain: Array<X509Certificate>,
) : X509ExtendedKeyManager() {
    val certificate: X509Certificate get() = chain[0]

    override fun chooseClientAlias(keyType: Array<out String>?, issuers: Array<out Principal>?, socket: Socket?) = ALIAS
    override fun chooseEngineClientAlias(keyType: Array<out String>?, issuers: Array<out Principal>?, engine: SSLEngine?) = ALIAS
    override fun getClientAliases(keyType: String?, issuers: Array<out Principal>?) = arrayOf(ALIAS)
    override fun getCertificateChain(alias: String?) = chain
    override fun getPrivateKey(alias: String?) = key
    override fun getServerAliases(keyType: String?, issuers: Array<out Principal>?): Array<String>? = null
    override fun chooseServerAlias(keyType: String?, issuers: Array<out Principal>?, socket: Socket?): String? = null

    private companion object { const val ALIAS = "client" }
}

/** SHA-256 of the certificate's public key (SubjectPublicKeyInfo), as lowercase hex. This is what we pin. */
fun publicKeyPin(cert: X509Certificate): String =
    MessageDigest.getInstance("SHA-256").digest(cert.publicKey.encoded).joinToString("") { "%02x".format(it) }

/**
 * Used only on the pairing port, before we know the TV's key. It accepts the certificate and
 * records it so it can be pinned. The pairing code is computed over this certificate's key, so a
 * man-in-the-middle with a different key fails the checksum (255 times in 256) and then fails
 * the TV's own check of the full hash.
 */
class CapturingTrustManager : X509TrustManager {
    @Volatile var serverCertificate: X509Certificate? = null
        private set

    override fun checkServerTrusted(chain: Array<out X509Certificate>, authType: String?) {
        if (chain.isEmpty()) throw CertificateException("The device sent no certificate")
        serverCertificate = chain[0]
    }

    override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) =
        throw CertificateException("Client mode only")

    override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
}

/** Thrown (inside the handshake failure) when the device's key is not the one pinned at pairing. */
class PinMismatchException(val expected: String, val observed: String, val certificate: X509Certificate) :
    CertificateException("Device key changed: expected $expected, got $observed")

/** Accepts only the key pinned at pairing. Nothing else, ever. */
class PinningTrustManager(private val pin: String) : X509TrustManager {
    @Volatile var mismatch: PinMismatchException? = null
        private set

    override fun checkServerTrusted(chain: Array<out X509Certificate>, authType: String?) {
        if (chain.isEmpty()) throw CertificateException("The device sent no certificate")
        val observed = publicKeyPin(chain[0])
        if (!MessageDigest.isEqual(observed.toByteArray(), pin.toByteArray())) {
            throw PinMismatchException(pin, observed, chain[0]).also { mismatch = it }
        }
    }

    override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) =
        throw CertificateException("Client mode only")

    override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
}

internal fun openTls(
    host: String,
    port: Int,
    keyManager: ClientKeyManager,
    trustManager: X509TrustManager,
    connectTimeoutMs: Int,
): SSLSocket {
    val context = SSLContext.getInstance("TLS")
    context.init(arrayOf(keyManager), arrayOf(trustManager), null)
    val raw = Socket()
    try {
        raw.tcpNoDelay = true
        raw.connect(InetSocketAddress(host, port), connectTimeoutMs)
        raw.soTimeout = connectTimeoutMs
        val socket = context.socketFactory.createSocket(raw, host, port, true) as SSLSocket
        socket.useClientMode = true
        socket.startHandshake()
        return socket
    } catch (e: Exception) {
        runCatching { raw.close() }
        throw e
    }
}
