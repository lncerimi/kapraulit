package com.kapraulit.tvremote.data

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import com.kapraulit.tvremote.protocol.ClientKeyManager
import com.kapraulit.tvremote.protocol.SelfSignedCertificate
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Date
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * The phone's one client identity: RSA-2048 with a self-signed certificate, the same shape
 * androidtvremote2 generates.
 *
 * Why not an Android Keystore RSA key: the first real test (Hako Mini) failed the TLS handshake
 * inside Conscrypt with "RSA routines: internal error". Conscrypt signs a TLS client-auth
 * handshake with a raw RSA operation that a Keystore signing key refuses. So, as planned for
 * this case, the RSA key is a normal software key, and the file holding it (PKCS#8 key and
 * certificate) is encrypted with AES-256-GCM under a non-exportable Android Keystore key.
 * The file lives in app-private storage and is excluded from backups.
 *
 * Created once, then only ever loaded. If the file exists but can't be read, we report it and
 * stop. We never quietly make a new key, because that would unpair every device.
 */
class ClientIdentity(context: Context) {

    class Unavailable(message: String, cause: Throwable? = null) : Exception(message, cause)

    private val file = AtomicFile(File(context.filesDir, "client-identity-v2.bin"))
    @Volatile private var cached: ClientKeyManager? = null

    @Synchronized
    fun keyManager(log: (String) -> Unit): ClientKeyManager {
        cached?.let { return it }
        val km = if (file.baseFile.exists()) load() else create(log)
        log("identity: client key ready (${km.certificate.subjectX500Principal.name}, valid until ${km.certificate.notAfter})")
        cached = km
        return km
    }

    private fun create(log: (String) -> Unit): ClientKeyManager {
        log("identity: generating the phone's RSA-2048 client key (one time only)")
        val keys = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.genKeyPair()
        val now = System.currentTimeMillis()
        val cert = SelfSignedCertificate.generate(keys, "kapraulit-tvremote", Date(now - DAY), Date(now + 30L * 365 * DAY))

        val plain = ByteArrayOutputStream().also { bytes ->
            DataOutputStream(bytes).use {
                it.writeInt(FORMAT)
                val key = keys.private.encoded
                it.writeInt(key.size); it.write(key)
                val der = cert.encoded
                it.writeInt(der.size); it.write(der)
            }
        }.toByteArray()
        val cipher = Cipher.getInstance(AES_MODE).apply { init(Cipher.ENCRYPT_MODE, wrapKey(create = true)) }
        val sealed = cipher.doFinal(plain)
        plain.fill(0)

        val out = file.startWrite()
        try {
            DataOutputStream(out).apply {
                writeInt(cipher.iv.size); write(cipher.iv)
                writeInt(sealed.size); write(sealed)
                flush()
            }
            file.finishWrite(out)
        } catch (e: Exception) {
            file.failWrite(out)
            throw e
        }
        return ClientKeyManager(keys.private, arrayOf(cert))
    }

    private fun load(): ClientKeyManager {
        try {
            val input = DataInputStream(ByteArrayInputStream(file.readFully()))
            val iv = ByteArray(input.readInt()).also { input.readFully(it) }
            val sealed = ByteArray(input.readInt()).also { input.readFully(it) }
            val key = wrapKey(create = false) ?: throw Unavailable("The key that protects this phone's remote identity is missing")
            val plain = Cipher.getInstance(AES_MODE).apply { init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, iv)) }.doFinal(sealed)
            val data = DataInputStream(ByteArrayInputStream(plain))
            check(data.readInt() == FORMAT) { "unknown identity format" }
            val pkcs8 = ByteArray(data.readInt()).also { data.readFully(it) }
            val der = ByteArray(data.readInt()).also { data.readFully(it) }
            plain.fill(0)
            val private = KeyFactory.getInstance("RSA").generatePrivate(PKCS8EncodedKeySpec(pkcs8))
            pkcs8.fill(0)
            val cert = CertificateFactory.getInstance("X.509").generateCertificate(der.inputStream()) as X509Certificate
            return ClientKeyManager(private, arrayOf(cert))
        } catch (e: Unavailable) {
            throw e
        } catch (e: Exception) {
            throw Unavailable("This phone's remote identity couldn't be read (${e.javaClass.simpleName})", e)
        }
    }

    private fun wrapKey(create: Boolean): SecretKey? {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(WRAP_ALIAS, null) as? SecretKey)?.let { return it }
        if (!create) return null
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(
                KeyGenParameterSpec.Builder(WRAP_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .build(),
            )
        }.generateKey()
    }

    private companion object {
        const val WRAP_ALIAS = "tvremote-identity-wrap-v1"
        const val AES_MODE = "AES/GCM/NoPadding"
        const val FORMAT = 1
        const val DAY = 24L * 3600 * 1000
    }
}
