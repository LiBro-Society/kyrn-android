package app.kyrn.play.wild8s

import app.kyrn.play.core.GameEnvelope
import java.nio.ByteBuffer
import java.security.MessageDigest

object Wild8sProtocol {
    const val MIN_PLAYERS = 2
    const val MAX_PLAYERS = 6
    const val INITIAL_HAND_SIZE = 7
    const val DECK_SIZE = 108
    const val MAX_ROUND = 10_000
    const val MAX_DRAW_SEQ = 100_000
    const val MAX_ACTION_TEXT_CHARS = 80

    const val KIND_DEAL_COMMIT = "deal_commit"
    const val KIND_HAND_DEAL = "hand_deal"
    const val KIND_PLAY = "play"
    const val KIND_DRAW_REQ = "draw_req"
    const val KIND_DRAW_GRANT = "draw_grant"
    const val KIND_DRAW_CARDS = "draw_cards"
    const val KIND_CATCH = "catch"
    const val KIND_DEAL_REVEAL = "deal_reveal"
    const val KIND_NEXT_ROUND = "next_round"

    const val DRAW_REASON_VOLUNTARY = "voluntary"
    const val DRAW_REASON_DRAW_TWO = "draw2"
    const val DRAW_REASON_WILD_FOUR = "wild4"
    const val DRAW_REASON_CATCH = "catch"

    val VALID_DRAW_REASONS = setOf(
        DRAW_REASON_VOLUNTARY,
        DRAW_REASON_DRAW_TWO,
        DRAW_REASON_WILD_FOUR,
        DRAW_REASON_CATCH
    )

    private const val DEAL_DOMAIN = "kyrn-wild8s-deal-v1\u0000"
    private const val TOK_DOMAIN = "kyrn-wild8s-tok-v1\u0000"
    private const val LEAF_DOMAIN = "kyrn-wild8s-leaf-v1\u0000"
    private const val NODE_DOMAIN = "kyrn-wild8s-node-v1\u0000"
    private const val EMPTY_LEAF_DOMAIN = "kyrn-wild8s-empty-v1\u0000"

    internal val HEX64 = Regex("^[0-9a-f]{64}$")
    internal val HEX32 = Regex("^[0-9a-f]{32}$")
    internal val SID32 = Regex("^[0-9a-f]{32}$")
    internal val CONTROL_OR_FORMAT = Regex("[\\p{Cc}\\p{Cf}\\p{Zl}\\p{Zp}\\p{Cs}]")

    private val EMPTY_LEAF_HASH: ByteArray by lazy {
        MessageDigest.getInstance("SHA-256").digest(EMPTY_LEAF_DOMAIN.toByteArray(Charsets.UTF_8))
    }

    fun deriveCardTokenHex(
        sessionId: String,
        round: Int,
        drawSeq: Int,
        holderPubkey: String,
        cardId: Int,
        slot: Int,
        saltBytes: ByteArray
    ): String {
        val sidBytes = hexToBytes(sessionId) ?: throw IllegalArgumentException("Invalid sessionId")
        val holderBytes = hexToBytes(holderPubkey.trim().lowercase())
            ?: throw IllegalArgumentException("Invalid holderPubkey")
        require(sidBytes.size == 16 && holderBytes.size == 32 && saltBytes.size == 32)
        require(round in 1..MAX_ROUND && drawSeq in 0..MAX_DRAW_SEQ)
        require(cardId in 0 until DECK_SIZE && slot in 0..7)
        val md = MessageDigest.getInstance("SHA-256")
        md.update(TOK_DOMAIN.toByteArray(Charsets.UTF_8))
        md.update(sidBytes)
        md.update(ByteBuffer.allocate(8).putInt(round).putInt(drawSeq).array())
        md.update(holderBytes)
        md.update(cardId.toByte())
        md.update(slot.toByte())
        md.update(saltBytes)
        return bytesToHex(md.digest().copyOfRange(0, 16))
    }

    fun computeCardLeafBytes(
        sessionId: String,
        round: Int,
        drawSeq: Int,
        holderPubkey: String,
        cardId: Int,
        slot: Int,
        tokenHex: String
    ): ByteArray? {
        if (!SID32.matches(sessionId) || !HEX64.matches(holderPubkey) || !HEX32.matches(tokenHex)) return null
        if (round !in 1..MAX_ROUND || drawSeq !in 0..MAX_DRAW_SEQ) return null
        if (cardId !in 0 until DECK_SIZE || slot !in 0..7) return null
        val sidBytes = hexToBytes(sessionId) ?: return null
        val holderBytes = hexToBytes(holderPubkey) ?: return null
        val tokBytes = hexToBytes(tokenHex) ?: return null
        if (sidBytes.size != 16 || holderBytes.size != 32 || tokBytes.size != 16) return null
        val md = MessageDigest.getInstance("SHA-256")
        md.update(LEAF_DOMAIN.toByteArray(Charsets.UTF_8))
        md.update(sidBytes)
        md.update(ByteBuffer.allocate(8).putInt(round).putInt(drawSeq).array())
        md.update(holderBytes)
        md.update(cardId.toByte())
        md.update(slot.toByte())
        md.update(tokBytes)
        return md.digest()
    }

    fun merkleDepth(leafCount: Int): Int = when {
        leafCount <= 1 -> 0
        leafCount == 2 -> 1
        leafCount <= 4 -> 2
        leafCount <= 8 -> 3
        else -> -1
    }

    private fun hashMerkleNode(left: ByteArray, right: ByteArray): ByteArray {
        val md = MessageDigest.getInstance("SHA-256")
        md.update(NODE_DOMAIN.toByteArray(Charsets.UTF_8))
        md.update(left)
        md.update(right)
        return md.digest()
    }

    private fun buildMerkleLevels(leaves: List<ByteArray>): List<List<ByteArray>> {
        val depth = merkleDepth(leaves.size)
        require(leaves.isNotEmpty() && depth >= 0) { "Invalid leaf count: ${leaves.size}" }
        val width = 1 shl depth
        val level0 = ArrayList<ByteArray>(width)
        for (i in 0 until width) {
            level0.add(if (i < leaves.size) leaves[i] else EMPTY_LEAF_HASH)
        }
        val levels = ArrayList<List<ByteArray>>(depth + 1)
        levels.add(level0)
        var cur: List<ByteArray> = level0
        while (cur.size > 1) {
            val next = ArrayList<ByteArray>(cur.size / 2)
            var i = 0
            while (i < cur.size) {
                next.add(hashMerkleNode(cur[i], cur[i + 1]))
                i += 2
            }
            levels.add(next)
            cur = next
        }
        return levels
    }

    fun computeMerkleRootHex(leaves: List<ByteArray>): String =
        bytesToHex(buildMerkleLevels(leaves).last().first())

    fun computeMerkleProofHex(leaves: List<ByteArray>, slot: Int): List<String> {
        require(slot in leaves.indices) { "Slot out of bounds: $slot" }
        val levels = buildMerkleLevels(leaves)
        val proof = ArrayList<String>(levels.size - 1)
        var idx = slot
        for (lvl in 0 until levels.lastIndex) {
            val siblingIdx = idx xor 1
            proof.add(bytesToHex(levels[lvl][siblingIdx]))
            idx = idx ushr 1
        }
        return proof
    }

    fun verifyMerkleProof(
        leaf: ByteArray,
        slot: Int,
        leafCount: Int,
        proofHex: List<String>,
        expectedRootHex: String
    ): Boolean {
        val depth = merkleDepth(leafCount)
        if (depth < 0 || slot !in 0 until leafCount) return false
        if (proofHex.size != depth || !HEX64.matches(expectedRootHex)) return false
        val expected = hexToBytes(expectedRootHex) ?: return false
        var cur = leaf
        var idx = slot
        for (sibHex in proofHex) {
            if (!HEX64.matches(sibHex)) return false
            val sib = hexToBytes(sibHex) ?: return false
            cur = if ((idx and 1) == 0) hashMerkleNode(cur, sib) else hashMerkleNode(sib, cur)
            idx = idx ushr 1
        }
        return MessageDigest.isEqual(cur, expected)
    }

    fun computeBatchRootHex(
        sessionId: String,
        round: Int,
        drawSeq: Int,
        holderPubkey: String,
        cards: List<Int>,
        tokens: List<String>
    ): String? {
        if (cards.isEmpty() || cards.size != tokens.size || cards.size > 8) return null
        val leaves = ArrayList<ByteArray>(cards.size)
        for (i in cards.indices) {
            val leaf = computeCardLeafBytes(sessionId, round, drawSeq, holderPubkey, cards[i], i, tokens[i])
                ?: return null
            leaves.add(leaf)
        }
        return computeMerkleRootHex(leaves)
    }

    fun computeDealCommitHex(
        sessionId: String,
        round: Int,
        deckOrder: List<Int>,
        saltBytes: ByteArray
    ): String = bytesToHex(computeDealCommitBytes(sessionId, round, deckOrder, saltBytes))

    fun verifyDealCommit(
        expectedCommitHex: String,
        sessionId: String,
        round: Int,
        deckOrder: List<Int>,
        saltHex: String
    ): Boolean {
        if (!HEX64.matches(expectedCommitHex) || !HEX64.matches(saltHex)) return false
        val expected = hexToBytes(expectedCommitHex) ?: return false
        val salt = hexToBytes(saltHex) ?: return false
        if (salt.size != 32) return false
        val computed = try {
            computeDealCommitBytes(sessionId, round, deckOrder, salt)
        } catch (_: Exception) {
            return false
        }
        return MessageDigest.isEqual(computed, expected)
    }

    private fun computeDealCommitBytes(
        sessionId: String,
        round: Int,
        deckOrder: List<Int>,
        saltBytes: ByteArray
    ): ByteArray {
        val sidBytes = hexToBytes(sessionId)
            ?: throw IllegalArgumentException("Invalid sessionId hex")
        require(sidBytes.size == 16) { "sessionId must be 16 bytes" }
        require(round in 1..MAX_ROUND) { "round out of range" }
        require(isValidFullDeck(deckOrder)) { "deckOrder must be a permutation of 0..107" }
        require(saltBytes.size == 32) { "salt must be 32 bytes" }

        val md = MessageDigest.getInstance("SHA-256")
        md.update(DEAL_DOMAIN.toByteArray(Charsets.UTF_8))
        md.update(sidBytes)
        md.update(ByteBuffer.allocate(8).putLong(round.toLong()).array())
        val deckBytes = ByteArray(DECK_SIZE)
        for (i in 0 until DECK_SIZE) {
            deckBytes[i] = deckOrder[i].toByte()
        }
        md.update(deckBytes)
        md.update(saltBytes)
        return md.digest()
    }

    fun isValidFullDeck(deckOrder: List<Int>): Boolean {
        if (deckOrder.size != DECK_SIZE) return false
        val seen = BooleanArray(DECK_SIZE)
        for (id in deckOrder) {
            if (id !in 0 until DECK_SIZE || seen[id]) return false
            seen[id] = true
        }
        return true
    }

    fun sanitizeActionText(raw: String?): String {
        if (raw.isNullOrEmpty()) return ""
        val sb = StringBuilder(minOf(raw.length, MAX_ACTION_TEXT_CHARS))
        var i = 0
        while (i < raw.length && sb.length < MAX_ACTION_TEXT_CHARS) {
            val ch = raw[i]
            if (Character.isSurrogate(ch) || CONTROL_OR_FORMAT.containsMatchIn(ch.toString())) {
                sb.append(' ')
            } else {
                sb.append(ch)
            }
            i++
        }
        return sb.toString().trim()
    }

    fun isCleanActionText(raw: String): Boolean =
        raw.length <= MAX_ACTION_TEXT_CHARS &&
            !CONTROL_OR_FORMAT.containsMatchIn(raw) &&
            !hasUnpairedSurrogate(raw)

    fun parseStrictNonNegativeInt(raw: String?, max: Int = Int.MAX_VALUE): Int? {
        if (raw.isNullOrEmpty()) return null
        if (raw != "0" && (raw.startsWith("0") || !raw.all { it in '0'..'9' })) return null
        val v = raw.toLongOrNull() ?: return null
        return if (v in 0L..max.toLong()) v.toInt() else null
    }

    fun parseStrictPositiveInt(raw: String?, max: Int = Int.MAX_VALUE): Int? {
        val v = parseStrictNonNegativeInt(raw, max) ?: return null
        return if (v >= 1) v else null
    }

    fun hexToBytes(hex: String): ByteArray? {
        if (hex.length % 2 != 0) return null
        val out = ByteArray(hex.length / 2)
        for (i in out.indices) {
            val hi = hexDigit(hex[i * 2])
            val lo = hexDigit(hex[i * 2 + 1])
            if (hi < 0 || lo < 0) return null
            out[i] = ((hi shl 4) or lo).toByte()
        }
        return out
    }

    fun bytesToHex(bytes: ByteArray): String {
        val hexChars = "0123456789abcdef"
        val out = CharArray(bytes.size * 2)
        for (i in bytes.indices) {
            val v = bytes[i].toInt() and 0xFF
            out[i * 2] = hexChars[v ushr 4]
            out[i * 2 + 1] = hexChars[v and 0x0F]
        }
        return String(out)
    }

    private fun hexDigit(c: Char): Int = when (c) {
        in '0'..'9' -> c - '0'
        in 'a'..'f' -> c - 'a' + 10
        else -> -1
    }

    internal fun hasUnpairedSurrogate(value: String): Boolean {
        var i = 0
        while (i < value.length) {
            val ch = value[i]
            if (Character.isHighSurrogate(ch)) {
                if (i + 1 >= value.length || !Character.isLowSurrogate(value[i + 1])) return true
                i += 2
                continue
            }
            if (Character.isLowSurrogate(ch)) return true
            i++
        }
        return false
    }
}

enum class Wild8sColor(val wireId: String, val displayName: String) {
    RED("r", "Red"),
    BLUE("b", "Blue"),
    GREEN("g", "Green"),
    YELLOW("y", "Yellow");

    companion object {
        fun fromWireId(raw: String?): Wild8sColor? =
            if (raw.isNullOrEmpty()) null else entries.firstOrNull { it.wireId == raw }
    }
}

enum class Wild8sCardKind(val wireId: String, val label: String, val isWild: Boolean = false) {
    ZERO("0", "0"),
    ONE("1", "1"),
    TWO("2", "2"),
    THREE("3", "3"),
    FOUR("4", "4"),
    FIVE("5", "5"),
    SIX("6", "6"),
    SEVEN("7", "7"),
    EIGHT("8", "8"),
    NINE("9", "9"),
    SKIP("skip", "⊘"),
    REVERSE("rev", "⇄"),
    DRAW_TWO("d2", "+2"),
    WILD("wild", "W", isWild = true),
    WILD_DRAW_FOUR("wd4", "+4", isWild = true);

    val isAction: Boolean
        get() = this == SKIP || this == REVERSE || this == DRAW_TWO || isWild

    companion object {
        fun fromWireId(raw: String?): Wild8sCardKind? =
            if (raw.isNullOrEmpty()) null else entries.firstOrNull { it.wireId == raw }

        internal val NUMBERS = listOf(ZERO, ONE, TWO, THREE, FOUR, FIVE, SIX, SEVEN, EIGHT, NINE)
    }
}

data class Wild8sCard(
    val id: Int,
    val color: Wild8sColor?,
    val kind: Wild8sCardKind
) {
    init {
        require(id in 0 until Wild8sProtocol.DECK_SIZE) { "Card ID out of range: $id" }
        if (kind.isWild) {
            require(color == null) { "Wild card must have null color" }
        } else {
            require(color != null) { "Non-wild card must have a color" }
        }
    }

    fun canPlayOn(topCard: Wild8sCard, activeColor: Wild8sColor): Boolean {
        if (kind.isWild) return true
        if (color == activeColor) return true
        return kind == topCard.kind
    }

    fun shortLabel(): String = when (kind) {
        Wild8sCardKind.WILD -> "Wild"
        Wild8sCardKind.WILD_DRAW_FOUR -> "Wild +4"
        Wild8sCardKind.SKIP -> "${color?.displayName.orEmpty()} Skip"
        Wild8sCardKind.REVERSE -> "${color?.displayName.orEmpty()} Reverse"
        Wild8sCardKind.DRAW_TWO -> "${color?.displayName.orEmpty()} +2"
        else -> "${color?.displayName.orEmpty()} ${kind.label}"
    }.trim()

    companion object {
        private const val CARDS_PER_COLOR = 25

        private val DECK: List<Wild8sCard> = buildDeck()

        private fun buildDeck(): List<Wild8sCard> {
            val cards = ArrayList<Wild8sCard>(Wild8sProtocol.DECK_SIZE)
            var nextId = 0
            for (color in Wild8sColor.entries) {
                cards.add(Wild8sCard(nextId++, color, Wild8sCardKind.ZERO))
                for (num in 1..9) {
                    val kind = Wild8sCardKind.NUMBERS[num]
                    cards.add(Wild8sCard(nextId++, color, kind))
                    cards.add(Wild8sCard(nextId++, color, kind))
                }
                cards.add(Wild8sCard(nextId++, color, Wild8sCardKind.SKIP))
                cards.add(Wild8sCard(nextId++, color, Wild8sCardKind.SKIP))
                cards.add(Wild8sCard(nextId++, color, Wild8sCardKind.REVERSE))
                cards.add(Wild8sCard(nextId++, color, Wild8sCardKind.REVERSE))
                cards.add(Wild8sCard(nextId++, color, Wild8sCardKind.DRAW_TWO))
                cards.add(Wild8sCard(nextId++, color, Wild8sCardKind.DRAW_TWO))
            }
            repeat(4) { cards.add(Wild8sCard(nextId++, null, Wild8sCardKind.WILD)) }
            repeat(4) { cards.add(Wild8sCard(nextId++, null, Wild8sCardKind.WILD_DRAW_FOUR)) }
            check(cards.size == Wild8sProtocol.DECK_SIZE) { "Deck must contain exactly 108 cards" }
            check(CARDS_PER_COLOR * Wild8sColor.entries.size + 8 == Wild8sProtocol.DECK_SIZE)
            return cards
        }

        fun fromId(id: Int): Wild8sCard? =
            if (id in 0 until Wild8sProtocol.DECK_SIZE) DECK[id] else null

        fun allCards(): List<Wild8sCard> = DECK
    }
}

enum class Wild8sPhase {
    WAITING_DEAL,
    PLAYING,
    ROUND_OVER;

    companion object {
        fun fromStored(raw: String?): Wild8sPhase? =
            if (raw.isNullOrEmpty()) null else entries.firstOrNull { it.name == raw }
    }
}

data class Wild8sDrawGrantRecord(
    val owner: String,
    val root: String,
    val count: Int,
    val usedMask: Int = 0
) {
    init {
        require(Wild8sProtocol.HEX64.matches(owner)) { "Invalid grant owner" }
        require(Wild8sProtocol.HEX64.matches(root)) { "Invalid grant root" }
        require(count in 1..4) { "Invalid grant count" }
        val maxMask = (1 shl count) - 1
        require(usedMask in 0..maxMask) { "Invalid usedMask" }
    }
}

data class Wild8sDrawBatch(
    val cards: List<Int>,
    val tokens: List<String>
) {
    init {
        require(cards.size in 1..4 && cards.size == tokens.size) { "Invalid draw batch size" }
        require(cards.all { it in 0 until Wild8sProtocol.DECK_SIZE }) { "Invalid card in batch" }
        require(cards.distinct().size == cards.size) { "Duplicate card in batch" }
        require(tokens.all { Wild8sProtocol.HEX32.matches(it) }) { "Invalid token in batch" }
    }
}

data class Wild8sCardProof(
    val drawSeq: Int,
    val slot: Int,
    val tokenHex: String,
    val proofHex: List<String>
)

data class Wild8sState(
    val round: Int = 1,
    val phase: Wild8sPhase = Wild8sPhase.WAITING_DEAL,
    val dealCommit: String? = null,
    val topCardId: Int? = null,
    val activeColor: Wild8sColor? = null,
    val direction: Int = 1,
    val turnPlayer: String? = null,
    val awaitingDrawFor: String? = null,
    val awaitingDrawCount: Int = 0,
    val awaitingDrawReason: String? = null,
    val drawPileCount: Int = 0,
    val discardPile: List<Int> = emptyList(),
    val handCounts: Map<String, Int> = emptyMap(),
    val calledLastCard: Set<String> = emptySet(),
    val drawGrantSeq: Int = 0,
    val lastDrawGrantTo: String? = null,
    val lastDrawGrantCount: Int = 0,
    val winnerPubkey: String? = null,
    val lastActionText: String = "",
    val reshuffleCount: Int = 0,
    val handRoots: Map<String, String> = emptyMap(),
    val initialUsedMask: Map<String, Int> = emptyMap(),
    val drawGrants: Map<Int, Wild8sDrawGrantRecord> = emptyMap(),
    val dealtRoster: List<String> = emptyList(),
    val openingTopCardId: Int? = null,
    val dealVerified: Boolean = false
)

data class Wild8sPrivateHand(
    val sessionId: String,
    val round: Int,
    val dealCommit: String,
    val cards: List<Int>,
    val appliedDrawSeqs: Set<Int> = emptySet(),
    val initialCards: List<Int> = cards,
    val initialTokens: List<String> = emptyList(),
    val drawBatches: Map<Int, Wild8sDrawBatch> = emptyMap(),
    val usedSlots: Set<String> = emptySet()
) {
    init {
        require(Wild8sProtocol.SID32.matches(sessionId)) { "Invalid sessionId" }
        require(round in 1..Wild8sProtocol.MAX_ROUND) { "Invalid round" }
        require(Wild8sProtocol.HEX64.matches(dealCommit)) { "Invalid dealCommit" }
        require(cards.size <= Wild8sProtocol.DECK_SIZE) { "Hand exceeds deck size" }
        require(cards.all { it in 0 until Wild8sProtocol.DECK_SIZE }) { "Invalid card id in hand" }
        require(cards.distinct().size == cards.size) { "Duplicate card id in hand" }
        require(appliedDrawSeqs.all { it in 1..Wild8sProtocol.MAX_DRAW_SEQ }) { "Invalid draw seq" }
        require(initialTokens.isEmpty() || initialTokens.size == initialCards.size) { "Initial token count mismatch" }
        require(initialTokens.all { Wild8sProtocol.HEX32.matches(it) }) { "Invalid initial token" }
    }

    fun proofForCard(ownerPubkey: String, cardId: Int): Wild8sCardProof? {
        val normOwner = ownerPubkey.trim().lowercase()
        if (!Wild8sProtocol.HEX64.matches(normOwner)) return null
        if (initialTokens.size == initialCards.size && initialCards.isNotEmpty()) {
            val initSlot = initialCards.indexOf(cardId)
            if (initSlot >= 0 && "0:$initSlot" !in usedSlots) {
                val leaves = ArrayList<ByteArray>(initialCards.size)
                for (i in initialCards.indices) {
                    val leaf = Wild8sProtocol.computeCardLeafBytes(
                        sessionId, round, 0, normOwner, initialCards[i], i, initialTokens[i]
                    ) ?: return null
                    leaves.add(leaf)
                }
                val proof = Wild8sProtocol.computeMerkleProofHex(leaves, initSlot)
                return Wild8sCardProof(
                    drawSeq = 0,
                    slot = initSlot,
                    tokenHex = initialTokens[initSlot],
                    proofHex = proof
                )
            }
        }
        for (dseq in drawBatches.keys.sorted()) {
            val batch = drawBatches[dseq] ?: continue
            val slot = batch.cards.indexOf(cardId)
            if (slot >= 0 && "$dseq:$slot" !in usedSlots) {
                val leaves = ArrayList<ByteArray>(batch.cards.size)
                for (i in batch.cards.indices) {
                    val leaf = Wild8sProtocol.computeCardLeafBytes(
                        sessionId, round, dseq, normOwner, batch.cards[i], i, batch.tokens[i]
                    ) ?: return null
                    leaves.add(leaf)
                }
                val proof = Wild8sProtocol.computeMerkleProofHex(leaves, slot)
                return Wild8sCardProof(
                    drawSeq = dseq,
                    slot = slot,
                    tokenHex = batch.tokens[slot],
                    proofHex = proof
                )
            }
        }
        return null
    }

    override fun toString(): String =
        "Wild8sPrivateHand(sessionId=$sessionId, round=$round, count=${cards.size})"
}

data class Wild8sHostDeck(
    val sessionId: String,
    val round: Int,
    val deckOrder: List<Int>,
    val nextDrawIndex: Int,
    val saltHex: String,
    val nextDrawSeq: Int = 1,
    val initialDeckOrder: List<Int> = deckOrder
) {
    init {
        require(Wild8sProtocol.SID32.matches(sessionId)) { "Invalid sessionId" }
        require(round in 1..Wild8sProtocol.MAX_ROUND) { "Invalid round" }
        require(Wild8sProtocol.isValidFullDeck(deckOrder)) { "Invalid deckOrder" }
        require(Wild8sProtocol.isValidFullDeck(initialDeckOrder)) { "Invalid initialDeckOrder" }
        require(nextDrawIndex in 0..Wild8sProtocol.DECK_SIZE) { "Invalid nextDrawIndex" }
        require(Wild8sProtocol.HEX64.matches(saltHex)) { "Invalid saltHex" }
        require(nextDrawSeq in 1..Wild8sProtocol.MAX_DRAW_SEQ) { "Invalid nextDrawSeq" }
    }

    val remainingCount: Int
        get() = (Wild8sProtocol.DECK_SIZE - nextDrawIndex).coerceAtLeast(0)

    override fun toString(): String =
        "Wild8sHostDeck(sessionId=$sessionId, round=$round, nextDrawIndex=$nextDrawIndex)"
}

data class PreparedWild8sDeal(
    val commitEnvelope: GameEnvelope,
    val hostDeck: Wild8sHostDeck,
    val hostHand: Wild8sPrivateHand,
    val peerHandEnvelopes: Map<String, GameEnvelope>
)

data class PreparedWild8sDrawGrant(
    val grantEnvelope: GameEnvelope,
    val privateDrawEnvelope: GameEnvelope?,
    val drawnCards: List<Int>,
    val drawnTokens: List<String>,
    val nextHostDeck: Wild8sHostDeck
)
