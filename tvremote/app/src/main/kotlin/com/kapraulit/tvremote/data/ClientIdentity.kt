package com.kapraulit.tvremote.data

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import com.kapraulit.tvremote.protocol.ClientKeyManager
import java.math.BigInteger
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.cert.X509Certificate
import java.security.spec.RSAKeyGenParameterSpec
import java.util.Date
import javax.security.auth.x500.X500Principal

/**
 * The phone's one client identity: an RSA-2048 key in the Android Keystore with a self-signed
 * certificate (what androidtvremote2 generates, minus the extensions the TV ignores).
 *
 * It is created once and then only ever loaded. Nothing in the app deletes or replaces it:
 * a new key would make every TV forget this phone. If loading ever fails we report the error
 * instead of quietly generating a fresh key.
 */
class ClientIdentity {

    class Unavailable(message: String, cause: Throwable? = null) : Exception(message, cause)

    @Volatile private var cached: ClientKeyManager? = null

    @Synchronized
    fun keyManager(log: (String) -> Unit): ClientKeyManager {
        cached?.let { return it }
        val ks = KeyStore.getInstance(KEYSTORE).apply { load(null) }
        if (!ks.containsAlias(ALIAS)) {
            log("identity: no client key yet, generating RSA-2048 in Android Keystore (one time only)")
            generate()
        }
        val entry = ks.getEntry(ALIAS, null) as? KeyStore.PrivateKeyEntry
            ?: throw Unavailable("The phone's remote key exists but can't be read from the Keystore")
        val cert = entry.certificate as X509Certificate
        log("identity: client key loaded (${cert.subjectX500Principal.name}, valid until ${cert.notAfter})")
        return ClientKeyManager(entry.privateKey as PrivateKey, arrayOf(cert)).also { cached = it }
    }

    private fun generate() {
        val now = System.currentTimeMillis()
        val spec = KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_SIGN)
            .setAlgorithmParameterSpec(RSAKeyGenParameterSpec(2048, RSAKeyGenParameterSpec.F4))
            // TLS 1.2 signs with PKCS#1 v1.5, TLS 1.3 with PSS; allow both and the digests TLS uses.
            .setDigests(KeyProperties.DIGEST_NONE, KeyProperties.DIGEST_SHA256, KeyProperties.DIGEST_SHA384, KeyProperties.DIGEST_SHA512)
            .setSignaturePaddings(KeyProperties.SIGNATURE_PADDING_RSA_PKCS1, KeyProperties.SIGNATURE_PADDING_RSA_PSS)
            .setCertificateSubject(X500Principal("CN=kapraulit-tvremote"))
            .setCertificateSerialNumber(BigInteger.valueOf(1000))
            .setCertificateNotBefore(Date(now - 24L * 3600 * 1000))
            .setCertificateNotAfter(Date(now + 30L * 365 * 24 * 3600 * 1000))
            .build()
        KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_RSA, KEYSTORE).apply { initialize(spec) }.generateKeyPair()
    }

    private companion object {
        const val KEYSTORE = "AndroidKeyStore"
        // Versioned so a future deliberate, warned reset could use a new alias without touching this one.
        const val ALIAS = "tvremote-client-v1"
    }
}
