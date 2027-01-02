package app.kyrn.play.pool

object Pool8Rules {
    data class ShotOutcome(
        val nextState: PoolTableState,
        val simulation: Pool8Physics.SimulationResult,
        val foul: String?,
        val rejectedReason: String? = null
    )

    fun initialState(): PoolTableState {
        val base = PoolTableState(
            balls = Pool8Physics.initialRack(),
            shotNumber = 0,
            isBreakShot = true,
            ballInHand = true,
            ballInHandBehindHeadString = true,
            player0Group = null,
            player1Group = null,
            activePlayerIndex = Pool8Constants.PLAYER_0,
            winnerIndex = null,
            winReason = null,
            lastFoul = null,
            stateHash = ""
        )
        return base.copy(stateHash = Pool8Physics.computeStateHash(base))
    }

    fun applyShot(
        state: PoolTableState,
        shot: PoolShotVector,
        recordFrames: Boolean = false
    ): ShotOutcome {
        val emptySim = Pool8Physics.SimulationResult(
            finalBalls = state.balls,
            ticks = 0,
            firstHitBallId = null,
            pocketedInOrder = emptyList(),
            pocketedByPocket = emptyMap(),
            cushionHitAfterContact = false,
            frames = emptyList()
        )
        if (state.phase == PoolPhase.FINISHED) {
            return ShotOutcome(state, emptySim, foul = null, rejectedReason = "Game already finished")
        }
        if (!shot.isWithinBounds()) {
            return ShotOutcome(state, emptySim, foul = null, rejectedReason = "Shot vector out of bounds")
        }
        if (state.isOnEightBall(state.activePlayerIndex) && shot.calledPocket == null) {
            return ShotOutcome(state, emptySim, foul = null, rejectedReason = "Called pocket required on 8-ball")
        }
        if (shot.cueXFp != null && shot.cueYFp != null) {
            if (!state.ballInHand) {
                return ShotOutcome(state, emptySim, foul = null, rejectedReason = "Cue ball placement not allowed")
            }
            if (!Pool8Physics.isValidCuePlacement(state.balls, shot.cueXFp, shot.cueYFp, state.ballInHandBehindHeadString)) {
                return ShotOutcome(state, emptySim, foul = null, rejectedReason = "Invalid cue ball placement")
            }
        }

        val sim = Pool8Physics.simulateShot(state.balls, shot, recordFrames = recordFrames)
        val shooter = state.activePlayerIndex
        val opponent = if (shooter == Pool8Constants.PLAYER_0) Pool8Constants.PLAYER_1 else Pool8Constants.PLAYER_0
        val scratched = Pool8Constants.CUE_BALL_ID in sim.pocketedInOrder
        val eightBallPocketed = Pool8Constants.EIGHT_BALL_ID in sim.pocketedInOrder
        val pocketedObjects = sim.pocketedInOrder.filter { it in 1..7 || it in 9..15 }
        val mutableBalls = sim.finalBalls.toMutableList()

        for (i in mutableBalls.indices) {
            val b = mutableBalls[i]
            if (b.vxFp != 0L || b.vyFp != 0L) {
                mutableBalls[i] = b.copy(vxFp = 0L, vyFp = 0L)
            }
        }

        if (state.isBreakShot) {
            return resolveBreakShot(
                state = state,
                sim = sim,
                balls = mutableBalls,
                shooter = shooter,
                opponent = opponent,
                scratched = scratched,
                eightBallPocketed = eightBallPocketed,
                pocketedObjects = pocketedObjects
            )
        }

        return resolveRegularShot(
            state = state,
            shot = shot,
            sim = sim,
            balls = mutableBalls,
            shooter = shooter,
            opponent = opponent,
            scratched = scratched,
            eightBallPocketed = eightBallPocketed,
            pocketedObjects = pocketedObjects
        )
    }

    private fun resolveBreakShot(
        state: PoolTableState,
        sim: Pool8Physics.SimulationResult,
        balls: MutableList<PoolBall>,
        shooter: Int,
        opponent: Int,
        scratched: Boolean,
        eightBallPocketed: Boolean,
        pocketedObjects: List<Int>
    ): ShotOutcome {
        if (scratched && eightBallPocketed) {
            val finished = finalizeState(
                balls = balls,
                shotNumber = state.shotNumber + 1,
                isBreakShot = false,
                ballInHand = false,
                ballInHandBehindHeadString = false,
                player0Group = null,
                player1Group = null,
                activePlayerIndex = shooter,
                winnerIndex = opponent,
                winReason = PoolWinReason.SCRATCH_ON_BREAK_8BALL,
                lastFoul = PoolFoulReason.SCRATCH
            )
            return ShotOutcome(finished, sim, foul = PoolFoulReason.SCRATCH)
        }

        if (eightBallPocketed) {
            val (rx, ry) = Pool8Physics.findRespotSpot(balls, Pool8Constants.EIGHT_BALL_ID)
            val eight = balls[Pool8Constants.EIGHT_BALL_ID]
            balls[Pool8Constants.EIGHT_BALL_ID] = eight.copy(
                xFp = rx,
                yFp = ry,
                vxFp = 0L,
                vyFp = 0L,
                pocketed = false
            )
        }

        val foul = when {
            scratched -> PoolFoulReason.SCRATCH
            sim.firstHitBallId == null -> PoolFoulReason.NO_BALL_HIT
            !sim.cushionHitAfterContact && pocketedObjects.isEmpty() && !eightBallPocketed -> PoolFoulReason.NO_RAIL
            else -> null
        }

        if (scratched) {
            respotCueBall(balls, behindHeadString = true)
        }

        val keepTurn = foul == null && (pocketedObjects.isNotEmpty() || eightBallPocketed)
        val next = finalizeState(
            balls = balls,
            shotNumber = state.shotNumber + 1,
            isBreakShot = false,
            ballInHand = foul != null,
            ballInHandBehindHeadString = scratched,
            player0Group = null,
            player1Group = null,
            activePlayerIndex = if (keepTurn) shooter else opponent,
            winnerIndex = null,
            winReason = null,
            lastFoul = foul
        )
        return ShotOutcome(next, sim, foul = foul)
    }

    private fun resolveRegularShot(
        state: PoolTableState,
        shot: PoolShotVector,
        sim: Pool8Physics.SimulationResult,
        balls: MutableList<PoolBall>,
        shooter: Int,
        opponent: Int,
        scratched: Boolean,
        eightBallPocketed: Boolean,
        pocketedObjects: List<Int>
    ): ShotOutcome {
        val myGroup = state.groupFor(shooter)
        val myRemainingBefore = if (myGroup != null) state.remainingForGroup(myGroup) else -1
        val firstHit = sim.firstHitBallId

        val wrongFirstHit = when {
            firstHit == null -> false
            myGroup == null -> firstHit == Pool8Constants.EIGHT_BALL_ID
            myRemainingBefore > 0 -> !myGroup.containsBall(firstHit)
            else -> firstHit != Pool8Constants.EIGHT_BALL_ID
        }

        val noRailAfterContact = firstHit != null &&
            !sim.cushionHitAfterContact &&
            pocketedObjects.isEmpty() &&
            !eightBallPocketed

        val foul = when {
            scratched -> PoolFoulReason.SCRATCH
            firstHit == null -> PoolFoulReason.NO_BALL_HIT
            wrongFirstHit -> PoolFoulReason.WRONG_BALL_FIRST
            noRailAfterContact -> PoolFoulReason.NO_RAIL
            else -> null
        }

        if (eightBallPocketed) {
            val winReason: String
            val winner: Int
            when {
                myGroup == null || myRemainingBefore > 0 -> {
                    winner = opponent
                    winReason = PoolWinReason.EARLY_8BALL
                }
                scratched -> {
                    winner = opponent
                    winReason = PoolWinReason.SCRATCH_ON_8BALL
                }
                foul != null -> {
                    winner = opponent
                    winReason = PoolWinReason.FOUL_ON_8BALL
                }
                shot.calledPocket == null || sim.pocketedByPocket[Pool8Constants.EIGHT_BALL_ID] != shot.calledPocket -> {
                    winner = opponent
                    winReason = PoolWinReason.WRONG_POCKET_8BALL
                }
                else -> {
                    winner = shooter
                    winReason = PoolWinReason.POCKETED_8BALL
                }
            }
            val finished = finalizeState(
                balls = balls,
                shotNumber = state.shotNumber + 1,
                isBreakShot = false,
                ballInHand = false,
                ballInHandBehindHeadString = false,
                player0Group = state.player0Group,
                player1Group = state.player1Group,
                activePlayerIndex = shooter,
                winnerIndex = winner,
                winReason = winReason,
                lastFoul = foul
            )
            return ShotOutcome(finished, sim, foul = foul)
        }

        if (scratched) {
            respotCueBall(balls, behindHeadString = false)
        }

        var nextP0Group = state.player0Group
        var nextP1Group = state.player1Group
        var keepTurn = false

        if (foul == null) {
            if (myGroup == null && pocketedObjects.isNotEmpty()) {
                val claimed = BallGroup.forBall(pocketedObjects.first())
                if (claimed != null) {
                    if (shooter == Pool8Constants.PLAYER_0) {
                        nextP0Group = claimed
                        nextP1Group = claimed.opposite
                    } else {
                        nextP1Group = claimed
                        nextP0Group = claimed.opposite
                    }
                    keepTurn = true
                }
            } else if (myGroup != null) {
                keepTurn = pocketedObjects.any { myGroup.containsBall(it) }
            }
        }

        val next = finalizeState(
            balls = balls,
            shotNumber = state.shotNumber + 1,
            isBreakShot = false,
            ballInHand = foul != null,
            ballInHandBehindHeadString = false,
            player0Group = nextP0Group,
            player1Group = nextP1Group,
            activePlayerIndex = if (keepTurn) shooter else opponent,
            winnerIndex = null,
            winReason = null,
            lastFoul = foul
        )
        return ShotOutcome(next, sim, foul = foul)
    }

    private fun respotCueBall(balls: MutableList<PoolBall>, behindHeadString: Boolean) {
        val (rx, ry) = Pool8Physics.findSafeCueSpot(balls, behindHeadString)
        val cue = balls[Pool8Constants.CUE_BALL_ID]
        balls[Pool8Constants.CUE_BALL_ID] = cue.copy(
            xFp = rx,
            yFp = ry,
            vxFp = 0L,
            vyFp = 0L,
            pocketed = false
        )
    }

    private fun finalizeState(
        balls: List<PoolBall>,
        shotNumber: Int,
        isBreakShot: Boolean,
        ballInHand: Boolean,
        ballInHandBehindHeadString: Boolean,
        player0Group: BallGroup?,
        player1Group: BallGroup?,
        activePlayerIndex: Int,
        winnerIndex: Int?,
        winReason: String?,
        lastFoul: String?
    ): PoolTableState {
        val sorted = balls.sortedBy { it.id }
        val base = PoolTableState(
            balls = sorted,
            shotNumber = shotNumber,
            isBreakShot = isBreakShot,
            ballInHand = ballInHand,
            ballInHandBehindHeadString = ballInHandBehindHeadString,
            player0Group = player0Group,
            player1Group = player1Group,
            activePlayerIndex = activePlayerIndex,
            winnerIndex = winnerIndex,
            winReason = winReason,
            lastFoul = lastFoul,
            stateHash = ""
        )
        return base.copy(stateHash = Pool8Physics.computeStateHash(base))
    }
}
