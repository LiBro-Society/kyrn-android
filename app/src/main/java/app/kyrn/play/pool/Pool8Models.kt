package app.kyrn.play.pool

object Pool8Constants {
    const val FP = 10_000L

    const val TABLE_WIDTH = 2_000_000L
    const val TABLE_HEIGHT = 1_000_000L
    const val TABLE_CENTER_X = 1_000_000L
    const val TABLE_CENTER_Y = 500_000L
    const val HEAD_STRING_X = 500_000L
    const val FOOT_SPOT_X = 1_500_000L

    const val BALL_RADIUS = 28_000L
    const val BALL_DIAMETER = 56_000L
    const val POCKET_RADIUS = 62_000L
    const val POCKET_COUNT = 6

    const val FULL_ANGLE_FP = 3_600_000L
    const val MIN_POWER_FP = 500L
    const val MAX_POWER_FP = 10_000L
    const val MAX_SPIN_FP = 10_000L

    const val MAX_TICKS = 600
    const val SUBSTEPS_PER_TICK = 4

    const val STATE_HASH_HEX_LEN = 16
    const val BALL_COUNT = 16
    const val CUE_BALL_ID = 0
    const val EIGHT_BALL_ID = 8

    const val PLAYER_0 = 0
    const val PLAYER_1 = 1

    val POCKETS: List<PoolPocket> = listOf(
        PoolPocket(id = 0, xFp = 0L, yFp = 0L),
        PoolPocket(id = 1, xFp = TABLE_CENTER_X, yFp = 0L),
        PoolPocket(id = 2, xFp = TABLE_WIDTH, yFp = 0L),
        PoolPocket(id = 3, xFp = 0L, yFp = TABLE_HEIGHT),
        PoolPocket(id = 4, xFp = TABLE_CENTER_X, yFp = TABLE_HEIGHT),
        PoolPocket(id = 5, xFp = TABLE_WIDTH, yFp = TABLE_HEIGHT)
    )

    val ALLOWED_FOULS: Set<String> = setOf(
        PoolFoulReason.SCRATCH,
        PoolFoulReason.NO_BALL_HIT,
        PoolFoulReason.WRONG_BALL_FIRST,
        PoolFoulReason.NO_RAIL
    )

    val ALLOWED_WIN_REASONS: Set<String> = setOf(
        PoolWinReason.POCKETED_8BALL,
        PoolWinReason.EARLY_8BALL,
        PoolWinReason.SCRATCH_ON_8BALL,
        PoolWinReason.FOUL_ON_8BALL,
        PoolWinReason.WRONG_POCKET_8BALL,
        PoolWinReason.SCRATCH_ON_BREAK_8BALL
    )
}

object PoolFoulReason {
    const val SCRATCH = "scratch"
    const val NO_BALL_HIT = "no_ball_hit"
    const val WRONG_BALL_FIRST = "wrong_ball_first"
    const val NO_RAIL = "no_rail"
}

object PoolWinReason {
    const val POCKETED_8BALL = "pocketed_8ball"
    const val EARLY_8BALL = "early_8ball"
    const val SCRATCH_ON_8BALL = "scratch_on_8ball"
    const val FOUL_ON_8BALL = "foul_on_8ball"
    const val WRONG_POCKET_8BALL = "wrong_pocket_8ball"
    const val SCRATCH_ON_BREAK_8BALL = "scratch_on_break_8ball"
}

data class PoolPocket(
    val id: Int,
    val xFp: Long,
    val yFp: Long
)

enum class BallGroup(val wireId: String) {
    SOLIDS("solids"),
    STRIPES("stripes");

    val opposite: BallGroup
        get() = if (this == SOLIDS) STRIPES else SOLIDS

    fun containsBall(ballId: Int): Boolean = when (this) {
        SOLIDS -> ballId in 1..7
        STRIPES -> ballId in 9..15
    }

    companion object {
        fun fromWireId(raw: String?): BallGroup? = when (raw) {
            SOLIDS.wireId -> SOLIDS
            STRIPES.wireId -> STRIPES
            else -> null
        }

        fun forBall(ballId: Int): BallGroup? = when (ballId) {
            in 1..7 -> SOLIDS
            in 9..15 -> STRIPES
            else -> null
        }
    }
}

enum class PoolPhase {
    PLAYING,
    FINISHED
}

data class PoolBall(
    val id: Int,
    val xFp: Long,
    val yFp: Long,
    val vxFp: Long = 0L,
    val vyFp: Long = 0L,
    val pocketed: Boolean = false
)

data class PoolShotVector(
    val angleFp: Long,
    val powerFp: Long,
    val spinXFp: Long = 0L,
    val spinYFp: Long = 0L,
    val cueXFp: Long? = null,
    val cueYFp: Long? = null,
    val calledPocket: Int? = null
) {
    fun isWithinBounds(): Boolean {
        if (angleFp !in 0L until Pool8Constants.FULL_ANGLE_FP) return false
        if (powerFp !in Pool8Constants.MIN_POWER_FP..Pool8Constants.MAX_POWER_FP) return false
        if (spinXFp !in -Pool8Constants.MAX_SPIN_FP..Pool8Constants.MAX_SPIN_FP) return false
        if (spinYFp !in -Pool8Constants.MAX_SPIN_FP..Pool8Constants.MAX_SPIN_FP) return false
        if ((cueXFp == null) != (cueYFp == null)) return false
        if (cueXFp != null && cueXFp !in 0L..Pool8Constants.TABLE_WIDTH) return false
        if (cueYFp != null && cueYFp !in 0L..Pool8Constants.TABLE_HEIGHT) return false
        if (calledPocket != null && calledPocket !in 0 until Pool8Constants.POCKET_COUNT) return false
        return true
    }
}

data class PoolTableState(
    val balls: List<PoolBall>,
    val shotNumber: Int,
    val isBreakShot: Boolean,
    val ballInHand: Boolean,
    val ballInHandBehindHeadString: Boolean,
    val player0Group: BallGroup?,
    val player1Group: BallGroup?,
    val activePlayerIndex: Int,
    val winnerIndex: Int?,
    val winReason: String?,
    val lastFoul: String?,
    val stateHash: String
) {
    val phase: PoolPhase
        get() = if (winnerIndex != null) PoolPhase.FINISHED else PoolPhase.PLAYING

    fun groupFor(playerIndex: Int): BallGroup? =
        if (playerIndex == Pool8Constants.PLAYER_0) player0Group else player1Group

    fun remainingForGroup(group: BallGroup): Int =
        balls.count { !it.pocketed && group.containsBall(it.id) }

    fun isOnEightBall(playerIndex: Int): Boolean {
        val group = groupFor(playerIndex) ?: return false
        return remainingForGroup(group) == 0
    }

    fun cueBall(): PoolBall = balls[Pool8Constants.CUE_BALL_ID]
}
