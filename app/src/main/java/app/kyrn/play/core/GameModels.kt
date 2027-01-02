package app.kyrn.play.core

enum class GameKind(
    val wireId: String,
    val displayName: String,
    val minPlayers: Int,
    val maxPlayers: Int
) {
    IMPOSTOR("impostor", "Impostor", 4, 10),
    POOL_8("pool8", "8-Ball", 2, 2),
    WILD_8S("wild8s", "Wild 8s", 2, 6),
    LUDO("ludo", "Ludo", 2, 4);

    fun supportsTransport(transport: GameTransport): Boolean = when (this) {
        IMPOSTOR -> transport == GameTransport.NEARBY_BLE || transport == GameTransport.CIRCLE
        POOL_8 -> transport == GameTransport.NEARBY_BLE || transport == GameTransport.DIRECT_MESSAGE
        WILD_8S, LUDO -> true
    }

    companion object {
        fun fromWireId(id: String?): GameKind? {
            if (id.isNullOrEmpty()) return null
            return entries.firstOrNull { it.wireId == id }
        }

        fun fromStored(name: String?): GameKind? {
            if (name.isNullOrEmpty()) return null
            return entries.firstOrNull { it.name == name || it.wireId == name }
        }
    }
}

enum class GameOp(val wireId: String) {
    LOBBY("lobby"),
    JOIN("join"),
    START("start"),
    COMMIT("commit"),
    REVEAL("reveal"),
    MOVE("move"),
    RESIGN("resign");

    companion object {
        fun fromWireId(id: String?): GameOp? {
            if (id.isNullOrEmpty()) return null
            return entries.firstOrNull { it.wireId == id }
        }
    }
}

enum class GameTransport {
    NEARBY_BLE,
    DIRECT_MESSAGE,
    CIRCLE;

    companion object {
        fun fromStored(name: String?): GameTransport? {
            if (name.isNullOrEmpty()) return null
            return entries.firstOrNull { it.name == name }
        }
    }
}

enum class GameSessionStatus {
    LOBBY,
    ACTIVE,
    COMPLETED,
    ABANDONED;

    val isTerminal: Boolean
        get() = this == COMPLETED || this == ABANDONED

    companion object {
        fun fromStored(name: String?): GameSessionStatus? {
            if (name.isNullOrEmpty()) return null
            return entries.firstOrNull { it.name == name }
        }
    }
}

data class GameEnvelope(
    val version: Int = GameWireCodec.WIRE_VERSION,
    val game: GameKind,
    val sessionId: String,
    val seq: Long,
    val op: GameOp,
    val payload: Map<String, String> = emptyMap()
)

data class CommitRevealRound(
    val roundSeq: Long,
    val commitments: Map<String, String> = emptyMap(),
    val reveals: Map<String, String> = emptyMap()
)

data class GameSession(
    val sessionId: String,
    val ownerPubkey: String,
    val game: GameKind,
    val transport: GameTransport,
    val channelId: String? = null,
    val hostPubkey: String,
    val players: List<String>,
    val status: GameSessionStatus,
    val lastSeqByPlayer: Map<String, Long>,
    val turnIndex: Int = 0,
    val createdAtSec: Long,
    val updatedAtSec: Long,
    val commitRound: CommitRevealRound? = null,
    val stateJson: String? = null
)

sealed class MoveValidationResult {
    data class Accepted(
        val nextStateJson: String? = null,
        val nextTurnIndex: Int? = null,
        val completed: Boolean = false
    ) : MoveValidationResult()

    data class Rejected(
        val reason: String,
        val retryable: Boolean = false
    ) : MoveValidationResult()
}

data class ResignReconciliation(
    val nextStateJson: String? = null,
    val nextTurnIndex: Int? = null,
    val nextCommitRound: CommitRevealRound? = null,
    val overrideCommitRound: Boolean = false,
    val completed: Boolean = false
)

interface GameMoveValidator {
    fun validateMove(
        session: GameSession,
        senderPubkey: String,
        envelope: GameEnvelope
    ): MoveValidationResult

    fun onPlayerResigned(
        session: GameSession,
        resignedPubkey: String,
        remainingPlayers: List<String>,
        nextHostPubkey: String
    ): ResignReconciliation? = null

    fun canStartCommitRound(session: GameSession, roundSeq: Long): Boolean =
        session.commitRound != null || roundSeq == 0L
}
