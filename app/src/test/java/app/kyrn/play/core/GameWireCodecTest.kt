package app.kyrn.play.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class GameWireCodecTest {
    private val sid = "0123456789abcdef0123456789abcdef"

    @Test
    fun roundTripsAllGamesAndOpsCanonically() {
        for (game in GameKind.entries) {
            for (op in GameOp.entries) {
                val env = GameEnvelope(
                    version = 1,
                    game = game,
                    sessionId = sid,
                    seq = 7L,
                    op = op,
                    payload = linkedMapOf("z_key" to "val-z", "a_key" to "val-a")
                )
                val encoded = GameWireCodec.encode(env)
                assertTrue(encoded.indexOf("a_key") < encoded.indexOf("z_key"))
                val decoded = GameWireCodec.decodeStrict(encoded)
                assertEquals(env, decoded)
                val decodedBytes = GameWireCodec.decodeStrict(encoded.toByteArray(Charsets.UTF_8))
                assertEquals(env, decodedBytes)
            }
        }
    }

    @Test
    fun buildsAndParsesNostrRumorTagWithHumanFallback() {
        val env = GameEnvelope(
            game = GameKind.IMPOSTOR,
            sessionId = sid,
            seq = 0L,
            op = GameOp.LOBBY,
            payload = mapOf("mode" to "classic")
        )
        val tag = GameWireCodec.buildRumorTag(env)
        assertEquals(3, tag.size)
        assertEquals("kyrn_game", tag[0])
        assertEquals("1", tag[1])
        assertEquals(env, GameWireCodec.parseRumorTags(listOf(listOf("p", "a".repeat(64)), tag)))
        assertTrue(GameWireCodec.hasGameTag(listOf(tag)))

        val fallback = GameWireCodec.fallbackRumorText(env)
        assertTrue(fallback.isNotBlank())
        assertFalse(fallback.contains("{"))
        assertFalse(fallback.contains("}"))
        assertTrue(fallback.contains(env.game.displayName))

        assertNull(GameWireCodec.parseRumorTags(listOf(tag, tag)))
        assertNull(GameWireCodec.parseRumorTags(listOf(listOf("kyrn_game", "2", tag[2]))))
        assertNull(GameWireCodec.parseRumorTags(listOf(listOf("kyrn_game", "1"))))
        assertNull(GameWireCodec.parseRumorTags(listOf(listOf("p", "a".repeat(64)))))
    }

    @Test
    fun rejectsMalformedJsonAndPolicyViolations() {
        val valid = """{"v":1,"game":"pool8","sid":"$sid","seq":1,"op":"move","p":{"a":"b"}}"""
        assertNotNull(GameWireCodec.decodeStrict(valid))

        val badCases = listOf(
            "",
            "{}",
            "[]",
            "null",
            """{"v":1,"game":"pool8","sid":"$sid","seq":1,"op":"move","extra":"x"}""",
            """{"v":2,"game":"pool8","sid":"$sid","seq":1,"op":"move"}""",
            """{"v":"1","game":"pool8","sid":"$sid","seq":1,"op":"move"}""",
            """{"v":1.0,"game":"pool8","sid":"$sid","seq":1,"op":"move"}""",
            """{"v":1,"v":1,"game":"pool8","sid":"$sid","seq":1,"op":"move"}""",
            """{"v":1,"game":"pool8","sid":"$sid","seq":1,"op":"move","p":{"a":"1","a":"2"}}""",
            """$valid trailing""",
            """$valid {}""",
            """{"v":1,"game":"pool8","sid":"ABCDEF","seq":1,"op":"move"}""",
            """{"v":1,"game":"pool8","sid":"${sid.uppercase()}","seq":1,"op":"move"}""",
            """{"v":1,"game":"pool8","sid":"$sid","seq":-1,"op":"move"}""",
            """{"v":1,"game":"pool8","sid":"$sid","seq":1.5,"op":"move"}""",
            """{"v":1,"game":"pool8","sid":"$sid","seq":01,"op":"move"}""",
            """{"v":1,"game":"chess","sid":"$sid","seq":1,"op":"move"}""",
            """{"v":1,"game":"pool8","sid":"$sid","seq":1,"op":"hack"}""",
            """{"v":1,"game":"pool8","sid":"$sid","seq":1,"op":"move","p":{"a":{"b":{"c":"d"}}}}""",
            """{"v":1,"game":"pool8","sid":"$sid","seq":1,"op":"move","p":{"a":123}}""",
            """{"v":1,"game":"pool8","sid":"$sid","seq":1,"op":"move","p":{"a":"hi\nbye"}}""",
            """{"v":1,"game":"pool8","sid":"$sid","seq":1,"op":"move","p":{"a":"hi\u202Ebye"}}""",
            """{"v":1,"game":"pool8","sid":"$sid","seq":1,"op":"move","p":{"a":"hi\u2028bye"}}""",
            """{"v":1,"game":"pool8","sid":"$sid","seq":1,"op":"move","p":{"a":"hi\u2029bye"}}""",
            """{"v":1,"game":"pool8","sid":"$sid","seq":1,"op":"move","p":{"a":"hi\\uD800bye"}}""".replace("\\\\", "\\"),
            """{"v":1,"game":"pool8","sid":"$sid","seq":1,"op":"move","p":{"a":"hi\uDFFFbye"}}""",
            """{"v":1,"game":"pool8","sid":"$sid","seq":1,"op":"move","p":{"bad key":"ok"}}""",
            " ".repeat(GameWireCodec.MAX_GAME_PAYLOAD_BYTES + 1),
            """{"v":1,"game":"pool8","sid":"$sid","seq":1,"op":"move","p":{"${"k".repeat(33)}":"ok"}}""",
            """{"v":1,"game":"pool8","sid":"$sid","seq":1,"op":"move","p":{"k":"${"v".repeat(513)}"}}"""
        )

        for (raw in badCases) {
            assertNull("Expected rejection for: $raw", GameWireCodec.decodeStrict(raw))
        }

        val tooManyEntries = (1..17).joinToString(",") { """"k$it":"v$it"""" }
        assertEquals("a b c d", GameWireCodec.sanitizeForLog("a\u2028b\u2029c\uD800d"))
        assertNull(
            GameWireCodec.decodeStrict(
                """{"v":1,"game":"pool8","sid":"$sid","seq":1,"op":"move","p":{$tooManyEntries}}"""
            )
        )

        val oversized = " ".repeat(GameWireCodec.MAX_GAME_PAYLOAD_BYTES) + valid
        assertNull(GameWireCodec.decodeStrict(oversized))
        assertNull(GameWireCodec.decodeStrict(oversized.toByteArray(Charsets.UTF_8)))

        val badUtf8 = byteArrayOf('{'.code.toByte(), 0xFF.toByte(), 0xFE.toByte(), '}'.code.toByte())
        assertNull(GameWireCodec.decodeStrict(badUtf8))
    }

    @Test
    fun fixedSeedMalformedInputFuzzNeverCrashes() {
        val rng = Random(20270101L)
        for (i in 0 until 500) {
            val len = rng.nextInt(0, GameWireCodec.MAX_GAME_PAYLOAD_BYTES + 256)
            val bytes = ByteArray(len)
            rng.nextBytes(bytes)
            assertNull(GameWireCodec.decodeStrict(bytes))
        }
    }

    @Test
    fun sanitizeForLogStripsControlAndInvisibleChars() {
        val dirty = "ok\r\n\t\u0000\u202Eline"
        val clean = GameWireCodec.sanitizeForLog(dirty)
        assertFalse(clean.contains('\n'))
        assertFalse(clean.contains('\r'))
        assertFalse(clean.contains('\u0000'))
        assertFalse(clean.contains('\u202E'))
    }
}
