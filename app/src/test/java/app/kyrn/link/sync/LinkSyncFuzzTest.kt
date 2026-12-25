package app.kyrn.link.sync

import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class LinkSyncFuzzTest {
    @Test
    fun fuzzFrameCodecAndEnvelopeValidator() {
        val rng = Random(0x4B59524E_B302L)
        val validator = LinkEnvelopeValidator()
        val nowSec = 1_750_000_000L

        for (i in 0 until 2_000) {
            val len = when {
                i % 20 == 0 -> 0
                i % 20 == 1 -> rng.nextInt(1, 6)
                i % 10 == 0 -> rng.nextInt(32, 512)
                else -> rng.nextInt(6, 128)
            }
            val bytes = ByteArray(len)
            rng.nextBytes(bytes)
            if (i % 3 == 0 && len >= 6) {
                bytes[0] = 0x01
                bytes[1] = rng.nextInt(1, 12).toByte()
                val payloadLen = len - 6
                bytes[2] = (payloadLen ushr 24).toByte()
                bytes[3] = (payloadLen ushr 16).toByte()
                bytes[4] = (payloadLen ushr 8).toByte()
                bytes[5] = payloadLen.toByte()
            }
            try {
                val frame = LinkFrameCodec.decode(bytes)
                if (frame is LinkFrame.Envelope) {
                    val res = validator.validate(frame, nowSec)
                    assertTrue(
                        res is EnvelopeValidationResult.Rejected ||
                            res is EnvelopeValidationResult.SkipReserved
                    )
                }
            } catch (_: LinkFrameException) {
            }
        }

        for (i in 0 until 500) {
            val envType = rng.nextInt(0, 10).toUByte()
            val bodyLen = rng.nextInt(1, 256)
            val body = ByteArray(bodyLen).also { rng.nextBytes(it) }
            val envId = LinkEnvelope.computeEnvelopeId(envType, body)
            val res = validator.validate(envType, envId, nowSec, body, nowSec)
            if (envType >= 0x05u) {
                assertTrue(res is EnvelopeValidationResult.SkipReserved)
            } else {
                assertTrue(res is EnvelopeValidationResult.Rejected)
            }
        }
    }
}
