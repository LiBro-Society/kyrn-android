package app.kyrn.play.impostor

import app.kyrn.play.core.GameEnvelope
import java.nio.ByteBuffer
import java.security.MessageDigest

enum class ImpostorPhase {
    WAITING_DEAL,
    CLUES,
    VOTING,
    REVEALED;

    companion object {
        fun fromStored(raw: String?): ImpostorPhase? =
            if (raw.isNullOrEmpty()) null else entries.firstOrNull { it.name == raw }
    }
}

enum class ImpostorRole(val wireId: String) {
    CREW("crew"),
    IMPOSTOR("impostor");

    companion object {
        fun fromWireId(raw: String?): ImpostorRole? =
            if (raw.isNullOrEmpty()) null else entries.firstOrNull { it.wireId == raw }
    }
}

data class ImpostorClue(
    val playerPubkey: String,
    val text: String
)

data class ImpostorReveal(
    val deckId: String,
    val wordIndex: Int,
    val impostors: List<String>,
    val saltHex: String,
    val ejectedPubkey: String?,
    val winner: String,
    val voteCounts: Map<String, Int>,
    val verifiedDeal: Boolean
)

data class ImpostorState(
    val round: Int = 1,
    val phase: ImpostorPhase = ImpostorPhase.WAITING_DEAL,
    val deckId: String? = null,
    val impostorCount: Int = 1,
    val dealHash: String? = null,
    val clueOrder: List<String> = emptyList(),
    val clues: List<ImpostorClue> = emptyList(),
    val votes: Map<String, String> = emptyMap(),
    val reveal: ImpostorReveal? = null
) {
    fun activeCluePlayer(activePlayers: List<String>): String? {
        if (phase != ImpostorPhase.CLUES) return null
        val activeSet = activePlayers.toHashSet()
        val submitted = clues.asSequence().map { it.playerPubkey }.toHashSet()
        return clueOrder.firstOrNull { it in activeSet && it !in submitted }
    }

    fun allActivePlayersVoted(activePlayers: List<String>): Boolean =
        activePlayers.isNotEmpty() && activePlayers.all { votes.containsKey(it) }
}

data class ImpostorPrivateRole(
    val sessionId: String,
    val round: Int,
    val role: ImpostorRole,
    val deckId: String,
    val wordIndex: Int?
) {
    init {
        require(ImpostorProtocol.SID32.matches(sessionId)) { "Invalid sessionId" }
        require(round >= 1) { "Invalid round" }
        require(ImpostorWordDecks.isConcreteDeckId(deckId)) { "Invalid deckId" }
        if (role == ImpostorRole.IMPOSTOR) {
            require(wordIndex == null) { "Impostor role must never carry wordIndex" }
        } else {
            require(wordIndex != null && ImpostorWordDecks.wordAt(deckId, wordIndex) != null) {
                "Crew role requires valid wordIndex"
            }
        }
    }

    override fun toString(): String =
        "ImpostorPrivateRole(sessionId=$sessionId, round=$round, deckId=$deckId)"
}

data class HostDealSecret(
    val sessionId: String,
    val round: Int,
    val deckId: String,
    val wordIndex: Int,
    val impostorPubkeys: List<String>,
    val saltHex: String
) {
    init {
        require(ImpostorProtocol.SID32.matches(sessionId)) { "Invalid sessionId" }
        require(round >= 1) { "Invalid round" }
        require(ImpostorWordDecks.wordAt(deckId, wordIndex) != null) { "Invalid deckId/wordIndex" }
        require(impostorPubkeys.size in 1..2) { "Invalid impostor count" }
        require(impostorPubkeys.all { ImpostorProtocol.HEX64.matches(it) }) { "Invalid impostor pubkey" }
        require(impostorPubkeys.distinct().sorted() == impostorPubkeys) { "Impostors must be sorted distinct" }
        require(ImpostorProtocol.HEX64.matches(saltHex)) { "Invalid saltHex" }
    }

    override fun toString(): String =
        "HostDealSecret(sessionId=$sessionId, round=$round, deckId=$deckId, count=${impostorPubkeys.size})"
}

data class PreparedImpostorDeal(
    val commitEnvelope: GameEnvelope,
    val hostSecret: HostDealSecret,
    val hostRole: ImpostorPrivateRole,
    val peerRoleEnvelopes: Map<String, GameEnvelope>
)

object ImpostorProtocol {
    const val KIND_DEAL_COMMIT = "deal_commit"
    const val KIND_ROLE = "role"
    const val KIND_CLUE = "clue"
    const val KIND_VOTE = "vote"
    const val KIND_REVEAL = "reveal"
    const val KIND_NEXT_ROUND = "next_round"

    const val WINNER_CREW = "crew"
    const val WINNER_IMPOSTOR = "impostor"

    const val MAX_CLUE_CHARS = 48
    const val MAX_ROUND = 10_000
    const val MIN_PLAYERS = 4
    const val MAX_PLAYERS = 10
    const val TWO_IMPOSTOR_MIN_PLAYERS = 7

    private const val DEAL_DOMAIN = "kyrn-impostor-deal-v1\u0000"

    internal val HEX64 = Regex("^[0-9a-f]{64}$")
    internal val SID32 = Regex("^[0-9a-f]{32}$")
    internal val CONTROL_OR_FORMAT = Regex("[\\p{Cc}\\p{Cf}\\p{Zl}\\p{Zp}\\p{Cs}]")

    fun computeDealHashHex(
        sessionId: String,
        round: Int,
        deckId: String,
        wordIndex: Int,
        impostorCount: Int,
        sortedImpostorPubkeys: List<String>,
        saltBytes: ByteArray
    ): String {
        val digest = computeDealHashBytes(
            sessionId = sessionId,
            round = round,
            deckId = deckId,
            wordIndex = wordIndex,
            impostorCount = impostorCount,
            sortedImpostorPubkeys = sortedImpostorPubkeys,
            saltBytes = saltBytes
        )
        return bytesToHex(digest)
    }

    fun verifyDealHash(
        expectedDealHashHex: String,
        sessionId: String,
        round: Int,
        deckId: String,
        wordIndex: Int,
        impostorCount: Int,
        sortedImpostorPubkeys: List<String>,
        saltHex: String
    ): Boolean {
        if (!HEX64.matches(expectedDealHashHex) || !HEX64.matches(saltHex)) return false
        val expected = hexToBytes(expectedDealHashHex) ?: return false
        val saltBytes = hexToBytes(saltHex) ?: return false
        if (saltBytes.size != 32) return false
        val computed = try {
            computeDealHashBytes(
                sessionId = sessionId,
                round = round,
                deckId = deckId,
                wordIndex = wordIndex,
                impostorCount = impostorCount,
                sortedImpostorPubkeys = sortedImpostorPubkeys,
                saltBytes = saltBytes
            )
        } catch (_: Exception) {
            return false
        }
        return MessageDigest.isEqual(computed, expected)
    }

    private fun computeDealHashBytes(
        sessionId: String,
        round: Int,
        deckId: String,
        wordIndex: Int,
        impostorCount: Int,
        sortedImpostorPubkeys: List<String>,
        saltBytes: ByteArray
    ): ByteArray {
        val sidBytes = hexToBytes(sessionId)
            ?: throw IllegalArgumentException("Invalid sessionId hex")
        require(sidBytes.size == 16) { "sessionId must be 16 bytes" }
        require(round >= 1) { "round must be >= 1" }
        require(ImpostorWordDecks.wordAt(deckId, wordIndex) != null) { "Invalid deck/word" }
        require(impostorCount in 1..2 && sortedImpostorPubkeys.size == impostorCount) {
            "impostorCount mismatch"
        }
        require(sortedImpostorPubkeys.distinct().sorted() == sortedImpostorPubkeys) {
            "impostor pubkeys must be sorted distinct"
        }
        require(saltBytes.size == 32) { "salt must be 32 bytes" }

        val md = MessageDigest.getInstance("SHA-256")
        md.update(DEAL_DOMAIN.toByteArray(Charsets.UTF_8))
        md.update(sidBytes)
        md.update(ByteBuffer.allocate(8).putLong(round.toLong()).array())
        md.update(deckId.toByteArray(Charsets.UTF_8))
        md.update(byteArrayOf(0))
        md.update(ByteBuffer.allocate(4).putInt(wordIndex).array())
        md.update(ByteBuffer.allocate(4).putInt(impostorCount).array())
        for (pk in sortedImpostorPubkeys) {
            val pkBytes = hexToBytes(pk) ?: throw IllegalArgumentException("Invalid pubkey hex")
            require(pkBytes.size == 32) { "pubkey must be 32 bytes" }
            md.update(pkBytes)
        }
        md.update(saltBytes)
        return md.digest()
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

    internal fun parseStrictNonNegativeInt(raw: String?, max: Int = Int.MAX_VALUE): Int? {
        if (raw.isNullOrEmpty()) return null
        if (raw != "0" && (raw.startsWith("0") || !raw.all { it in '0'..'9' })) return null
        val v = raw.toLongOrNull() ?: return null
        return if (v in 0L..max.toLong()) v.toInt() else null
    }
}
