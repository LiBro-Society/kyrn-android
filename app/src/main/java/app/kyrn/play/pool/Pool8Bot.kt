package app.kyrn.play.pool

import java.math.BigInteger

object Pool8Bot {
    private const val D = Pool8Constants.BALL_DIAMETER
    private const val CLEARANCE_R = Pool8Constants.BALL_DIAMETER
    private const val CLEARANCE_SQ = CLEARANCE_R * CLEARANCE_R
    private const val FP = Pool8Constants.FP

    fun chooseShot(
        state: PoolTableState,
        seed: Long = state.shotNumber.toLong() * 31L + 0x8BA11L
    ): PoolShotVector {
        val jitter = ((mix64(seed) and 0x7FFL) - 1024L)

        if (state.isBreakShot) {
            val cuePos = if (state.ballInHand) {
                Pool8Physics.findSafeCueSpot(state.balls, state.ballInHandBehindHeadString)
            } else {
                state.cueBall().xFp to state.cueBall().yFp
            }
            val targetAngle = Pool8Physics.atan2Fp(
                Pool8Constants.TABLE_CENTER_Y - cuePos.second,
                Pool8Constants.FOOT_SPOT_X - cuePos.first
            )
            return PoolShotVector(
                angleFp = Pool8Physics.normalizeAngleFp(targetAngle + jitter),
                powerFp = Pool8Constants.MAX_POWER_FP,
                cueXFp = if (state.ballInHand) cuePos.first else null,
                cueYFp = if (state.ballInHand) cuePos.second else null
            )
        }

        val cuePos = if (state.ballInHand) {
            findBestBallInHandSpot(state)
        } else {
            state.cueBall().xFp to state.cueBall().yFp
        }
        val placeX = if (state.ballInHand) cuePos.first else null
        val placeY = if (state.ballInHand) cuePos.second else null

        val targets = legalTargets(state)
        if (targets.isEmpty()) {
            return PoolShotVector(
                angleFp = Pool8Physics.normalizeAngleFp(jitter),
                powerFp = 5_000L,
                cueXFp = placeX,
                cueYFp = placeY
            )
        }

        val onEight = targets.size == 1 && targets[0].id == Pool8Constants.EIGHT_BALL_ID
        var bestScore = Long.MIN_VALUE
        var bestShot: PoolShotVector? = null

        for (target in targets) {
            for (pocket in Pool8Constants.POCKETS) {
                val tpDx = pocket.xFp - target.xFp
                val tpDy = pocket.yFp - target.yFp
                val tpDistSq = Pool8Physics.distSqSafe(target.xFp, target.yFp, pocket.xFp, pocket.yFp)
                val tpDist = Pool8Physics.isqrt(tpDistSq)
                if (tpDist <= D) continue

                val ghostX = target.xFp - (tpDx * D) / tpDist
                val ghostY = target.yFp - (tpDy * D) / tpDist
                if (ghostX !in Pool8Constants.BALL_RADIUS..(Pool8Constants.TABLE_WIDTH - Pool8Constants.BALL_RADIUS)) continue
                if (ghostY !in Pool8Constants.BALL_RADIUS..(Pool8Constants.TABLE_HEIGHT - Pool8Constants.BALL_RADIUS)) continue

                val cgDx = ghostX - cuePos.first
                val cgDy = ghostY - cuePos.second
                val cgDistSq = Pool8Physics.distSqSafe(cuePos.first, cuePos.second, ghostX, ghostY)
                val cgDist = Pool8Physics.isqrt(cgDistSq)
                if (cgDist <= Pool8Constants.BALL_RADIUS) continue

                val dot = (cgDx * tpDx + cgDy * tpDy) / maxOf(1L, cgDist)
                val cosCutFp = (dot * FP) / maxOf(1L, tpDist)
                if (cosCutFp < 3_500L) continue

                val cueBlocked = countBlockers(state.balls, cuePos.first, cuePos.second, ghostX, ghostY, ignoreId = target.id)
                val objBlocked = countBlockers(state.balls, target.xFp, target.yFp, pocket.xFp, pocket.yFp, ignoreId = target.id)
                val totalDist = cgDist + tpDist

                val score = cosCutFp * 4L - totalDist / 1_000L - cueBlocked * 25_000L - objBlocked * 35_000L
                if (score > bestScore) {
                    bestScore = score
                    val aimAngle = Pool8Physics.atan2Fp(cgDy, cgDx)
                    val power = (3_800L + (totalDist * 4_500L) / 2_000_000L)
                        .coerceIn(3_800L, 9_200L)
                    bestShot = PoolShotVector(
                        angleFp = Pool8Physics.normalizeAngleFp(aimAngle + (jitter / 2L)),
                        powerFp = power,
                        cueXFp = placeX,
                        cueYFp = placeY,
                        calledPocket = if (onEight) pocket.id else null
                    )
                }
            }
        }

        if (bestShot != null) return bestShot

        val nearest = targets.minByOrNull { Pool8Physics.distSqSafe(cuePos.first, cuePos.second, it.xFp, it.yFp) }
            ?: targets.first()
        val fallbackAngle = Pool8Physics.atan2Fp(nearest.yFp - cuePos.second, nearest.xFp - cuePos.first)
        return PoolShotVector(
            angleFp = Pool8Physics.normalizeAngleFp(fallbackAngle),
            powerFp = 5_500L,
            cueXFp = placeX,
            cueYFp = placeY,
            calledPocket = if (onEight) 0 else null
        )
    }

    private fun legalTargets(state: PoolTableState): List<PoolBall> {
        val group = state.groupFor(state.activePlayerIndex)
        return when {
            group == null -> state.balls.filter { !it.pocketed && it.id in 1..15 && it.id != Pool8Constants.EIGHT_BALL_ID }
            state.remainingForGroup(group) > 0 -> state.balls.filter { !it.pocketed && group.containsBall(it.id) }
            else -> state.balls.filter { !it.pocketed && it.id == Pool8Constants.EIGHT_BALL_ID }
        }
    }

    private fun findBestBallInHandSpot(state: PoolTableState): Pair<Long, Long> {
        val targets = legalTargets(state)
        for (target in targets) {
            for (pocket in Pool8Constants.POCKETS) {
                val tpDx = pocket.xFp - target.xFp
                val tpDy = pocket.yFp - target.yFp
                val tpDist = Pool8Physics.isqrt(Pool8Physics.distSqSafe(target.xFp, target.yFp, pocket.xFp, pocket.yFp))
                if (tpDist <= D) continue
                val standBack = D * 4L
                val candX = target.xFp - (tpDx * standBack) / tpDist
                val candY = target.yFp - (tpDy * standBack) / tpDist
                if (Pool8Physics.isValidCuePlacement(state.balls, candX, candY, state.ballInHandBehindHeadString)) {
                    if (countBlockers(state.balls, candX, candY, target.xFp, target.yFp, ignoreId = target.id) == 0 &&
                        countBlockers(state.balls, target.xFp, target.yFp, pocket.xFp, pocket.yFp, ignoreId = target.id) == 0
                    ) {
                        return candX to candY
                    }
                }
            }
        }
        return Pool8Physics.findSafeCueSpot(state.balls, state.ballInHandBehindHeadString)
    }

    private fun countBlockers(
        balls: List<PoolBall>,
        ax: Long,
        ay: Long,
        bx: Long,
        by: Long,
        ignoreId: Int
    ): Int {
        val abx = bx - ax
        val aby = by - ay
        val abLenSq = abx * abx + aby * aby
        if (abLenSq == 0L) return 0
        var count = 0
        for (b in balls) {
            if (b.pocketed || b.id == Pool8Constants.CUE_BALL_ID || b.id == ignoreId) continue
            val apx = b.xFp - ax
            val apy = b.yFp - ay
            val projNum = apx * abx + apy * aby
            if (projNum <= 0L || projNum >= abLenSq) continue
            val bigAbLenSq = BigInteger.valueOf(abLenSq)
            val bigProj = BigInteger.valueOf(projNum)
            val closestX = ax + BigInteger.valueOf(abx).multiply(bigProj).divide(bigAbLenSq).toLong()
            val closestY = ay + BigInteger.valueOf(aby).multiply(bigProj).divide(bigAbLenSq).toLong()
            if (Pool8Physics.distSqSafe(b.xFp, b.yFp, closestX, closestY) < CLEARANCE_SQ) {
                count++
            }
        }
        return count
    }

    private fun mix64(input: Long): Long {
        var z = input + -0x61c8864680b583ebL
        z = (z xor (z ushr 30)) * -0x40a7b892e31b1a47L
        z = (z xor (z ushr 27)) * -0x6b2fb644ecceee15L
        return z xor (z ushr 31)
    }
}
