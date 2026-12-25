package app.kyrn.feed

import app.kyrn.nostr.NostrEvent
import app.kyrn.nostr.NostrIdentity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

private const val TUNING_NOW = 1_800_000_000L
private const val TUNING_MIN = 1_797_724_800L

class FeedTuningConfigTest {
    private val signer = NostrIdentity.generate()
    private val stranger = NostrIdentity.generate()

    private fun goodContent(overrides: Map<String, String> = emptyMap()): String {
        val base = linkedMapOf(
            "half_life_hours" to "18.0",
            "like_weight" to "1.5",
            "reply_weight" to "2.5",
            "repost_weight" to "2.0",
            "tip_weight" to "4.0",
            "open_weight" to "0.5",
            "scroll_past_penalty" to "0.2",
            "topic_boost" to "0.4",
            "language_boost" to "0.3",
            "show_less_penalty" to "0.75",
            "discovery_share" to "0.20"
        )
        base.putAll(overrides)
        return base.entries.joinToString(separator = ",", prefix = "{", postfix = "}") { (k, v) -> "\"$k\":$v" }
    }

    private fun signedEvent(
        content: String = goodContent(),
        tags: List<List<String>> = listOf(listOf("d", FeedTuningConfig.D_TAG), listOf("v", FeedTuningConfig.VERSION)),
        kind: Int = FeedTuningConfig.KIND,
        createdAt: Int = TUNING_NOW.toInt(),
        id: NostrIdentity = signer
    ): NostrEvent = NostrEvent(
        pubkey = id.publicKeyHex,
        createdAt = createdAt,
        kind = kind,
        tags = tags,
        content = content
    ).sign(id.privateKeyHex)

    @Test
    fun validSignedConfigAccepted() {
        val ev = signedEvent()
        val res = FeedTuningConfig.parse(ev, listOf(signer.publicKeyHex), TUNING_NOW, TUNING_MIN)
        assertTrue(res is FeedTuningConfig.Result.Accepted)
        val accepted = res as FeedTuningConfig.Result.Accepted
        assertEquals(18.0, accepted.tuning.halfLifeHours, 1e-6)
        assertEquals(0.20, accepted.tuning.discoveryShare, 1e-6)
        assertEquals(4.0, accepted.tuning.tipWeight, 1e-6)
    }

    @Test
    fun rejectsUnpinnedWrongKindTagsAndClockBounds() {
        val ev = signedEvent()
        assertEquals(
            FeedTuningConfig.Result.Rejected(FeedTuningConfig.Reason.NO_PINNED_KEY),
            FeedTuningConfig.parse(ev, emptyList(), TUNING_NOW, TUNING_MIN)
        )
        assertEquals(
            FeedTuningConfig.Result.Rejected(FeedTuningConfig.Reason.UNPINNED_AUTHOR),
            FeedTuningConfig.parse(signedEvent(id = stranger), listOf(signer.publicKeyHex), TUNING_NOW, TUNING_MIN)
        )
        assertEquals(
            FeedTuningConfig.Result.Rejected(FeedTuningConfig.Reason.WRONG_KIND),
            FeedTuningConfig.parse(signedEvent(kind = 30079), listOf(signer.publicKeyHex), TUNING_NOW, TUNING_MIN)
        )
        assertEquals(
            FeedTuningConfig.Result.Rejected(FeedTuningConfig.Reason.BAD_D_TAG),
            FeedTuningConfig.parse(
                signedEvent(tags = listOf(listOf("d", "relay-pool-v1"), listOf("v", "1"))),
                listOf(signer.publicKeyHex), TUNING_NOW, TUNING_MIN
            )
        )
        assertEquals(
            FeedTuningConfig.Result.Rejected(FeedTuningConfig.Reason.BAD_VERSION),
            FeedTuningConfig.parse(
                signedEvent(tags = listOf(listOf("d", FeedTuningConfig.D_TAG), listOf("v", "2"))),
                listOf(signer.publicKeyHex), TUNING_NOW, TUNING_MIN
            )
        )
        assertEquals(
            FeedTuningConfig.Result.Rejected(FeedTuningConfig.Reason.TOO_OLD),
            FeedTuningConfig.parse(
                signedEvent(createdAt = (TUNING_MIN - 1).toInt()),
                listOf(signer.publicKeyHex), TUNING_NOW, TUNING_MIN
            )
        )
        assertEquals(
            FeedTuningConfig.Result.Rejected(FeedTuningConfig.Reason.IN_FUTURE),
            FeedTuningConfig.parse(
                signedEvent(createdAt = (TUNING_NOW + FeedTuningConfig.MAX_FUTURE_SKEW_SEC + 5).toInt()),
                listOf(signer.publicKeyHex), TUNING_NOW, TUNING_MIN
            )
        )
    }

    @Test
    fun rejectsBadContentAndOutOfBoundsValues() {
        val missingKey = goodContent().replace("\"discovery_share\":0.20", "").replace(",}", "}")
        assertEquals(
            FeedTuningConfig.Result.Rejected(FeedTuningConfig.Reason.BAD_CONTENT),
            FeedTuningConfig.parse(signedEvent(content = missingKey), listOf(signer.publicKeyHex), TUNING_NOW, TUNING_MIN)
        )
        val extraKey = goodContent().dropLast(1) + ",\"unknown\":1}"
        assertEquals(
            FeedTuningConfig.Result.Rejected(FeedTuningConfig.Reason.BAD_CONTENT),
            FeedTuningConfig.parse(signedEvent(content = extraKey), listOf(signer.publicKeyHex), TUNING_NOW, TUNING_MIN)
        )
        val zeroDiscovery = goodContent(mapOf("discovery_share" to "0.0"))
        assertEquals(
            FeedTuningConfig.Result.Rejected(FeedTuningConfig.Reason.OUT_OF_BOUNDS),
            FeedTuningConfig.parse(signedEvent(content = zeroDiscovery), listOf(signer.publicKeyHex), TUNING_NOW, TUNING_MIN)
        )
        val showLessOne = goodContent(mapOf("show_less_penalty" to "1.0"))
        assertEquals(
            FeedTuningConfig.Result.Rejected(FeedTuningConfig.Reason.OUT_OF_BOUNDS),
            FeedTuningConfig.parse(signedEvent(content = showLessOne), listOf(signer.publicKeyHex), TUNING_NOW, TUNING_MIN)
        )
        val negWeight = goodContent(mapOf("like_weight" to "-0.5"))
        assertEquals(
            FeedTuningConfig.Result.Rejected(FeedTuningConfig.Reason.OUT_OF_BOUNDS),
            FeedTuningConfig.parse(signedEvent(content = negWeight), listOf(signer.publicKeyHex), TUNING_NOW, TUNING_MIN)
        )
    }

    @Test
    fun stateStoreEnforcesMonotonicReplaceAndFallsBackCleanly() {
        var stored: String? = "{corrupt"
        val storage = object : FeedTuningState.Storage {
            override fun read(): String? = stored
            override fun write(json: String?) { stored = json }
        }
        val state = FeedTuningState(
            storage = storage,
            pinnedKeys = { listOf(signer.publicKeyHex) },
            nowSec = { TUNING_NOW },
            minCreatedAt = TUNING_MIN
        )
        state.load()
        assertEquals(FeedTuning.DEFAULT, state.effective.value)

        val ev1 = signedEvent(content = goodContent(mapOf("half_life_hours" to "24.0")), createdAt = (TUNING_NOW - 10).toInt())
        assertTrue(state.offer(FeedTuningConfig.toJson(ev1)))
        assertEquals(24.0, state.effective.value.halfLifeHours, 1e-6)

        val evOlder = signedEvent(content = goodContent(mapOf("half_life_hours" to "6.0")), createdAt = (TUNING_NOW - 20).toInt())
        assertFalse(state.offer(FeedTuningConfig.toJson(evOlder)))
        assertEquals(24.0, state.effective.value.halfLifeHours, 1e-6)

        val ev2 = signedEvent(content = goodContent(mapOf("half_life_hours" to "36.0")), createdAt = TUNING_NOW.toInt())
        assertTrue(state.offer(FeedTuningConfig.toJson(ev2)))
        assertEquals(36.0, state.effective.value.halfLifeHours, 1e-6)

        var clock = TUNING_NOW - FeedTuningConfig.MAX_FUTURE_SKEW_SEC - 600L
        val laggedState = FeedTuningState(
            storage = object : FeedTuningState.Storage {
                override fun read(): String? = stored
                override fun write(json: String?) { stored = json }
            },
            pinnedKeys = { listOf(signer.publicKeyHex) },
            nowSec = { clock },
            minCreatedAt = TUNING_MIN
        )
        laggedState.load()
        assertEquals(FeedTuning.DEFAULT, laggedState.effective.value)
        val evRollback = signedEvent(
            content = goodContent(mapOf("half_life_hours" to "8.0")),
            createdAt = (clock - 10).toInt()
        )
        assertFalse(laggedState.offer(FeedTuningConfig.toJson(evRollback)))

        val failingState = FeedTuningState(
            storage = object : FeedTuningState.Storage {
                override fun read(): String? = null
                override fun write(json: String?) { throw java.io.IOException("disk full") }
            },
            pinnedKeys = { listOf(signer.publicKeyHex) },
            nowSec = { TUNING_NOW },
            minCreatedAt = TUNING_MIN
        )
        assertFalse(failingState.offer(FeedTuningConfig.toJson(ev2)))
        assertEquals(FeedTuning.DEFAULT, failingState.effective.value)
    }

    @Test
    fun rejectsDuplicateJsonKeysAndLowDiscoveryShare() {
        val dupContent = """{"half_life_hours":12,"half_life_hours":18,"like_weight":1,"reply_weight":2,"repost_weight":2,"tip_weight":3,"open_weight":0.4,"scroll_past_penalty":0.15,"topic_boost":0.35,"language_boost":0.25,"show_less_penalty":0.75,"discovery_share":0.20}"""
        val evDupContent = signedEvent(content = dupContent)
        assertEquals(
            FeedTuningConfig.Result.Rejected(FeedTuningConfig.Reason.BAD_CONTENT),
            FeedTuningConfig.parse(FeedTuningConfig.toJson(evDupContent), listOf(signer.publicKeyHex), TUNING_NOW, TUNING_MIN)
        )
        val validJson = FeedTuningConfig.toJson(signedEvent())
        val dupOuter = validJson.replaceFirst("\"kind\":30078", "\"kind\":1,\"kind\":30078")
        assertEquals(
            FeedTuningConfig.Result.Rejected(FeedTuningConfig.Reason.NOT_JSON),
            FeedTuningConfig.parse(dupOuter, listOf(signer.publicKeyHex), TUNING_NOW, TUNING_MIN)
        )
        val lowDisc = signedEvent(content = goodContent(mapOf("discovery_share" to "0.10")))
        assertEquals(
            FeedTuningConfig.Result.Rejected(FeedTuningConfig.Reason.OUT_OF_BOUNDS),
            FeedTuningConfig.parse(FeedTuningConfig.toJson(lowDisc), listOf(signer.publicKeyHex), TUNING_NOW, TUNING_MIN)
        )
        assertTrue(FeedTuningConfig.SIGNER_PUBKEYS.isNotEmpty())
        assertTrue(FeedTuningConfig.SIGNER_PUBKEYS.all { Regex("^[0-9a-f]{64}$").matches(it) })
    }

    @Test
    fun fixedSeedMalformedInputsRejectedCleanly() {
        val validJson = FeedTuningConfig.toJson(signedEvent())
        val rnd = Random(0x20261220L)
        val state = FeedTuningState(
            storage = object : FeedTuningState.Storage {
                override fun read(): String? = null
                override fun write(json: String?) {}
            },
            pinnedKeys = { listOf(signer.publicKeyHex) },
            nowSec = { TUNING_NOW },
            minCreatedAt = TUNING_MIN
        )
        repeat(250) { i ->
            val bad = when (i % 5) {
                0 -> validJson.take(rnd.nextInt(validJson.length))
                1 -> {
                    val chars = validJson.toCharArray()
                    val pos = rnd.nextInt(chars.size)
                    chars[pos] = if (chars[pos] == 'a') 'b' else 'a'
                    String(chars)
                }
                2 -> ByteArray(rnd.nextInt(256)) { rnd.nextInt(32, 127).toByte() }.toString(Charsets.UTF_8)
                3 -> "a".repeat(FeedTuningConfig.MAX_EVENT_BYTES + 32)
                else -> ""
            }
            val res = FeedTuningConfig.parse(bad, listOf(signer.publicKeyHex), TUNING_NOW, TUNING_MIN)
            assertTrue("iter $i unexpectedly accepted", res is FeedTuningConfig.Result.Rejected)
            assertFalse(state.offer(bad))
            assertEquals(FeedTuning.DEFAULT, state.effective.value)
        }
    }
}
