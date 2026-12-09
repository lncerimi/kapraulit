package com.kapraulit.tvremote.protocol

import com.google.polo.wire.protobuf.PoloProto.Configuration
import com.google.polo.wire.protobuf.PoloProto.Options
import com.google.polo.wire.protobuf.PoloProto.OuterMessage
import com.google.polo.wire.protobuf.PoloProto.PairingRequest
import com.google.polo.wire.protobuf.PoloProto.Secret
import java.io.BufferedOutputStream
import java.io.Closeable
import java.io.IOException
import java.security.cert.X509Certificate
import java.security.interfaces.RSAPublicKey
import javax.net.ssl.SSLSocket

/**
 * Pairing on port 6467, ported from androidtvremote2 `pairing.py`.
 *
 *   -> pairing_request(service "atvremote", client name)
 *   <- pairing_request_ack            -> options(input role, hex encoding, 6 symbols)
 *   <- options                        -> configuration(input role, hex encoding, 6 symbols)
 *   <- configuration_ack              (the TV now shows the code)
 *   -> secret(SHA-256 proof)
 *   <- secret_ack                     (paired)
 *
 * Use from a background thread. [start] then [finish]; [close] always.
 * A typo caught by the checksum throws [PairingSecret.InvalidCode] and leaves the connection
 * open, so the same code on screen can simply be typed again.
 */
class PairingClient(
    private val host: String,
    private val keyManager: ClientKeyManager,
    private val clientName: String,
    private val port: Int = PAIRING_PORT,
    private val timeoutMs: Int = 10_000,
    private val log: (String) -> Unit = {},
) : Closeable {

    /** The TV said no to the secret, or ended the exchange. Start over: the TV shows a new code. */
    class PairingFailed(message: String, cause: Throwable? = null) : IOException(message, cause)

    private val trust = CapturingTrustManager()
    private var socket: SSLSocket? = null
    private var out: BufferedOutputStream? = null

    /** Server certificate, available after [start]. Pin this once [finish] succeeds. */
    val serverCertificate: X509Certificate? get() = trust.serverCertificate

    /** Connects and asks the TV to show a code. Returns once the code is on screen. */
    fun start() {
        log("pairing: connecting to $host:$port")
        val s = openTls(host, port, keyManager, trust, timeoutMs)
        socket = s
        out = BufferedOutputStream(s.outputStream)
        log("pairing: TLS up (${s.session.protocol}, ${s.session.cipherSuite}), device key ${publicKeyPin(trust.serverCertificate!!).take(16)}…")

        send(message().setPairingRequest(PairingRequest.newBuilder().setServiceName("atvremote").setClientName(clientName)))
        while (true) {
            val msg = receive()
            when {
                msg.hasPairingRequestAck() -> send(
                    message().setOptions(
                        Options.newBuilder()
                            .setPreferredRole(Options.RoleType.ROLE_TYPE_INPUT)
                            .addInputEncodings(hexEncoding()),
                    ),
                )
                msg.hasOptions() -> send(
                    message().setConfiguration(
                        Configuration.newBuilder()
                            .setClientRole(Options.RoleType.ROLE_TYPE_INPUT)
                            .setEncoding(hexEncoding()),
                    ),
                )
                msg.hasConfigurationAck() -> {
                    log("pairing: code is on the TV screen")
                    return
                }
                else -> throw PairingFailed("Unexpected message from the TV: $msg")
            }
        }
    }

    /**
     * Sends the proof for [code]. Throws [PairingSecret.InvalidCode] for a typo (retry allowed),
     * [PairingFailed] if the TV rejects it (start over).
     */
    fun finish(code: String) {
        val server = serverCertificate ?: throw IllegalStateException("start() first")
        val secret = PairingSecret.compute(
            keyManager.certificate.publicKey as RSAPublicKey,
            server.publicKey as RSAPublicKey,
            code,
        )
        if (!PairingSecret.checksumMatches(secret, code)) {
            log("pairing: checksum digits don't match; not sent")
            throw PairingSecret.InvalidCode("That code doesn't match. Check it and type it again.")
        }
        send(message().setSecret(Secret.newBuilder().setSecret(com.google.protobuf.ByteString.copyFrom(secret))))
        val msg = receive()
        if (!msg.hasSecretAck()) throw PairingFailed("Unexpected message from the TV: $msg")
        log("pairing: accepted by the TV")
    }

    override fun close() {
        runCatching { socket?.close() }
        socket = null
    }

    private fun message() = OuterMessage.newBuilder().setProtocolVersion(2).setStatus(OuterMessage.Status.STATUS_OK)

    private fun hexEncoding() = Options.Encoding.newBuilder()
        .setType(Options.Encoding.EncodingType.ENCODING_TYPE_HEXADECIMAL)
        .setSymbolLength(6)

    private fun send(builder: OuterMessage.Builder) {
        val msg = builder.build()
        log("pairing -> ${describe(msg)}")
        val o = out ?: throw IOException("Not connected")
        msg.writeDelimitedTo(o)
        o.flush()
    }

    private fun receive(): OuterMessage {
        val s = socket ?: throw IOException("Not connected")
        val msg = try {
            OuterMessage.parseDelimitedFrom(s.inputStream)
        } catch (e: IOException) {
            throw PairingFailed("The TV stopped responding", e)
        } ?: throw PairingFailed("The TV closed the pairing connection")
        log("pairing <- ${describe(msg)}")
        if (msg.status != OuterMessage.Status.STATUS_OK) {
            val why = when (msg.status) {
                OuterMessage.Status.STATUS_BAD_SECRET -> "The TV rejected the code"
                OuterMessage.Status.STATUS_BAD_CONFIGURATION -> "The TV rejected the pairing settings"
                else -> "The TV reported an error (${msg.status})"
            }
            throw PairingFailed(why)
        }
        return msg
    }

    private fun describe(msg: OuterMessage) = when {
        msg.hasPairingRequest() -> "pairing_request"
        msg.hasPairingRequestAck() -> "pairing_request_ack(${msg.pairingRequestAck.serverName})"
        msg.hasOptions() -> "options"
        msg.hasConfiguration() -> "configuration"
        msg.hasConfigurationAck() -> "configuration_ack"
        msg.hasSecret() -> "secret"
        msg.hasSecretAck() -> "secret_ack"
        else -> "status=${msg.status}"
    }

    companion object {
        const val PAIRING_PORT = 6467
    }
}
