package app.kyrn.link.crypto

import org.bouncycastle.crypto.generators.MLKEMKeyPairGenerator
import org.bouncycastle.crypto.params.MLKEMKeyGenerationParameters
import org.bouncycastle.crypto.params.MLKEMParameters
import org.bouncycastle.crypto.params.MLKEMPublicKeyParameters
import org.bouncycastle.math.ec.rfc7748.X25519
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.security.SecureRandom
import java.util.Random

class LinkCryptoMalformedInputTest {
    companion object {
        private const val FUZZ_SEED = 0x4B59524E_B301L
    }

    private fun buildValidClientInit(): ByteArray {
        val sr = SecureRandom()
        val nonce = ByteArray(32).also { sr.nextBytes(it) }
        val xPriv = ByteArray(32).also { X25519.generatePrivateKey(sr, it) }
        val xPub = ByteArray(32).also { X25519.generatePublicKey(xPriv, 0, it, 0) }
        xPriv.fill(0)
        val kpg = MLKEMKeyPairGenerator()
        kpg.init(MLKEMKeyGenerationParameters(sr, MLKEMParameters.ml_kem_768))
        val kp = kpg.generateKeyPair()
        val ek = (kp.public as MLKEMPublicKeyParameters).encoded
        return LinkHandshake.encodeClientInit(nonce, xPub, ek)
    }

    private fun buildValidServerResp(): ByteArray {
        val sr = SecureRandom()
        val nonce = ByteArray(32).also { sr.nextBytes(it) }
        val xPriv = ByteArray(32).also { X25519.generatePrivateKey(sr, it) }
        val xPub = ByteArray(32).also { X25519.generatePublicKey(xPriv, 0, it, 0) }
        xPriv.fill(0)
        val ct = ByteArray(LinkCryptoConstants.MLKEM768_CT_BYTES).also { sr.nextBytes(it) }
        return LinkHandshake.encodeServerResp(nonce, xPub, ct)
    }

    @Test
    fun fixedSeedFuzzClientInitAndServerRespRejectMalformedCleanly() {
        val rng = Random(FUZZ_SEED)
        val validInit = buildValidClientInit()
        val validResp = buildValidServerResp()

        val badInitLengths = listOf(0, 1, 5, 6, 69, 70, 1_253, 1_255, 4_096)
        for (len in badInitLengths) {
            val buf = ByteArray(len)
            rng.nextBytes(buf)
            assertClientInitRejected(buf)
        }
        val badRespLengths = listOf(0, 1, 5, 6, 69, 70, 1_157, 1_159, 4_096)
        for (len in badRespLengths) {
            val buf = ByteArray(len)
            rng.nextBytes(buf)
            assertServerRespRejected(buf)
        }

        for (headerIdx in 0..5) {
            val mutatedInit = validInit.copyOf()
            mutatedInit[headerIdx] = (mutatedInit[headerIdx].toInt() xor 0xFF).toByte()
            assertClientInitRejected(mutatedInit)

            val mutatedResp = validResp.copyOf()
            mutatedResp[headerIdx] = (mutatedResp[headerIdx].toInt() xor 0xFF).toByte()
            assertServerRespRejected(mutatedResp)
        }

        repeat(250) {
            val len = rng.nextInt(2_048)
            val blob = ByteArray(len).also { rng.nextBytes(it) }
            if (len >= 6 && rng.nextBoolean()) {
                System.arraycopy(validInit, 0, blob, 0, 6)
            }
            if (len != LinkCryptoConstants.CLIENT_INIT_BYTES) {
                assertClientInitRejected(blob)
            } else {
                try {
                    LinkHandshake.parseClientInit(blob)
                } catch (_: LinkHandshakeException) {
                }
            }

            if (len != LinkCryptoConstants.SERVER_RESP_BYTES) {
                assertServerRespRejected(blob)
            } else {
                try {
                    LinkHandshake.parseServerResp(blob)
                } catch (_: LinkHandshakeException) {
                }
            }
        }
    }

    @Test
    fun invalidMlkemModulusAndLowOrderX25519KeysRejectedFailClosed() {
        val badModulusInit = buildValidClientInit()
        badModulusInit[70] = 0xFF.toByte()
        badModulusInit[71] = 0xFF.toByte()
        assertClientInitRejected(badModulusInit)

        val boundaryModulusInit = buildValidClientInit()
        boundaryModulusInit[70] = 0x01.toByte()
        boundaryModulusInit[71] = 0x0D.toByte()
        assertClientInitRejected(boundaryModulusInit)

        val lowOrderPoints = listOf(
            ByteArray(32),
            ByteArray(32).also { it[0] = 0x01 },
            byteArrayOf(
                0xE0.toByte(), 0xEB.toByte(), 0x7A, 0x7C, 0x3B, 0x41, 0xB8.toByte(), 0xAE.toByte(),
                0x16, 0x56, 0xE3.toByte(), 0xFA.toByte(), 0xF1.toByte(), 0x9F.toByte(), 0xC4.toByte(), 0x6A,
                0xDA.toByte(), 0x09, 0x8D.toByte(), 0xEB.toByte(), 0x9C.toByte(), 0x32, 0xB1.toByte(), 0xFD.toByte(),
                0x86.toByte(), 0x62, 0x05, 0x16, 0x5F, 0x49, 0xB8.toByte(), 0x00
            )
        )
        for (badPoint in lowOrderPoints) {
            val badInit = buildValidClientInit()
            System.arraycopy(badPoint, 0, badInit, 38, 32)
            var capturedPriv: ByteArray? = null
            try {
                LinkHandshake.respondInternal(
                    input = ByteArrayInputStream(badInit),
                    output = ByteArrayOutputStream()
                ) { xPriv -> capturedPriv = xPriv }
                fail("Responder must reject low-order X25519 public key")
            } catch (_: LinkHandshakeException) {
            }
            assertNotNull(capturedPriv)
            assertTrue(capturedPriv!!.all { it == 0.toByte() })

            val badResp = buildValidServerResp()
            System.arraycopy(badPoint, 0, badResp, 38, 32)
            var initPriv: ByteArray? = null
            try {
                LinkHandshake.initiateInternal(
                    input = ByteArrayInputStream(badResp),
                    output = ByteArrayOutputStream()
                ) { xPriv, _ -> initPriv = xPriv }
                fail("Initiator must reject low-order X25519 public key")
            } catch (_: LinkHandshakeException) {
            }
            assertNotNull(initPriv)
            assertTrue(initPriv!!.all { it == 0.toByte() })
        }

        try {
            LinkHandshake.deriveSessionKeys(
                role = LinkRole.INITIATOR,
                clientInitBytes = buildValidClientInit(),
                serverRespBytes = buildValidServerResp(),
                ssX25519 = ByteArray(32),
                ssMlkem = ByteArray(32) { 0x01 }
            )
            fail("deriveSessionKeys must reject all-zero X25519 shared secret")
        } catch (_: LinkHandshakeException) {
        }
    }

    @Test
    fun fixedSeedFuzzRecordChannelLengthsTruncationsAndGarbageFailClosed() {
        val rng = Random(FUZZ_SEED)

        fun freshTestKeys(): LinkSessionKeys = LinkHandshake.deriveSessionKeys(
            role = LinkRole.RESPONDER,
            clientInitBytes = ByteArray(LinkCryptoConstants.CLIENT_INIT_BYTES) { 0x21 },
            serverRespBytes = ByteArray(LinkCryptoConstants.SERVER_RESP_BYTES) { 0x32 },
            ssX25519 = ByteArray(32) { 0x43 },
            ssMlkem = ByteArray(32) { 0x54 }
        )

        val badLengths = listOf(0, 1, 16, 36_865, 1_000_000, Int.MAX_VALUE, Int.MIN_VALUE, -1)
        for (badLen in badLengths) {
            val prefix = ByteArray(4)
            LinkCryptoConstants.putIntBE(prefix, 0, badLen)
            val ch = LinkCipherChannel(ByteArrayInputStream(prefix), ByteArrayOutputStream(), freshTestKeys())
            try {
                ch.recvRecord()
                fail("Length $badLen must fail closed")
            } catch (_: LinkChannelException) {
            }
            assertTrue(ch.isClosed)
            val (s, r) = ch.rawKeyArraysForZeroizationCheck()
            assertTrue(s.all { it == 0.toByte() })
            assertTrue(r.all { it == 0.toByte() })
        }

        for (badSendSize in listOf(0, LinkCryptoConstants.MAX_RECORD_PLAINTEXT_BYTES + 1)) {
            val ch = LinkCipherChannel(ByteArrayInputStream(ByteArray(0)), ByteArrayOutputStream(), freshTestKeys())
            try {
                ch.sendRecord(ByteArray(badSendSize))
                fail("Send plaintext size $badSendSize must fail closed")
            } catch (_: LinkChannelException) {
            }
            assertTrue(ch.isClosed)
            val (s, r) = ch.rawKeyArraysForZeroizationCheck()
            assertTrue(s.all { it == 0.toByte() })
            assertTrue(r.all { it == 0.toByte() })
        }

        repeat(200) { i ->
            val wire = if (i % 2 == 0) {
                val len = 17 + rng.nextInt(512)
                val actualBody = if (rng.nextBoolean()) len else rng.nextInt(len)
                ByteArray(4 + actualBody).also { buf ->
                    LinkCryptoConstants.putIntBE(buf, 0, len)
                    val body = ByteArray(actualBody).also { rng.nextBytes(it) }
                    System.arraycopy(body, 0, buf, 4, body.size)
                }
            } else {
                ByteArray(rng.nextInt(256)).also { rng.nextBytes(it) }
            }
            val ch = LinkCipherChannel(ByteArrayInputStream(wire), ByteArrayOutputStream(), freshTestKeys())
            try {
                ch.recvRecord()
                fail("Fuzzed record $i must fail authentication/framing")
            } catch (_: LinkChannelException) {
            }
            assertTrue(ch.isClosed)
            val (s, r) = ch.rawKeyArraysForZeroizationCheck()
            assertTrue(s.all { it == 0.toByte() })
            assertTrue(r.all { it == 0.toByte() })
        }
    }

    @Test
    fun fixedSeedFuzzHelloPayloadsFramesUtf8AndControlChars() {
        val rng = Random(FUZZ_SEED)
        val alice = InMemoryLinkHelloSigner.generate()
        val bob = InMemoryLinkHelloSigner.generate()
        val transcript = ByteArray(32).also { rng.nextBytes(it) }

        try {
            val baseValid = LinkHello.buildPayload(
                localRole = LinkRole.RESPONDER,
                transcriptHash = transcript,
                signer = bob,
                capabilities = LinkCryptoConstants.CAP_GATEWAY_ONLINE,
                nickname = "ValidBob",
                unixTsSec = 1_750_000_000L
            )

            assertHelloPayloadRejected(baseValid + byteArrayOf(0x00), transcript, alice.accountPubkeyBytes)

            for (len in listOf(0, 1, 50, 109, baseValid.size - 1)) {
                assertHelloPayloadRejected(baseValid.copyOf(len), transcript, alice.accountPubkeyBytes)
            }

            val invalidUtf8Nicknames = listOf(
                byteArrayOf(0xFF.toByte()),
                byteArrayOf(0xC0.toByte(), 0xAF.toByte()),
                byteArrayOf(0xE2.toByte(), 0x82.toByte()),
                byteArrayOf(0xED.toByte(), 0xA0.toByte(), 0x80.toByte()),
                byteArrayOf(0xF4.toByte(), 0x90.toByte(), 0x80.toByte(), 0x80.toByte())
            )
            for (badNick in invalidUtf8Nicknames) {
                val payload = buildHelloWithRawNickname(baseValid, badNick)
                assertHelloPayloadRejected(payload, transcript, alice.accountPubkeyBytes)
            }

            val forbiddenControlNicknames = listOf(
                byteArrayOf(0x00),
                "A\nB".toByteArray(Charsets.UTF_8),
                "A\rB".toByteArray(Charsets.UTF_8),
                "A\tB".toByteArray(Charsets.UTF_8),
                byteArrayOf(0x1B, '['.code.toByte(), '3'.code.toByte(), '1'.code.toByte(), 'm'.code.toByte()),
                byteArrayOf(0x7F),
                "\u0085".toByteArray(Charsets.UTF_8),
                "Bob\u202Etxt".toByteArray(Charsets.UTF_8),
                "Line\u2028Sep".toByteArray(Charsets.UTF_8)
            )
            for (ctrlNick in forbiddenControlNicknames) {
                val payload = buildHelloWithRawNickname(baseValid, ctrlNick)
                assertHelloPayloadRejected(payload, transcript, alice.accountPubkeyBytes)
            }

            val oversizeNick = ByteArray(49) { 'A'.code.toByte() }
            assertHelloPayloadRejected(
                buildHelloWithRawNickname(baseValid, oversizeNick),
                transcript,
                alice.accountPubkeyBytes
            )

            val dirtyLong = "Hi\u0000\n\u202E" + "🔥".repeat(20)
            val sanitizedBytes = LinkHello.sanitizeNicknameToUtf8(dirtyLong)
            assertTrue(sanitizedBytes.size <= LinkCryptoConstants.HELLO_MAX_NICKNAME_BYTES)
            val builtDirty = LinkHello.buildPayload(
                localRole = LinkRole.RESPONDER,
                transcriptHash = transcript,
                signer = bob,
                nickname = dirtyLong,
                unixTsSec = 1_750_000_000L
            )
            val parsedClean = LinkHello.parseAndVerifyPayload(
                payload = builtDirty,
                expectedRemoteRole = LinkRole.RESPONDER,
                transcriptHash = transcript,
                ownAccountPubkey = alice.accountPubkeyBytes
            )
            assertEquals("Hi" + "🔥".repeat(11), parsedClean.nickname)

            val validFrame = LinkHello.wrapHelloFrame(baseValid)
            for (badFrame in listOf(
                ByteArray(0),
                validFrame.copyOf(5),
                validFrame + byteArrayOf(0x00),
                validFrame.copyOf().also { it[0] = 0x02 },
                validFrame.copyOf().also { it[1] = 0x02 },
                validFrame.copyOf().also { LinkCryptoConstants.putIntBE(it, 2, baseValid.size - 1) }
            )) {
                try {
                    LinkHello.unwrapHelloFrame(badFrame)
                    fail("Malformed HELLO frame must be rejected")
                } catch (_: LinkHelloException) {
                }
            }

            repeat(300) {
                val len = rng.nextInt(256)
                val blob = ByteArray(len).also { rng.nextBytes(it) }
                assertHelloPayloadRejected(blob, transcript, alice.accountPubkeyBytes)
                try {
                    LinkHello.unwrapHelloFrame(blob)
                    assertHelloPayloadRejected(
                        LinkHello.unwrapHelloFrame(blob),
                        transcript,
                        alice.accountPubkeyBytes
                    )
                } catch (_: LinkHelloException) {
                }
            }
        } finally {
            alice.close()
            bob.close()
        }
    }

    @Test
    fun throttleEnforcesGlobalCapsExponentialBackoffLruBoundAndPreCryptoGuard() {
        var nowMs = 10_000L
        val throttle = LinkHandshakeThrottle(clockMs = { nowMs })

        assertNull(throttle.acquireHandshakePermit(""))
        assertNull(throttle.acquireHandshakePermit("   "))
        assertNull(throttle.acquireHandshakePermit("x".repeat(129)))
        assertNull(throttle.acquireLinkPermit(""))

        val h1 = throttle.acquireHandshakePermit("AA:BB:CC:DD:EE:01")
        assertNotNull(h1)
        assertNull(throttle.acquireHandshakePermit("aa:bb:cc:dd:ee:01"))
        val h2 = throttle.acquireHandshakePermit("AA:BB:CC:DD:EE:02")
        assertNotNull(h2)
        assertNull(throttle.acquireHandshakePermit("AA:BB:CC:DD:EE:03"))
        assertEquals(2, throttle.activeHandshakeCount())

        h1!!.release(succeeded = true)
        h1.release(succeeded = true)
        assertEquals(1, throttle.activeHandshakeCount())
        h2!!.release(succeeded = true)
        assertEquals(0, throttle.activeHandshakeCount())

        throttle.acquireHandshakePermit("peer-3")!!.release(succeeded = true)
        throttle.acquireHandshakePermit("peer-4")!!.release(succeeded = true)
        nowMs = 10_999L
        assertNull(throttle.acquireHandshakePermit("peer-5"))
        nowMs = 11_000L
        throttle.acquireHandshakePermit("peer-5")!!.release(succeeded = true)

        nowMs = 20_000L
        throttle.acquireHandshakePermit("flaky-peer")!!.release(succeeded = false)
        nowMs = 24_999L
        assertNull(throttle.acquireHandshakePermit("flaky-peer"))
        nowMs = 25_000L
        throttle.acquireHandshakePermit("flaky-peer")!!.release(succeeded = false)
        nowMs = 39_999L
        assertNull(throttle.acquireHandshakePermit("flaky-peer"))
        nowMs = 40_000L
        throttle.acquireHandshakePermit("flaky-peer")!!.release(succeeded = false)
        nowMs = 99_999L
        assertNull(throttle.acquireHandshakePermit("flaky-peer"))
        nowMs = 100_000L
        throttle.acquireHandshakePermit("flaky-peer")!!.release(succeeded = false)
        nowMs = 159_999L
        assertNull(throttle.acquireHandshakePermit("flaky-peer"))
        nowMs = 160_000L
        val genBeforeReset = throttle.currentGeneration()
        throttle.acquireHandshakePermit("flaky-peer")!!.release(succeeded = true)
        throttle.recordHelloVerified("flaky-peer", genBeforeReset)
        nowMs = 164_999L
        assertNull(throttle.acquireHandshakePermit("flaky-peer"))
        nowMs = 165_000L
        throttle.acquireHandshakePermit("flaky-peer")!!.release(succeeded = true)

        val poisonInput = object : InputStream() {
            override fun read(): Int {
                throw AssertionError("InputStream must NOT be read when throttle rejects")
            }
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                throw AssertionError("InputStream must NOT be read when throttle rejects")
            }
        }
        try {
            LinkHandshake.respond(
                input = poisonInput,
                output = ByteArrayOutputStream(),
                throttle = throttle,
                peerKey = "flaky-peer"
            )
            fail("Expected LinkThrottleRejectedException before reading stream")
        } catch (_: LinkThrottleRejectedException) {
        }

        throttle.clear()
        nowMs = 200_000L
        val activeLink1 = throttle.acquireLinkPermit("pinned-link-1")
        val activeLink2 = throttle.acquireLinkPermit("pinned-link-2")
        val activeLink3 = throttle.acquireLinkPermit("pinned-link-3")
        val activeLink4 = throttle.acquireLinkPermit("pinned-link-4")
        assertNotNull(activeLink1)
        assertNotNull(activeLink2)
        assertNotNull(activeLink3)
        assertNotNull(activeLink4)
        assertNull(throttle.acquireLinkPermit("pinned-link-1"))
        assertNull(throttle.acquireLinkPermit("pinned-link-5"))
        assertEquals(4, throttle.activeLinkCount())

        val rng = Random(FUZZ_SEED)
        for (i in 0 until 1_000) {
            nowMs += 300L
            val spoof = "spoof-%08x-%d".format(rng.nextInt(), i)
            throttle.acquireHandshakePermit(spoof)?.release(succeeded = false)
            assertTrue(
                "Tracked peer table must never exceed 128",
                throttle.trackedPeerCount() <= LinkHandshakeThrottle.DEFAULT_MAX_TRACKED_PEERS
            )
        }
        assertEquals(4, throttle.activeLinkCount())
        assertNull(throttle.acquireLinkPermit("pinned-link-1"))

        nowMs += 1_000L
        val staleHs = throttle.acquireHandshakePermit("same-peer")
        assertNotNull(staleHs)
        throttle.clear()
        assertEquals(0, throttle.trackedPeerCount())
        assertEquals(0, throttle.activeHandshakeCount())
        assertEquals(0, throttle.activeLinkCount())
        val freshHs = throttle.acquireHandshakePermit("same-peer")
        val freshLink = throttle.acquireLinkPermit("pinned-link-1")
        assertNotNull(freshHs)
        assertNotNull(freshLink)
        staleHs!!.release(succeeded = false)
        activeLink1!!.close()
        activeLink2!!.close()
        activeLink3!!.close()
        activeLink4!!.close()
        assertEquals(1, throttle.activeHandshakeCount())
        assertEquals(1, throttle.activeLinkCount())
        freshHs!!.release(succeeded = true)
        freshLink!!.close()
        assertEquals(0, throttle.activeHandshakeCount())
        assertEquals(0, throttle.activeLinkCount())
    }

    private fun buildHelloWithRawNickname(validBasePayload: ByteArray, rawNickBytes: ByteArray): ByteArray {
        val out = ByteArray(LinkCryptoConstants.HELLO_MIN_BYTES + rawNickBytes.size)
        System.arraycopy(validBasePayload, 0, out, 0, 108)
        LinkCryptoConstants.putUShortBE(out, 108, rawNickBytes.size)
        System.arraycopy(rawNickBytes, 0, out, 110, rawNickBytes.size)
        return out
    }

    private fun assertClientInitRejected(bytes: ByteArray) {
        try {
            LinkHandshake.parseClientInit(bytes)
            fail("Expected ClientInit (${bytes.size} B) to be rejected")
        } catch (_: LinkHandshakeException) {
        }
    }

    private fun assertServerRespRejected(bytes: ByteArray) {
        try {
            LinkHandshake.parseServerResp(bytes)
            fail("Expected ServerResp (${bytes.size} B) to be rejected")
        } catch (_: LinkHandshakeException) {
        }
    }

    private fun assertHelloPayloadRejected(
        payload: ByteArray,
        transcriptHash: ByteArray,
        ownPubkey: ByteArray
    ) {
        try {
            LinkHello.parseAndVerifyPayload(
                payload = payload,
                expectedRemoteRole = LinkRole.RESPONDER,
                transcriptHash = transcriptHash,
                ownAccountPubkey = ownPubkey
            )
            fail("Expected malformed HELLO payload (${payload.size} B) to be rejected")
        } catch (_: LinkHelloException) {
        }
    }
}
