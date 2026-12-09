package com.kapraulit.tvremote.protocol

import java.io.ByteArrayOutputStream
import java.math.BigInteger
import java.security.KeyPair
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Builds the client certificate the way androidtvremote2's `certificate_generator.py` does:
 * self-signed, SHA256withRSA, serial 1000, CN = SAN DNS name, BasicConstraints(ca=true,
 * pathLen=0), both extensions non-critical. Hand-encoded DER, so no BouncyCastle dependency.
 */
object SelfSignedCertificate {

    fun generate(keys: KeyPair, name: String, notBefore: Date, notAfter: Date): X509Certificate {
        val sigAlg = seq(SHA256_WITH_RSA, NULL)
        val dn = seq(set(seq(OID_CN, tlv(0x0C, name.toByteArray()))))
        val extensions = tlv(
            0xA3,
            seq(
                seq(OID_BASIC_CONSTRAINTS, tlv(0x04, seq(byteArrayOf(0x01, 0x01, 0xFF.toByte()), integer(BigInteger.ZERO)))),
                seq(OID_SAN, tlv(0x04, seq(tlv(0x82, name.toByteArray())))),
            ),
        )
        val tbs = seq(
            byteArrayOf(0xA0.toByte(), 0x03, 0x02, 0x01, 0x02), // [0] version v3
            integer(BigInteger.valueOf(1000)),
            sigAlg,
            dn,
            seq(time(notBefore), time(notAfter)),
            dn,
            keys.public.encoded, // SubjectPublicKeyInfo, already DER
            extensions,
        )
        val signature = Signature.getInstance("SHA256withRSA").run {
            initSign(keys.private)
            update(tbs)
            sign()
        }
        val der = seq(tbs, sigAlg, tlv(0x03, byteArrayOf(0) + signature))
        return CertificateFactory.getInstance("X.509").generateCertificate(der.inputStream()) as X509Certificate
    }

    private val SHA256_WITH_RSA = hex("06092A864886F70D01010B")
    private val NULL = hex("0500")
    private val OID_CN = hex("0603550403")
    private val OID_BASIC_CONSTRAINTS = hex("0603551D13")
    private val OID_SAN = hex("0603551D11")

    private fun time(d: Date): ByteArray {
        val utc = TimeZone.getTimeZone("UTC")
        val year = java.util.Calendar.getInstance(utc).apply { time = d }.get(java.util.Calendar.YEAR)
        // RFC 5280: UTCTime through 2049, GeneralizedTime from 2050.
        return if (year < 2050) tlv(0x17, fmt("yyMMddHHmmss'Z'", d).toByteArray())
        else tlv(0x18, fmt("yyyyMMddHHmmss'Z'", d).toByteArray())
    }

    private fun fmt(pattern: String, d: Date) =
        SimpleDateFormat(pattern, Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }.format(d)

    private fun integer(v: BigInteger) = tlv(0x02, v.toByteArray())
    private fun seq(vararg parts: ByteArray) = tlv(0x30, concat(parts))
    private fun set(vararg parts: ByteArray) = tlv(0x31, concat(parts))

    private fun concat(parts: Array<out ByteArray>): ByteArray =
        ByteArrayOutputStream().apply { parts.forEach { write(it) } }.toByteArray()

    private fun tlv(tag: Int, value: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(tag)
        val n = value.size
        when {
            n < 0x80 -> out.write(n)
            n < 0x100 -> { out.write(0x81); out.write(n) }
            n < 0x10000 -> { out.write(0x82); out.write(n shr 8); out.write(n and 0xFF) }
            else -> { out.write(0x83); out.write(n shr 16); out.write((n shr 8) and 0xFF); out.write(n and 0xFF) }
        }
        out.write(value)
        return out.toByteArray()
    }

    private fun hex(s: String) = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
}
