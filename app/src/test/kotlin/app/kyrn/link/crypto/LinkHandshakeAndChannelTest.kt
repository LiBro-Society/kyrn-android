package app.kyrn.link.crypto

import org.bouncycastle.crypto.digests.SHA256Digest
import org.bouncycastle.crypto.macs.HMac
import org.bouncycastle.crypto.params.KeyParameter
import org.bouncycastle.crypto.params.MLKEMPrivateKeyParameters
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

class LinkHandshakeAndChannelTest {
    private class BytePipe {
        private val lock = ReentrantLock()
        private val changed = lock.newCondition()
        private val queue = ArrayDeque<Byte>()
        private var writeClosed = false
        private var readClosed = false

        val input: InputStream = object : InputStream() {
            override fun read(): Int {
                val one = ByteArray(1)
                val n = read(one, 0, 1)
                return if (n < 0) -1 else (one[0].toInt() and 0xFF)
            }

            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (len == 0) return 0
                return lock.withLock {
                    while (queue.isEmpty() && !writeClosed && !readClosed) {
                        try {
                            changed.await()
                        } catch (e: InterruptedException) {
                            Thread.currentThread().interrupt()
                            throw IOException("Interrupted while reading", e)
                        }
                    }
                    if (readClosed) throw IOException("Read side closed")
                    if (queue.isEmpty()) return@withLock -1
                    var count = 0
                    while (count < len && queue.isNotEmpty()) {
                        b[off + count] = queue.removeFirst()
                        count++
                    }
                    count
                }
            }

            override fun close() {
                lock.withLock {
                    readClosed = true
                    changed.signalAll()
                }
            }
        }

        val output: OutputStream = object : OutputStream() {
            override fun write(b: Int) {
                write(byteArrayOf(b.toByte()), 0, 1)
            }

            override fun write(b: ByteArray, off: Int, len: Int) {
                if (len == 0) return
                lock.withLock {
                    if (writeClosed || readClosed) {
                        throw IOException("Pipe closed")
                    }
                    for (i in 0 until len) {
                        queue.addLast(b[off + i])
                    }
                    changed.signalAll()
                }
            }

            override fun close() {
                lock.withLock {
                    writeClosed = true
                    changed.signalAll()
                }
            }
        }

        fun closeBoth() {
            runCatching { output.close() }
            runCatching { input.close() }
        }
    }

    private data class PipePair(
        val i2r: BytePipe,
        val r2i: BytePipe
    ) {
        val initIn: InputStream get() = r2i.input
        val initOut: OutputStream get() = i2r.output
        val respIn: InputStream get() = i2r.input
        val respOut: OutputStream get() = r2i.output

        fun closeAll() {
            i2r.closeBoth()
            r2i.closeBoth()
        }
    }

    private fun openPipes(): PipePair = PipePair(BytePipe(), BytePipe())

    private fun runHandshakePair(
        pipes: PipePair = openPipes(),
        throttle: LinkHandshakeThrottle? = null,
        peerKey: String? = null
    ): Pair<LinkSessionKeys, LinkSessionKeys> {
        val pool = Executors.newFixedThreadPool(2)
        try {
            val initFuture = pool.submit(Callable {
                LinkHandshake.initiate(pipes.initIn, pipes.initOut)
            })
            val respFuture = pool.submit(Callable {
                LinkHandshake.respond(pipes.respIn, pipes.respOut, throttle = throttle, peerKey = peerKey)
            })
            val initKeys = initFuture.get(10, TimeUnit.SECONDS)
            val respKeys = respFuture.get(10, TimeUnit.SECONDS)
            return initKeys to respKeys
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun fullHandshakeHelloAndBidirectionalRecordsSucceed() {
        val pipes = openPipes()
        val (initKeys, respKeys) = runHandshakePair(pipes)

        assertEquals(LinkRole.INITIATOR, initKeys.role)
        assertEquals(LinkRole.RESPONDER, respKeys.role)
        assertArrayEquals(initKeys.transcriptHash, respKeys.transcriptHash)
        assertArrayEquals(initKeys.copySendKeyForTest(), respKeys.copyRecvKeyForTest())
        assertArrayEquals(initKeys.copyRecvKeyForTest(), respKeys.copySendKeyForTest())
        assertFalse(initKeys.copySendKeyForTest().contentEquals(initKeys.copyRecvKeyForTest()))

        val initChannel = LinkCipherChannel(pipes.initIn, pipes.initOut, initKeys)
        val respChannel = LinkCipherChannel(pipes.respIn, pipes.respOut, respKeys)

        assertTrue(initKeys.isDestroyed())
        assertTrue(respKeys.isDestroyed())
        try {
            LinkCipherChannel(pipes.initIn, pipes.initOut, initKeys)
            fail("Expected reuse of consumed LinkSessionKeys to throw")
        } catch (_: LinkChannelException) {
        }

        val aliceSigner = InMemoryLinkHelloSigner.generate()
        val bobSigner = InMemoryLinkHelloSigner.generate()
        val pool = Executors.newFixedThreadPool(2)
        try {
            val initHelloFuture = pool.submit(Callable {
                LinkHello.exchangeAndVerifyHello(
                    channel = initChannel,
                    localRole = LinkRole.INITIATOR,
                    transcriptHash = initChannel.transcriptHash,
                    signer = aliceSigner,
                    capabilities = (LinkCryptoConstants.CAP_GATEWAY_ONLINE.toInt() or
                        LinkCryptoConstants.CAP_GATEWAY_KASPA.toInt()).toUByte(),
                    nickname = "Alice ⚡",
                    unixTsSec = 1_750_000_000L
                )
            })
            val respHelloFuture = pool.submit(Callable {
                LinkHello.exchangeAndVerifyHello(
                    channel = respChannel,
                    localRole = LinkRole.RESPONDER,
                    transcriptHash = respChannel.transcriptHash,
                    signer = bobSigner,
                    capabilities = LinkCryptoConstants.CAP_GATEWAY_ONLINE,
                    nickname = "Bob",
                    unixTsSec = 1_750_000_042L
                )
            })

            val initSawBob = initHelloFuture.get(10, TimeUnit.SECONDS)
            val respSawAlice = respHelloFuture.get(10, TimeUnit.SECONDS)

            assertEquals(LinkRole.RESPONDER, initSawBob.role)
            assertEquals(bobSigner.accountPubkeyBytes.toHexString(), initSawBob.accountPubkeyHex)
            assertEquals(initSawBob.accountPubkeyHex.take(16), initSawBob.peerId)
            assertEquals("Bob", initSawBob.nickname)
            assertTrue(initSawBob.isGatewayOnline)
            assertFalse(initSawBob.isGatewayKaspa)

            assertEquals(LinkRole.INITIATOR, respSawAlice.role)
            assertEquals(aliceSigner.accountPubkeyBytes.toHexString(), respSawAlice.accountPubkeyHex)
            assertEquals("Alice ⚡", respSawAlice.nickname)
            assertTrue(respSawAlice.isGatewayOnline)
            assertTrue(respSawAlice.isGatewayKaspa)

            assertEquals(1L, initChannel.sendSeq())
            assertEquals(1L, initChannel.recvSeq())
            assertEquals(1L, respChannel.sendSeq())
            assertEquals(1L, respChannel.recvSeq())

            val payloadsI2R = listOf(
                byteArrayOf(0x42),
                "hello from initiator".toByteArray(Charsets.UTF_8),
                ByteArray(LinkCryptoConstants.MAX_RECORD_PLAINTEXT_BYTES) { (it * 31 + 7).toByte() }
            )
            val payloadsR2I = listOf(
                byteArrayOf(0x7F),
                "reply from responder".toByteArray(Charsets.UTF_8),
                ByteArray(LinkCryptoConstants.MAX_RECORD_PLAINTEXT_BYTES) { (it * 17 + 3).toByte() }
            )

            val sendRecvInit = pool.submit(Callable {
                val received = mutableListOf<ByteArray>()
                for (i in payloadsI2R.indices) {
                    initChannel.sendRecord(payloadsI2R[i])
                    received += initChannel.recvRecord()
                }
                received
            })
            val sendRecvResp = pool.submit(Callable {
                val received = mutableListOf<ByteArray>()
                for (i in payloadsR2I.indices) {
                    respChannel.sendRecord(payloadsR2I[i])
                    received += respChannel.recvRecord()
                }
                received
            })

            val gotAtInit = sendRecvInit.get(10, TimeUnit.SECONDS)
            val gotAtResp = sendRecvResp.get(10, TimeUnit.SECONDS)
            for (i in payloadsI2R.indices) {
                assertArrayEquals(payloadsI2R[i], gotAtResp[i])
                assertArrayEquals(payloadsR2I[i], gotAtInit[i])
            }
            assertEquals(4L, initChannel.sendSeq())
            assertEquals(4L, initChannel.recvSeq())
        } finally {
            pool.shutdownNow()
            initChannel.close()
            respChannel.close()
            pipes.closeAll()
            aliceSigner.close()
            bobSigner.close()
        }
    }

    @Test
    fun keyScheduleAndHelloDigestMatchIndependentRfc5869Calculation() {
        val clientInit = ByteArray(LinkCryptoConstants.CLIENT_INIT_BYTES) { (it + 1).toByte() }
        val serverResp = ByteArray(LinkCryptoConstants.SERVER_RESP_BYTES) { (it + 9).toByte() }
        val ssX25519 = ByteArray(32) { (0x10 + it).toByte() }
        val ssMlkem = ByteArray(32) { (0x50 + it).toByte() }

        val keysInit = LinkHandshake.deriveSessionKeys(
            role = LinkRole.INITIATOR,
            clientInitBytes = clientInit,
            serverRespBytes = serverResp,
            ssX25519 = ssX25519,
            ssMlkem = ssMlkem
        )
        val keysResp = LinkHandshake.deriveSessionKeys(
            role = LinkRole.RESPONDER,
            clientInitBytes = clientInit,
            serverRespBytes = serverResp,
            ssX25519 = ssX25519,
            ssMlkem = ssMlkem
        )

        val expectedTranscript = MessageDigest.getInstance("SHA-256").run {
            update("kyrn-link-hs-v1".toByteArray(Charsets.US_ASCII))
            update(clientInit)
            update(serverResp)
            digest()
        }
        assertArrayEquals(expectedTranscript, keysInit.transcriptHash)
        assertArrayEquals(expectedTranscript, keysResp.transcriptHash)

        fun hmacSha256(key: ByteArray, vararg parts: ByteArray): ByteArray {
            val mac = HMac(SHA256Digest())
            mac.init(KeyParameter(key))
            for (p in parts) mac.update(p, 0, p.size)
            val out = ByteArray(32)
            mac.doFinal(out, 0)
            return out
        }

        val prk = hmacSha256(expectedTranscript, ssX25519, ssMlkem)
        val expectedI2r = hmacSha256(prk, "kyrn-link-key-i2r-v1".toByteArray(Charsets.US_ASCII), byteArrayOf(0x01))
        val expectedR2i = hmacSha256(prk, "kyrn-link-key-r2i-v1".toByteArray(Charsets.US_ASCII), byteArrayOf(0x01))

        assertArrayEquals(expectedI2r, keysInit.copySendKeyForTest())
        assertArrayEquals(expectedR2i, keysInit.copyRecvKeyForTest())
        assertArrayEquals(expectedR2i, keysResp.copySendKeyForTest())
        assertArrayEquals(expectedI2r, keysResp.copyRecvKeyForTest())

        val ts = 1_750_123_456L
        val expectedHelloDigest = MessageDigest.getInstance("SHA-256").run {
            update("kyrn-ble-hello-v1".toByteArray(Charsets.US_ASCII))
            update(0x01.toByte())
            update(expectedTranscript)
            update(0x02.toByte())
            val tsBytes = ByteArray(8)
            LinkCryptoConstants.putLongBE(tsBytes, 0, ts)
            update(tsBytes)
            digest()
        }
        val actualHelloDigest = LinkHello.computeDigest(
            suiteVer = 0x01u,
            transcriptHash = expectedTranscript,
            roleByte = 0x02u,
            unixTsSec = ts
        )
        assertArrayEquals(expectedHelloDigest, actualHelloDigest)

        keysInit.destroy()
        keysResp.destroy()
    }

    @Test
    fun ephemeralSessionChannelAndSignerKeysAreZeroedOnSuccessFailureAndClose() {
        val initX25519Ref = AtomicReference<ByteArray>()
        val initMlkemRef = AtomicReference<MLKEMPrivateKeyParameters>()
        val respX25519Ref = AtomicReference<ByteArray>()

        val pipes = openPipes()
        val pool = Executors.newFixedThreadPool(2)
        val initKeys: LinkSessionKeys
        val respKeys: LinkSessionKeys
        try {
            val f1 = pool.submit(Callable {
                LinkHandshake.initiateInternal(pipes.initIn, pipes.initOut) { xPriv, mlSk ->
                    initX25519Ref.set(xPriv)
                    initMlkemRef.set(mlSk)
                }
            })
            val f2 = pool.submit(Callable {
                LinkHandshake.respondInternal(pipes.respIn, pipes.respOut) { xPriv ->
                    respX25519Ref.set(xPriv)
                }
            })
            initKeys = f1.get(10, TimeUnit.SECONDS)
            respKeys = f2.get(10, TimeUnit.SECONDS)
        } finally {
            pool.shutdownNow()
        }

        assertTrue(initX25519Ref.get().all { it == 0.toByte() })
        assertTrue(initMlkemRef.get().isDestroyed)
        assertTrue(respX25519Ref.get().all { it == 0.toByte() })

        val (rawInitSend, rawInitRecv) = initKeys.rawKeyArraysForZeroizationCheck()
        val initChannel = LinkCipherChannel(pipes.initIn, pipes.initOut, initKeys)
        assertTrue(rawInitSend.all { it == 0.toByte() })
        assertTrue(rawInitRecv.all { it == 0.toByte() })

        val (rawRespSend, rawRespRecv) = respKeys.rawKeyArraysForZeroizationCheck()
        respKeys.destroy()
        assertTrue(rawRespSend.all { it == 0.toByte() })
        assertTrue(rawRespRecv.all { it == 0.toByte() })

        val (chanSend, chanRecv) = initChannel.rawKeyArraysForZeroizationCheck()
        assertFalse(chanSend.all { it == 0.toByte() })
        assertFalse(chanRecv.all { it == 0.toByte() })
        initChannel.close()
        initChannel.close()
        assertTrue(initChannel.isClosed)
        assertTrue(chanSend.all { it == 0.toByte() })
        assertTrue(chanRecv.all { it == 0.toByte() })
        pipes.closeAll()

        val failX25519Ref = AtomicReference<ByteArray>()
        val failMlkemRef = AtomicReference<MLKEMPrivateKeyParameters>()
        try {
            LinkHandshake.initiateInternal(
                input = ByteArrayInputStream(ByteArray(0)),
                output = ByteArrayOutputStream()
            ) { xPriv, mlSk ->
                failX25519Ref.set(xPriv)
                failMlkemRef.set(mlSk)
            }
            fail("Expected EOF handshake failure")
        } catch (_: LinkHandshakeException) {
        }
        assertTrue(failX25519Ref.get().all { it == 0.toByte() })
        assertTrue(failMlkemRef.get().isDestroyed)

        val signer = InMemoryLinkHelloSigner.generate()
        val rawPriv = signer.rawPrivateKeyForZeroizationCheck()
        assertFalse(rawPriv.all { it == 0.toByte() })
        signer.close()
        assertTrue(rawPriv.all { it == 0.toByte() })
        try {
            signer.signDigest(ByteArray(32))
            fail("Expected closed signer to reject")
        } catch (_: LinkHelloException) {
        }
    }

    @Test
    fun concurrentCloseUnblocksBlockedRecvWithoutDeadlockAndZeroesKeys() {
        val pipes = openPipes()
        val (initKeys, respKeys) = runHandshakePair(pipes)
        initKeys.destroy()

        val respChannel = LinkCipherChannel(pipes.respIn, pipes.respOut, respKeys)
        val started = CountDownLatch(1)
        val pool = Executors.newSingleThreadExecutor()
        try {
            val recvFuture = pool.submit(Callable {
                started.countDown()
                try {
                    respChannel.recvRecord()
                    false
                } catch (_: LinkChannelException) {
                    true
                }
            })
            assertTrue(started.await(5, TimeUnit.SECONDS))
            Thread.sleep(50)
            respChannel.close()
            assertTrue(recvFuture.get(5, TimeUnit.SECONDS))
            assertTrue(respChannel.isClosed)
            val (s, r) = respChannel.rawKeyArraysForZeroizationCheck()
            assertTrue(s.all { it == 0.toByte() })
            assertTrue(r.all { it == 0.toByte() })
        } finally {
            pool.shutdownNow()
            pipes.closeAll()
        }
    }

    @Test
    fun responderUpdatesThrottlePermitOnSuccessAndFailure() {
        var nowMs = 1_000L
        val throttle = LinkHandshakeThrottle(clockMs = { nowMs })

        val pipes = openPipes()
        val (ik, rk) = runHandshakePair(pipes, throttle = throttle, peerKey = "peer-ok")
        ik.destroy()
        rk.destroy()
        pipes.closeAll()
        assertEquals(0, throttle.activeHandshakeCount())
        assertNull(throttle.acquireHandshakePermit("peer-ok"))
        nowMs += 5_000L
        val okPermit = throttle.acquireHandshakePermit("peer-ok")
        assertNotNull(okPermit)
        okPermit!!.release(succeeded = true)

        nowMs = 50_000L
        try {
            LinkHandshake.respond(
                input = ByteArrayInputStream(byteArrayOf(0, 0, 0, 0, 1, 1)),
                output = ByteArrayOutputStream(),
                throttle = throttle,
                peerKey = "peer-bad"
            )
            fail("Expected bad magic to throw")
        } catch (_: LinkHandshakeException) {
        }
        assertEquals(0, throttle.activeHandshakeCount())
        nowMs = 55_000L
        try {
            LinkHandshake.respond(
                input = ByteArrayInputStream(byteArrayOf(0, 0, 0, 0, 1, 1)),
                output = ByteArrayOutputStream(),
                throttle = throttle,
                peerKey = "peer-bad"
            )
            fail("Expected second bad magic to throw")
        } catch (_: LinkHandshakeException) {
        }
        nowMs = 69_999L
        assertNull(throttle.acquireHandshakePermit("peer-bad"))
        nowMs = 70_000L
        val badPermit = throttle.acquireHandshakePermit("peer-bad")
        assertNotNull(badPermit)
        badPermit!!.release(succeeded = true)

        nowMs = 200_000L
        val gen = throttle.currentGeneration()
        val expectedBackoffs = longArrayOf(5_000L, 15_000L, 60_000L)
        for (expectedBackoff in expectedBackoffs) {
            val replayPipes = openPipes()
            val (rIk, rRk) = runHandshakePair(replayPipes, throttle = throttle, peerKey = "replay-attacker")
            rIk.destroy()
            rRk.destroy()
            replayPipes.closeAll()
            throttle.recordFailure("replay-attacker", gen)
            nowMs += expectedBackoff - 1L
            assertNull(
                "Expected replay-attacker blocked at ${expectedBackoff - 1} ms",
                throttle.acquireHandshakePermit("replay-attacker")
            )
            nowMs += 1L
        }
        throttle.recordFailure("replay-attacker", gen)
        throttle.recordHelloVerified("replay-attacker", gen)
        nowMs += 59_999L
        assertNull(
            "recordHelloVerified must not shorten an active 60s backoff down to 5s",
            throttle.acquireHandshakePermit("replay-attacker")
        )
        nowMs += 1L
        val verifiedNext = throttle.acquireHandshakePermit("replay-attacker")
        assertNotNull(verifiedNext)
        verifiedNext!!.release(succeeded = false)
        nowMs += 4_999L
        assertNull(throttle.acquireHandshakePermit("replay-attacker"))
        nowMs += 1L
        val recovered = throttle.acquireHandshakePermit("replay-attacker")
        assertNotNull(recovered)
        recovered!!.release(succeeded = true)

        val preClearGen = throttle.currentGeneration()
        throttle.clear()
        throttle.recordFailure("ghost-peer", preClearGen)
        assertEquals("Stale recordFailure must not resurrect peer after clear()", 0, throttle.trackedPeerCount())
        val postGen = throttle.currentGeneration()
        throttle.recordFailure("post-peer", postGen)
        throttle.recordFailure("post-peer", postGen)
        throttle.recordFailure("post-peer", postGen)
        throttle.recordHelloVerified("post-peer", preClearGen)
        nowMs += 59_999L
        assertNull("Stale recordHelloVerified must not clear post-wipe backoff", throttle.acquireHandshakePermit("post-peer"))
    }

    @Test
    fun activeMitmTamperInClientInitOrServerRespFailsClosed() {
        val clientInitTamperOffsets = listOf(0, 4, 5, 10, 45, 70, 500, LinkCryptoConstants.CLIENT_INIT_BYTES - 1)
        for (offset in clientInitTamperOffsets) {
            assertMitmHandshakeTamperFails(tamperClientInitOffset = offset, tamperServerRespOffset = null)
        }

        val serverRespTamperOffsets = listOf(0, 4, 5, 15, 50, 70, 600, LinkCryptoConstants.SERVER_RESP_BYTES - 1)
        for (offset in serverRespTamperOffsets) {
            assertMitmHandshakeTamperFails(tamperClientInitOffset = null, tamperServerRespOffset = offset)
        }
    }

    private fun assertMitmHandshakeTamperFails(
        tamperClientInitOffset: Int?,
        tamperServerRespOffset: Int?
    ) {
        val initToMitm = BytePipe()
        val mitmToResp = BytePipe()
        val respToMitm = BytePipe()
        val mitmToInit = BytePipe()

        val pool = Executors.newFixedThreadPool(3)
        val alice = InMemoryLinkHelloSigner.generate()
        val bob = InMemoryLinkHelloSigner.generate()
        try {
            val mitmFuture = pool.submit(Callable {
                try {
                    val cInit = ByteArray(LinkCryptoConstants.CLIENT_INIT_BYTES)
                    if (readExactOrNull(initToMitm.input, cInit) == null) return@Callable
                    if (tamperClientInitOffset != null) {
                        cInit[tamperClientInitOffset] = (cInit[tamperClientInitOffset].toInt() xor 0x01).toByte()
                    }
                    mitmToResp.output.write(cInit)
                    mitmToResp.output.flush()

                    val sResp = ByteArray(LinkCryptoConstants.SERVER_RESP_BYTES)
                    if (readExactOrNull(respToMitm.input, sResp) == null) return@Callable
                    if (tamperServerRespOffset != null) {
                        sResp[tamperServerRespOffset] = (sResp[tamperServerRespOffset].toInt() xor 0x01).toByte()
                    }
                    mitmToInit.output.write(sResp)
                    mitmToInit.output.flush()

                    val f1 = Thread { pipeUntilClose(initToMitm.input, mitmToResp.output) }.apply { start() }
                    val f2 = Thread { pipeUntilClose(respToMitm.input, mitmToInit.output) }.apply { start() }
                    f1.join(3_000)
                    f2.join(3_000)
                } finally {
                    mitmToResp.closeBoth()
                    mitmToInit.closeBoth()
                }
            })

            val initFuture = pool.submit(Callable {
                var channel: LinkCipherChannel? = null
                try {
                    val keys = LinkHandshake.initiate(mitmToInit.input, initToMitm.output)
                    channel = LinkCipherChannel(mitmToInit.input, initToMitm.output, keys)
                    LinkHello.exchangeAndVerifyHello(
                        channel = channel,
                        localRole = LinkRole.INITIATOR,
                        transcriptHash = channel.transcriptHash,
                        signer = alice
                    )
                    true
                } catch (_: LinkCryptoException) {
                    channel?.let { ch ->
                        assertTrue(ch.isClosed)
                        val (s, r) = ch.rawKeyArraysForZeroizationCheck()
                        assertTrue(s.all { it == 0.toByte() })
                        assertTrue(r.all { it == 0.toByte() })
                    }
                    false
                } finally {
                    channel?.close()
                    initToMitm.closeBoth()
                    mitmToInit.closeBoth()
                }
            })

            val respFuture = pool.submit(Callable {
                var channel: LinkCipherChannel? = null
                try {
                    val keys = LinkHandshake.respond(mitmToResp.input, respToMitm.output)
                    channel = LinkCipherChannel(mitmToResp.input, respToMitm.output, keys)
                    LinkHello.exchangeAndVerifyHello(
                        channel = channel,
                        localRole = LinkRole.RESPONDER,
                        transcriptHash = channel.transcriptHash,
                        signer = bob
                    )
                    true
                } catch (_: LinkCryptoException) {
                    channel?.let { ch ->
                        assertTrue(ch.isClosed)
                        val (s, r) = ch.rawKeyArraysForZeroizationCheck()
                        assertTrue(s.all { it == 0.toByte() })
                        assertTrue(r.all { it == 0.toByte() })
                    }
                    false
                } finally {
                    channel?.close()
                    respToMitm.closeBoth()
                    mitmToResp.closeBoth()
                }
            })

            val initOk = initFuture.get(10, TimeUnit.SECONDS)
            val respOk = respFuture.get(10, TimeUnit.SECONDS)
            assertFalse(
                "Tampered handshake (clientInit=$tamperClientInitOffset, serverResp=$tamperServerRespOffset) must fail",
                initOk && respOk
            )
            assertFalse("Initiator must not accept tampered session", initOk)
            assertFalse("Responder must not accept tampered session", respOk)
            mitmFuture.cancel(true)
        } finally {
            alice.close()
            bob.close()
            initToMitm.closeBoth()
            mitmToResp.closeBoth()
            respToMitm.closeBoth()
            mitmToInit.closeBoth()
            pool.shutdownNow()
        }
    }

    @Test
    fun recordTamperingLengthTamperingSeqReorderAndReflectionFailClosed() {
        val (initKeys, respKeys) = runHandshakePair()

        val wireOut = ByteArrayOutputStream()
        val initSendChan = LinkCipherChannel(ByteArrayInputStream(ByteArray(0)), wireOut, initKeys)
        initSendChan.sendRecord("record-zero".toByteArray(Charsets.UTF_8))
        val wireAfterRec0 = wireOut.toByteArray()
        initSendChan.sendRecord("record-one".toByteArray(Charsets.UTF_8))
        val wireBoth = wireOut.toByteArray()
        val rec0Bytes = wireAfterRec0
        val rec1Bytes = wireBoth.copyOfRange(wireAfterRec0.size, wireBoth.size)
        initSendChan.close()

        fun makeMatchingRespKeys(): Pair<LinkSessionKeys, LinkSessionKeys> = runHandshakePair()

        run {
            val (ik, rk) = makeMatchingRespKeys()
            val out = ByteArrayOutputStream()
            LinkCipherChannel(ByteArrayInputStream(ByteArray(0)), out, ik).use {
                it.sendRecord("secret payload".toByteArray(Charsets.UTF_8))
            }
            val raw = out.toByteArray()
            raw[4] = (raw[4].toInt() xor 0x01).toByte()
            assertRecvFailsClosedAndZeroesKeys(raw, rk)
        }

        run {
            val (ik, rk) = makeMatchingRespKeys()
            val out = ByteArrayOutputStream()
            LinkCipherChannel(ByteArrayInputStream(ByteArray(0)), out, ik).use {
                it.sendRecord("secret payload".toByteArray(Charsets.UTF_8))
            }
            val raw = out.toByteArray()
            raw[raw.lastIndex] = (raw[raw.lastIndex].toInt() xor 0x80).toByte()
            assertRecvFailsClosedAndZeroesKeys(raw, rk)
        }

        run {
            val (ik, rk) = makeMatchingRespKeys()
            val out = ByteArrayOutputStream()
            LinkCipherChannel(ByteArrayInputStream(ByteArray(0)), out, ik).use {
                it.sendRecord("secret payload".toByteArray(Charsets.UTF_8))
            }
            val raw = out.toByteArray()
            val mutated = raw + byteArrayOf(0x00)
            val oldLen = LinkCryptoConstants.getIntBE(mutated, 0)
            LinkCryptoConstants.putIntBE(mutated, 0, oldLen + 1)
            assertRecvFailsClosedAndZeroesKeys(mutated, rk)
        }

        run {
            val (ik, rk) = makeMatchingRespKeys()
            val out = ByteArrayOutputStream()
            val c = LinkCipherChannel(ByteArrayInputStream(ByteArray(0)), out, ik)
            c.sendRecord("first".toByteArray())
            val split = out.size()
            c.sendRecord("second".toByteArray())
            c.close()
            val all = out.toByteArray()
            val swapped = all.copyOfRange(split, all.size) + all.copyOfRange(0, split)
            assertRecvFailsClosedAndZeroesKeys(swapped, rk)
        }

        run {
            val (ik, rk) = makeMatchingRespKeys()
            val out = ByteArrayOutputStream()
            LinkCipherChannel(ByteArrayInputStream(ByteArray(0)), out, ik).use {
                it.sendRecord("once".toByteArray())
            }
            val rec = out.toByteArray()
            val replayed = rec + rec
            val recvChan = LinkCipherChannel(ByteArrayInputStream(replayed), ByteArrayOutputStream(), rk)
            assertEquals("once", String(recvChan.recvRecord()))
            try {
                recvChan.recvRecord()
                fail("Expected replayed record to fail")
            } catch (_: LinkChannelException) {
            }
            assertTrue(recvChan.isClosed)
            val (s, r) = recvChan.rawKeyArraysForZeroizationCheck()
            assertTrue(s.all { it == 0.toByte() })
            assertTrue(r.all { it == 0.toByte() })
        }

        run {
            val clientInit = ByteArray(LinkCryptoConstants.CLIENT_INIT_BYTES) { 0x11 }
            val serverResp = ByteArray(LinkCryptoConstants.SERVER_RESP_BYTES) { 0x22 }
            val ss1 = ByteArray(32) { 0x33 }
            val ss2 = ByteArray(32) { 0x44 }
            val kInitA = LinkHandshake.deriveSessionKeys(LinkRole.INITIATOR, clientInit, serverResp, ss1, ss2)
            val kInitB = LinkHandshake.deriveSessionKeys(LinkRole.INITIATOR, clientInit, serverResp, ss1, ss2)
            val cap = ByteArrayOutputStream()
            LinkCipherChannel(ByteArrayInputStream(ByteArray(0)), cap, kInitA).use {
                it.sendRecord("reflect-me".toByteArray())
            }
            assertRecvFailsClosedAndZeroesKeys(cap.toByteArray(), kInitB)
        }

        val verifyRespChan = LinkCipherChannel(ByteArrayInputStream(rec0Bytes + rec1Bytes), ByteArrayOutputStream(), respKeys)
        assertEquals("record-zero", String(verifyRespChan.recvRecord()))
        assertEquals("record-one", String(verifyRespChan.recvRecord()))
        verifyRespChan.close()
    }

    private fun assertRecvFailsClosedAndZeroesKeys(wireBytes: ByteArray, keys: LinkSessionKeys) {
        val ch = LinkCipherChannel(ByteArrayInputStream(wireBytes), ByteArrayOutputStream(), keys)
        try {
            ch.recvRecord()
            fail("Expected tampered record to fail closed")
        } catch (_: LinkChannelException) {
        }
        assertTrue(ch.isClosed)
        val (s, r) = ch.rawKeyArraysForZeroizationCheck()
        assertTrue(s.all { it == 0.toByte() })
        assertTrue(r.all { it == 0.toByte() })
    }

    @Test
    fun helloClockSkewAcceptedAndReplayReflectionSelfLoopAndTamperRejected() {
        val alice = InMemoryLinkHelloSigner.generate()
        val bob = InMemoryLinkHelloSigner.generate()
        val transcriptA = ByteArray(32) { (it + 1).toByte() }
        val transcriptB = ByteArray(32) { (it + 2).toByte() }

        try {
            val nowSec = 1_750_000_000L
            for (skewedTs in listOf(nowSec - 48L * 3600L, nowSec + 48L * 3600L, 0L)) {
                val payload = LinkHello.buildPayload(
                    localRole = LinkRole.RESPONDER,
                    transcriptHash = transcriptA,
                    signer = bob,
                    capabilities = 0xFFu,
                    nickname = "Bob",
                    unixTsSec = skewedTs
                )
                assertEquals(0x03.toByte(), payload[3])
                val verified = LinkHello.parseAndVerifyPayload(
                    payload = payload,
                    expectedRemoteRole = LinkRole.RESPONDER,
                    transcriptHash = transcriptA,
                    ownAccountPubkey = alice.accountPubkeyBytes
                )
                assertEquals(skewedTs, verified.unixTsSec)
                assertEquals(0x03u.toUByte(), verified.capabilities)
            }

            val rawWithReservedCaps = LinkHello.buildPayload(
                localRole = LinkRole.RESPONDER,
                transcriptHash = transcriptA,
                signer = bob,
                capabilities = LinkCryptoConstants.CAP_GATEWAY_ONLINE,
                nickname = "FuturePeer",
                unixTsSec = nowSec
            )
            rawWithReservedCaps[3] = (rawWithReservedCaps[3].toInt() or 0xFC).toByte()
            val futureVerified = LinkHello.parseAndVerifyPayload(
                payload = rawWithReservedCaps,
                expectedRemoteRole = LinkRole.RESPONDER,
                transcriptHash = transcriptA,
                ownAccountPubkey = alice.accountPubkeyBytes
            )
            assertEquals(LinkCryptoConstants.CAP_GATEWAY_ONLINE, futureVerified.capabilities)

            val validBobPayload = LinkHello.buildPayload(
                localRole = LinkRole.RESPONDER,
                transcriptHash = transcriptA,
                signer = bob,
                capabilities = 0u,
                nickname = "Bob",
                unixTsSec = nowSec
            )

            try {
                LinkHello.parseAndVerifyPayload(
                    payload = validBobPayload,
                    expectedRemoteRole = LinkRole.RESPONDER,
                    transcriptHash = transcriptB,
                    ownAccountPubkey = alice.accountPubkeyBytes
                )
                fail("Replayed HELLO on different transcript must fail")
            } catch (_: LinkHelloException) {
            }

            val aliceAsInit = LinkHello.buildPayload(
                localRole = LinkRole.INITIATOR,
                transcriptHash = transcriptA,
                signer = alice,
                unixTsSec = nowSec
            )
            try {
                LinkHello.parseAndVerifyPayload(
                    payload = aliceAsInit,
                    expectedRemoteRole = LinkRole.RESPONDER,
                    transcriptHash = transcriptA,
                    ownAccountPubkey = bob.accountPubkeyBytes
                )
                fail("Reflected role HELLO must fail")
            } catch (_: LinkHelloException) {
            }

            val selfAsResp = LinkHello.buildPayload(
                localRole = LinkRole.RESPONDER,
                transcriptHash = transcriptA,
                signer = alice,
                unixTsSec = nowSec
            )
            try {
                LinkHello.parseAndVerifyPayload(
                    payload = selfAsResp,
                    expectedRemoteRole = LinkRole.RESPONDER,
                    transcriptHash = transcriptA,
                    ownAccountPubkey = alice.accountPubkeyBytes
                )
                fail("Self-loop HELLO must fail")
            } catch (_: LinkHelloException) {
            }

            for (offset in listOf(0, 1, 2, 4, 11, 12, 43, 44, 107)) {
                val tampered = validBobPayload.copyOf()
                tampered[offset] = (tampered[offset].toInt() xor 0x01).toByte()
                try {
                    LinkHello.parseAndVerifyPayload(
                        payload = tampered,
                        expectedRemoteRole = LinkRole.RESPONDER,
                        transcriptHash = transcriptA,
                        ownAccountPubkey = alice.accountPubkeyBytes
                    )
                    fail("Tampered HELLO at offset $offset must fail")
                } catch (_: LinkHelloException) {
                }
            }

            val pipes = openPipes()
            val (initKeys, respKeys) = runHandshakePair(pipes)
            val initCh = LinkCipherChannel(pipes.initIn, pipes.initOut, initKeys)
            val respCh = LinkCipherChannel(pipes.respIn, pipes.respOut, respKeys)
            try {
                initCh.sendRecord(byteArrayOf(0x01))
                assertArrayEquals(byteArrayOf(0x01), respCh.recvRecord())
                try {
                    LinkHello.exchangeAndVerifyHello(
                        channel = initCh,
                        localRole = LinkRole.INITIATOR,
                        transcriptHash = initCh.transcriptHash,
                        signer = alice
                    )
                    fail("HELLO at seq != 0 must fail")
                } catch (_: LinkHelloException) {
                }
                assertTrue(initCh.isClosed)
            } finally {
                initCh.close()
                respCh.close()
                pipes.closeAll()
            }

            val pipes2 = openPipes()
            val (ik2, rk2) = runHandshakePair(pipes2)
            val initCh2 = LinkCipherChannel(pipes2.initIn, pipes2.initOut, ik2)
            val respCh2 = LinkCipherChannel(pipes2.respIn, pipes2.respOut, rk2)
            var responderSigned = false
            val bobTrackingSigner = object : LinkHelloSigner {
                override val accountPubkeyBytes: ByteArray get() = bob.accountPubkeyBytes
                override fun signDigest(digest32: ByteArray): ByteArray {
                    responderSigned = true
                    return bob.signDigest(digest32)
                }
            }
            try {
                val fakeHaveFrame = byteArrayOf(0x01, 0x02, 0x00, 0x00, 0x00, 0x02, 0x00, 0x00)
                initCh2.sendRecord(fakeHaveFrame)
                try {
                    LinkHello.exchangeAndVerifyHello(
                        channel = respCh2,
                        localRole = LinkRole.RESPONDER,
                        transcriptHash = respCh2.transcriptHash,
                        signer = bobTrackingSigner
                    )
                    fail("Non-HELLO frame on seq 0 must fail")
                } catch (_: LinkHelloException) {
                }
                assertFalse("Responder must not sign/send HELLO before verifying Initiator", responderSigned)
                assertTrue(respCh2.isClosed)
                val (s, r) = respCh2.rawKeyArraysForZeroizationCheck()
                assertTrue(s.all { it == 0.toByte() })
                assertTrue(r.all { it == 0.toByte() })
            } finally {
                initCh2.close()
                respCh2.close()
                pipes2.closeAll()
            }

            val pipes3 = openPipes()
            val (ik3, rk3) = runHandshakePair(pipes3)
            val initCh3 = LinkCipherChannel(pipes3.initIn, pipes3.initOut, ik3)
            val respCh3 = LinkCipherChannel(pipes3.respIn, pipes3.respOut, rk3)
            try {
                assertTrue(initCh3.claimHelloSlot())
                initCh3.sendRecord(byteArrayOf(0x42))
                assertArrayEquals(byteArrayOf(0x42), respCh3.recvRecord())
                try {
                    initCh3.sendHelloRecord(byteArrayOf(0x01))
                    fail("sendHelloRecord must fail closed when sendSeq != 0")
                } catch (_: LinkChannelException) {
                }
                assertTrue(initCh3.isClosed)
                try {
                    respCh3.recvHelloRecord()
                    fail("recvHelloRecord must fail closed when recvSeq != 0")
                } catch (_: LinkChannelException) {
                }
                assertTrue(respCh3.isClosed)
            } finally {
                initCh3.close()
                respCh3.close()
                pipes3.closeAll()
            }

            val pipes4 = openPipes()
            val (ik4, rk4) = runHandshakePair(pipes4)
            val closedCh = LinkCipherChannel(pipes4.initIn, pipes4.initOut, ik4)
            rk4.destroy()
            closedCh.close()
            var signerInvoked = false
            val guardedSigner = object : LinkHelloSigner {
                override val accountPubkeyBytes: ByteArray get() = alice.accountPubkeyBytes
                override fun signDigest(digest32: ByteArray): ByteArray {
                    signerInvoked = true
                    return alice.signDigest(digest32)
                }
            }
            try {
                LinkHello.exchangeAndVerifyHello(
                    channel = closedCh,
                    localRole = LinkRole.INITIATOR,
                    transcriptHash = closedCh.transcriptHash,
                    signer = guardedSigner
                )
                fail("Closed channel must reject HELLO")
            } catch (_: LinkHelloException) {
            } finally {
                pipes4.closeAll()
            }
            assertFalse("Signer must not be invoked on an already-closed channel", signerInvoked)

            val pipes5 = openPipes()
            val (ik5, rk5) = runHandshakePair(pipes5)
            rk5.destroy()
            var outputClosed = false
            val throwingIn = object : InputStream() {
                override fun read(): Int = -1
                override fun close() {
                    throw IllegalStateException("Simulated Binder close failure")
                }
            }
            val throwingErrorOut = object : OutputStream() {
                override fun write(b: Int) {
                    throw AssertionError("Simulated JVM Error during write")
                }
                override fun write(b: ByteArray, off: Int, len: Int) {
                    throw AssertionError("Simulated JVM Error during write")
                }
                override fun close() {
                    outputClosed = true
                }
            }
            val errCh = LinkCipherChannel(throwingIn, throwingErrorOut, ik5)
            try {
                errCh.sendRecord(byteArrayOf(0x01))
                fail("Expected AssertionError to be rethrown")
            } catch (_: AssertionError) {
            } finally {
                pipes5.closeAll()
            }
            assertTrue(errCh.isClosed)
            assertTrue("Output stream must still be closed when input.close() throws RuntimeException", outputClosed)
            val (es, er) = errCh.rawKeyArraysForZeroizationCheck()
            assertTrue(es.all { it == 0.toByte() })
            assertTrue(er.all { it == 0.toByte() })
        } finally {
            alice.close()
            bob.close()
        }
    }

    @Test
    fun recordCeilingEnforcedFailClosedAtMaxRecordsPerLink() {
        val pipes = openPipes()
        val (initKeys, respKeys) = runHandshakePair(pipes)

        val startSeq = LinkCryptoConstants.MAX_RECORDS_PER_LINK - 2L
        val initCh = LinkCipherChannel.createForTest(
            input = pipes.initIn,
            output = pipes.initOut,
            sessionKeys = initKeys,
            initialSendSeq = startSeq,
            initialRecvSeq = startSeq
        )
        val respCh = LinkCipherChannel.createForTest(
            input = pipes.respIn,
            output = pipes.respOut,
            sessionKeys = respKeys,
            initialSendSeq = startSeq,
            initialRecvSeq = startSeq
        )

        try {
            initCh.sendRecord("n-2".toByteArray())
            assertEquals("n-2", String(respCh.recvRecord()))

            initCh.sendRecord("n-1".toByteArray())
            assertEquals("n-1", String(respCh.recvRecord()))

            assertEquals(LinkCryptoConstants.MAX_RECORDS_PER_LINK, initCh.sendSeq())
            assertEquals(LinkCryptoConstants.MAX_RECORDS_PER_LINK, respCh.recvSeq())

            try {
                initCh.sendRecord("over-limit".toByteArray())
                fail("Expected send at MAX_RECORDS_PER_LINK to fail closed")
            } catch (_: LinkChannelException) {
            }
            assertTrue(initCh.isClosed)
            val (initS, initR) = initCh.rawKeyArraysForZeroizationCheck()
            assertTrue(initS.all { it == 0.toByte() })
            assertTrue(initR.all { it == 0.toByte() })

            try {
                respCh.recvRecord()
                fail("Expected recv at MAX_RECORDS_PER_LINK to fail closed")
            } catch (_: LinkChannelException) {
            }
            assertTrue(respCh.isClosed)
            val (respS, respR) = respCh.rawKeyArraysForZeroizationCheck()
            assertTrue(respS.all { it == 0.toByte() })
            assertTrue(respR.all { it == 0.toByte() })
        } finally {
            initCh.close()
            respCh.close()
            pipes.closeAll()
        }
    }

    @Test
    fun peerRegistryTtlCapRefreshWipeAndNoSensitiveToString() {
        var nowMs = 1_000L
        fun fakePubkey(index: Int): String = "%064x".format(index + 1)
        val protectedPk = fakePubkey(0)
        val registry = LinkPeerRegistry(
            clockMs = { nowMs },
            isProtectedPeer = { it == protectedPk }
        )

        val pk0 = fakePubkey(0)
        val pk1 = fakePubkey(1)
        val p0 = registry.register(pk0, LinkCryptoConstants.CAP_GATEWAY_ONLINE, "Peer0")
        nowMs = 1_010L
        val p1 = registry.register(pk1, 0u, "Peer1")

        assertEquals(pk0.take(16), p0.peerId)
        assertEquals(2, registry.activePeers().size)
        assertEquals(listOf(p0), registry.gatewayPeers())
        assertEquals(p0, registry.getByPeerId(pk0.take(16)))
        assertEquals(p1, registry.getByAccountPubkey(pk1))

        val kept = registry.registerInternal(pk1, LinkCryptoConstants.CAP_GATEWAY_ONLINE, "Stale", verifiedAtMs = 1_005L)
        assertEquals(p1, kept)
        assertEquals("Peer1", registry.getByAccountPubkey(pk1)?.nickname)

        assertFalse(p0.toString().contains(pk0))
        assertFalse(p0.toString().contains(p0.peerId))
        assertFalse(p0.toString().contains("Peer0"))

        nowMs = 1_000L + LinkPeerRegistry.DEFAULT_TTL_MS - 1L
        assertNotNull(registry.getByAccountPubkey(pk0))
        nowMs = 1_000L + LinkPeerRegistry.DEFAULT_TTL_MS
        assertNull(registry.getByAccountPubkey(pk0))
        assertNotNull(registry.getByAccountPubkey(pk1))

        nowMs = 100_000L
        registry.register(pk1, LinkCryptoConstants.CAP_GATEWAY_KASPA, "Peer1-refreshed")
        nowMs = 100_000L + 179_999L
        assertEquals(1, registry.gatewayPeers().size)
        assertTrue(registry.removePeer(pk1.take(16)))
        assertEquals(0, registry.size())

        nowMs = 300_000L
        for (i in 0 until 70) {
            nowMs = 300_000L + i
            registry.register(fakePubkey(i), 0u, "P$i")
        }
        nowMs = 300_070L
        assertEquals(LinkPeerRegistry.DEFAULT_MAX_PEERS, registry.size())
        assertNotNull("Protected peer 0 must resist stranger Sybil eviction", registry.getByAccountPubkey(protectedPk))
        for (i in 1..6) {
            assertNull("Oldest unprotected peer $i should have been evicted", registry.getByAccountPubkey(fakePubkey(i)))
        }
        for (i in 7 until 70) {
            assertNotNull("Recent peer $i should remain", registry.getByAccountPubkey(fakePubkey(i)))
        }

        registry.clear()
        assertEquals(0, registry.size())
        assertTrue(registry.activePeers().isEmpty())
    }

    private fun readExactOrNull(input: InputStream, dst: ByteArray): ByteArray? {
        var pos = 0
        while (pos < dst.size) {
            val n = try {
                input.read(dst, pos, dst.size - pos)
            } catch (_: Exception) {
                return null
            }
            if (n < 0) return null
            pos += n
        }
        return dst
    }

    private fun pipeUntilClose(src: InputStream, dst: OutputStream) {
        val buf = ByteArray(4096)
        try {
            while (true) {
                val n = src.read(buf)
                if (n < 0) break
                dst.write(buf, 0, n)
                dst.flush()
            }
        } catch (_: Exception) {
        }
    }
}
