package app.kyrn.link.sync

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class LinkFrameCodecTest {
    private fun id(b: Int): ByteArray = ByteArray(32) { b.toByte() }

    @Test
    fun roundTripHaveWantDone() {
        val have = LinkFrame.Have(listOf(id(1), id(2)))
        val decodedHave = LinkFrameCodec.decode(LinkFrameCodec.encode(have))
        assertEquals(have, decodedHave)

        val emptyHave = LinkFrame.Have(emptyList())
        assertEquals(emptyHave, LinkFrameCodec.decode(LinkFrameCodec.encode(emptyHave)))

        val want = LinkFrame.Want(List(64) { id(it) })
        assertEquals(want, LinkFrameCodec.decode(LinkFrameCodec.encode(want)))

        val doneBytes = LinkFrameCodec.encode(LinkFrame.Done)
        assertEquals(6, doneBytes.size)
        assertEquals(LinkFrame.Done, LinkFrameCodec.decode(doneBytes))
    }

    @Test
    fun roundTripEnvelope() {
        val body = "hello-envelope".toByteArray(Charsets.UTF_8)
        val envId = LinkEnvelope.computeEnvelopeId(LinkEnvelope.ENV_NEARBY_POST_KIND1, body)
        val frame = LinkFrame.Envelope(
            envType = LinkEnvelope.ENV_NEARBY_POST_KIND1,
            envId = envId,
            createdAtSec = 1_700_000_000L,
            body = body
        )
        val encoded = LinkFrameCodec.encode(frame)
        assertEquals(frame, LinkFrameCodec.decode(encoded))
    }

    @Test
    fun roundTripControlPayloads() {
        val pull = LinkFrame.Control(
            ControlPayload.FeedPullRequest(1_700_000_000L, 25, listOf(id(0xAA), id(0xBB)))
        )
        assertEquals(pull, LinkFrameCodec.decode(LinkFrameCodec.encode(pull)))

        val dmReq = LinkFrame.Control(ControlPayload.DmDownlinkRequest)
        assertEquals(dmReq, LinkFrameCodec.decode(LinkFrameCodec.encode(dmReq)))

        val ack = LinkFrame.Control(ControlPayload.GatewayUplinkAck(id(0x33), true, "ok"))
        assertEquals(ack, LinkFrameCodec.decode(LinkFrameCodec.encode(ack)))

        val grace = LinkFrame.Control(ControlPayload.KaspaWaitGrace(id(0x44)))
        assertEquals(grace, LinkFrameCodec.decode(LinkFrameCodec.encode(grace)))
    }

    @Test
    fun unknownFrameAndControlSubTypeSkipped() {
        val unknownFrame = byteArrayOf(0x01, 0x07, 0x00, 0x00, 0x00, 0x03, 0x11, 0x22, 0x33)
        val decoded = LinkFrameCodec.decode(unknownFrame)
        assertEquals(LinkFrame.Unknown(0x07u, 3), decoded)

        val unknownFf = byteArrayOf(0x01, 0xFF.toByte(), 0x00, 0x00, 0x00, 0x00)
        assertEquals(LinkFrame.Unknown(0xFFu, 0), LinkFrameCodec.decode(unknownFf))

        val unknownCtrl = byteArrayOf(0x01, 0x05, 0x00, 0x00, 0x00, 0x04, 0x7F, 1, 2, 3)
        assertEquals(
            LinkFrame.Control(ControlPayload.Unknown(0x7Fu, 3)),
            LinkFrameCodec.decode(unknownCtrl)
        )
    }

    @Test
    fun helloFrameDecodedForExplicitRejection() {
        val raw = byteArrayOf(0x01, 0x01, 0x00, 0x00, 0x00, 0x02, 0x0A, 0x0B)
        val decoded = LinkFrameCodec.decode(raw)
        assertTrue(decoded is LinkFrame.Hello)
        assertArrayEquals(byteArrayOf(0x0A, 0x0B), (decoded as LinkFrame.Hello).payloadBytes)
    }

    @Test
    fun rejectsBadVersionTypeDuplicatesAndLengths() {
        expectFail { LinkFrameCodec.decode(byteArrayOf(0x02, 0x06, 0x00, 0x00, 0x00, 0x00)) }
        expectFail { LinkFrameCodec.decode(byteArrayOf(0x01, 0x00, 0x00, 0x00, 0x00, 0x00)) }
        expectFail { LinkFrameCodec.decode(byteArrayOf(0x01, 0x06, 0x00, 0x00, 0x00, 0x01, 0x00)) }
        expectFail { LinkFrameCodec.decode(byteArrayOf(0x01, 0x06, 0x00)) }
        expectFail { LinkFrameCodec.decode(byteArrayOf(0x01, 0x07, 0x00, 0x00, 0x8C.toByte(), 0xA1.toByte())) }
        val dupPayload = ByteArray(2 + 64)
        dupPayload[0] = 0
        dupPayload[1] = 2
        dupPayload.fill(0x55, 2, 66)
        val dupFrame = byteArrayOf(0x01, 0x02, 0x00, 0x00, 0x00, 66) + dupPayload
        expectFail { LinkFrameCodec.decode(dupFrame) }
        val badAck = byteArrayOf(0x01, 0x05, 0x00, 0x00, 0x00, 37, 0x03) +
            ByteArray(32) + byteArrayOf(1, 0, 1, 0x0A)
        expectFail { LinkFrameCodec.decode(badAck) }
        val badFlag = byteArrayOf(0x01, 0x05, 0x00, 0x00, 0x00, 36, 0x03) +
            ByteArray(32) + byteArrayOf(2, 0, 0)
        expectFail { LinkFrameCodec.decode(badFlag) }
        val badUtf8 = byteArrayOf(0x01, 0x05, 0x00, 0x00, 0x00, 38, 0x03) +
            ByteArray(32) + byteArrayOf(1, 0, 2, 0xC3.toByte(), 0x28)
        expectFail { LinkFrameCodec.decode(badUtf8) }
        val envZero = ByteArray(6 + 46)
        envZero[0] = 0x01
        envZero[1] = 0x04
        envZero[5] = 46
        envZero[6] = 0x00
        envZero[6 + 44] = 1
        expectFail { LinkFrameCodec.decode(envZero) }
        val bigCtrl = ByteArray(6 + 4_097)
        bigCtrl[0] = 0x01
        bigCtrl[1] = 0x05
        bigCtrl[4] = (4_097 ushr 8).toByte()
        bigCtrl[5] = (4_097 and 0xFF).toByte()
        bigCtrl[6] = 0x7F
        expectFail { LinkFrameCodec.decode(bigCtrl) }
    }

    private fun expectFail(block: () -> Unit) {
        try {
            block()
            fail("Expected LinkFrameException")
        } catch (_: LinkFrameException) {
        }
    }
}
