package com.kapraulit.tvremote.protocol

import java.math.BigInteger
import java.security.MessageDigest
import java.security.interfaces.RSAPublicKey

/**
 * The pairing proof, ported from androidtvremote2 `pairing.py` (`async_finish_pairing`).
 *
 * The TV shows 6 hex digits. The first two are a checksum, the last four are the secret.
 *
 *   hash = SHA-256( client.modulus | client.exponent | server.modulus | server.exponent | secret )
 *
 * Every number is the minimal unsigned big-endian encoding (Python `int.to_bytes` with
 * `(bit_length + 7) // 8` bytes). Java's `BigInteger.toByteArray()` adds a leading 0x00 sign
 * byte when the top bit is set, which is always the case for an RSA modulus, so it has to be
 * stripped. `secret` is the last four hex digits decoded to two bytes.
 *
 * The code is right when hash[0] equals the first two digits. The full hash is sent as the secret.
 */
object PairingSecret {

    class InvalidCode(message: String) : Exception(message)

    /** Upper-cases and strips spaces; throws [InvalidCode] unless it is 6 hex digits. */
    fun normalize(code: String): String {
        val c = code.filterNot { it.isWhitespace() }.uppercase()
        if (c.length != 6) throw InvalidCode("The code has 6 characters")
        if (!c.all { it in '0'..'9' || it in 'A'..'F' }) throw InvalidCode("The code uses only 0–9 and A–F")
        return c
    }

    fun compute(client: RSAPublicKey, server: RSAPublicKey, code: String): ByteArray {
        val c = normalize(code)
        val md = MessageDigest.getInstance("SHA-256")
        md.update(unsigned(client.modulus))
        md.update(unsigned(client.publicExponent))
        md.update(unsigned(server.modulus))
        md.update(unsigned(server.publicExponent))
        md.update(hex(c.substring(2)))
        return md.digest()
    }

    /** True when the checksum digits match the hash, i.e. the code was typed correctly. */
    fun checksumMatches(secret: ByteArray, code: String): Boolean =
        (secret[0].toInt() and 0xFF) == normalize(code).substring(0, 2).toInt(16)

    internal fun unsigned(value: BigInteger): ByteArray {
        val bytes = value.toByteArray()
        return if (bytes.size > 1 && bytes[0] == 0.toByte()) bytes.copyOfRange(1, bytes.size) else bytes
    }

    internal fun hex(s: String): ByteArray = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
}
