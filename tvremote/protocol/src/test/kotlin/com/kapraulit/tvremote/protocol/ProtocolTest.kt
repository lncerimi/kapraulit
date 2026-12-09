package com.kapraulit.tvremote.protocol

import java.math.BigInteger
import java.security.interfaces.RSAPublicKey
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class ProtocolTest {

    /** Vector produced by tools/make_test_vectors.py with the androidtvremote2 reference code. */
    @Test
    fun pairingHashMatchesReferenceImplementation() {
        val json = javaClass.getResourceAsStream("/pairing_vector.json")!!.bufferedReader().readText()
        val code = Regex("\"code\": \"(\\w+)\"").find(json)!!.groupValues[1]
        val secretHex = Regex("\"secret_hex\": \"(\\w+)\"").find(json)!!.groupValues[1]
        val client = loadP12("client").second.publicKey as RSAPublicKey
        val server = loadP12("server").second.publicKey as RSAPublicKey
        val secret = PairingSecret.compute(client, server, code)
        assertEquals(secretHex, secret.joinToString("") { "%02x".format(it) })
        assertTrue(PairingSecret.checksumMatches(secret, code))
        assertTrue(PairingSecret.checksumMatches(secret, code.lowercase()))
        // A one-digit typo in the secret part changes the hash.
        assertFalse(PairingSecret.compute(client, server, code.dropLast(1) + "3").contentEquals(secret))
    }

    @Test
    fun codeValidation() {
        for (bad in listOf("", "12345", "1234567", "12G456")) {
            try { PairingSecret.normalize(bad); fail(bad) } catch (_: PairingSecret.InvalidCode) {}
        }
        assertEquals("ABC123", PairingSecret.normalize(" abc 123 "))
    }

    @Test
    fun pairThenRemoteSession() {
        FakeTv().use { tv ->
            val km = clientKeyManager()
            val pin = pair(tv, km)
            assertEquals(publicKeyPin(tv.serverCert), pin)

            val session = RemoteSession("127.0.0.1", km, pin, object : RemoteSession.Listener {}, port = tv.remotePort)
            session.connect()
            assertEquals(true, session.state.poweredOn)
            assertEquals("Fake", session.state.vendor)

            // Acceptance test 5 in miniature: 50 rapid presses arrive complete and in order.
            val sent = (0 until 50).map { listOf(19, 20, 21, 22, 23)[it % 5] }
            sent.forEach { assertTrue(session.sendKey(it)) }
            waitFor { tv.keysReceived.size >= 50 }
            Thread.sleep(200)
            assertEquals(sent, tv.keysReceived.toList())
            assertEquals(50L, session.keysSent.get())

            // Keepalive: pings are answered.
            waitFor { tv.pongs.get() >= 3 }

            // Text with spaces arrives intact.
            assertTrue(session.sendText("the quick brown fox"))
            waitFor { tv.textsReceived.isNotEmpty() }
            assertEquals("the quick brown fox", tv.textsReceived[0])
            session.close()
            assertFalse(session.sendKey(19))
        }
    }

    @Test
    fun typoIsCaughtLocallyAndRetryWorksOnSameConnection() {
        FakeTv().use { tv ->
            PairingClient("127.0.0.1", clientKeyManager(), "test", port = tv.pairingPort).use { p ->
                p.start()
                val right = tv.lastShownCode!!
                val typo = right.substring(0, 2) + "BEEF".takeIf { it != right.substring(2) }!!
                // Find the first typo whose checksum fails locally (almost all of them).
                try { p.finish(typo); fail("typo accepted") } catch (_: PairingSecret.InvalidCode) {}
                p.finish(right)
            }
        }
    }

    @Test
    fun wrongSecretThatPassesChecksumIsRejectedByTv() {
        FakeTv().use { tv ->
            val km = clientKeyManager()
            PairingClient("127.0.0.1", km, "test", port = tv.pairingPort).use { p ->
                p.start()
                val right = tv.lastShownCode!!
                val client = km.certificate.publicKey as RSAPublicKey
                val server = tv.serverCert.publicKey as RSAPublicKey
                // Brute-force a different secret whose checksum collides, so it reaches the TV.
                val collide = (0 until 0x10000).map { "%04X".format(it) }
                    .filter { it != right.substring(2) }
                    .map { right.substring(0, 2) + it }
                    .first { PairingSecret.checksumMatches(PairingSecret.compute(client, server, it), it) }
                try { p.finish(collide); fail("accepted") } catch (_: PairingClient.PairingFailed) {}
            }
            // Recoverable: a fresh attempt pairs fine.
            pair(tv, km)
        }
    }

    @Test
    fun changedDeviceKeyFailsLoudly() {
        FakeTv().use { tv ->
            val km = clientKeyManager()
            pair(tv, km)
            val wrongPin = publicKeyPin(loadP12("client").second) // any other key
            try {
                RemoteSession("127.0.0.1", km, wrongPin, object : RemoteSession.Listener {}, port = tv.remotePort).connect()
                fail("connected with wrong pin")
            } catch (e: SessionFailure.KeyChanged) {
                assertEquals(publicKeyPin(tv.serverCert), e.mismatch.observed)
            }
        }
    }

    @Test
    fun unpairedClientIsRejected() {
        FakeTv().use { tv ->
            try {
                RemoteSession("127.0.0.1", clientKeyManager(), publicKeyPin(tv.serverCert), object : RemoteSession.Listener {}, port = tv.remotePort, readyTimeoutMs = 1500).connect()
                fail("connected without pairing")
            } catch (e: SessionFailure) {
                assertTrue(e is SessionFailure.Rejected || e is SessionFailure.Lost)
            }
        }
    }

    @Test
    fun unreachableIsReportedQuickly() {
        val port = java.net.ServerSocket(0).use { it.localPort } // nothing listens here now
        val t0 = System.nanoTime()
        try {
            RemoteSession("127.0.0.1", clientKeyManager(), "x", object : RemoteSession.Listener {}, port = port).connect()
            fail()
        } catch (e: SessionFailure.Unreachable) {}
        assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0) < 4000)
    }

    @Test
    fun silentDeviceIsDetectedAndReported() {
        FakeTv().use { tv ->
            val km = clientKeyManager()
            val pin = pair(tv, km)
            val closed = CountDownLatch(1)
            var failure: SessionFailure? = null
            val session = RemoteSession("127.0.0.1", km, pin, object : RemoteSession.Listener {
                override fun onClosed(f: SessionFailure) { failure = f; closed.countDown() }
            }, port = tv.remotePort, idleTimeoutMs = 700)
            session.connect()
            tv.silent = true
            assertTrue(closed.await(5, TimeUnit.SECONDS))
            assertTrue(failure is SessionFailure.Lost)
            assertFalse(session.isOpen)
        }
    }

    /** The certificate the app generates: parses, verifies, and pairs end to end. */
    @Test
    fun generatedCertificatePairsAndConnects() {
        val keys = java.security.KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.genKeyPair()
        val now = System.currentTimeMillis()
        val cert = SelfSignedCertificate.generate(keys, "kapraulit-tvremote", java.util.Date(now - 86_400_000), java.util.Date(now + 30L * 365 * 86_400_000))
        cert.verify(keys.public)
        cert.checkValidity()
        assertEquals(3, cert.version)
        assertEquals(0, cert.basicConstraints)
        assertEquals(BigInteger.valueOf(1000), cert.serialNumber)
        assertEquals("CN=kapraulit-tvremote", cert.subjectX500Principal.name)
        assertEquals(listOf(listOf<Any>(2, "kapraulit-tvremote")), cert.subjectAlternativeNames.map { it.toList() })
        FakeTv().use { tv ->
            val km = ClientKeyManager(keys.private, arrayOf(cert))
            val pin = pair(tv, km)
            val session = RemoteSession("127.0.0.1", km, pin, object : RemoteSession.Listener {}, port = tv.remotePort)
            session.connect()
            assertTrue(session.sendKey(23))
            waitFor { tv.keysReceived.isNotEmpty() }
            session.close()
        }
    }

    private fun pair(tv: FakeTv, km: ClientKeyManager): String =
        PairingClient("127.0.0.1", km, "test", port = tv.pairingPort).use { p ->
            p.start()
            p.finish(tv.lastShownCode!!)
            publicKeyPin(p.serverCertificate!!)
        }

    private fun waitFor(cond: () -> Boolean) {
        val end = System.currentTimeMillis() + 5000
        while (!cond()) {
            if (System.currentTimeMillis() > end) fail("timed out")
            Thread.sleep(20)
        }
    }
}
