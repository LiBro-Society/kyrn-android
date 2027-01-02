package app.kyrn.play.pool

import java.math.BigInteger
import java.security.MessageDigest

object Pool8Physics {
    private const val FP = Pool8Constants.FP
    private const val MICRO_FP = 1_000_000L
    private const val DEG_FP = 10_000L
    private const val RIGHT_ANGLE_FP = 900_000L
    private const val STRAIGHT_ANGLE_FP = 1_800_000L
    private const val REFLEX_ANGLE_FP = 2_700_000L
    private const val FULL_ANGLE_FP = Pool8Constants.FULL_ANGLE_FP

    private const val R = Pool8Constants.BALL_RADIUS
    private const val D = Pool8Constants.BALL_DIAMETER
    private const val D_SQ = D * D
    private const val POCKET_R = Pool8Constants.POCKET_RADIUS
    private const val POCKET_R_SQ = POCKET_R * POCKET_R
    private const val MIN_X = R
    private const val MAX_X = Pool8Constants.TABLE_WIDTH - R
    private const val MIN_Y = R
    private const val MAX_Y = Pool8Constants.TABLE_HEIGHT - R

    private const val MIN_LAUNCH_SPEED = 2_000L
    private const val MAX_LAUNCH_SPEED = 14_000L
    private const val MAX_CLAMP_SPEED = 18_000L
    private const val ROLL_DECEL_PER_SUBSTEP = 25L
    private const val STOP_SPEED_THRESHOLD = 20L
    private const val RESTITUTION_NUM = 95L
    private const val RESTITUTION_DEN = 100L
    private const val RAIL_RESTITUTION_NUM = 84L
    private const val RAIL_RESTITUTION_DEN = 100L
    private const val CUE_SEPARATION_PAD = 2L
    private const val RACK_SPACING = 56_400L

    private val SIN_Q1 = longArrayOf(
        0L, 17452L, 34899L, 52336L, 69756L, 87156L, 104528L, 121869L, 139173L, 156434L,
        173648L, 190809L, 207912L, 224951L, 241922L, 258819L, 275637L, 292372L, 309017L, 325568L,
        342020L, 358368L, 374607L, 390731L, 406737L, 422618L, 438371L, 453990L, 469472L, 484810L,
        500000L, 515038L, 529919L, 544639L, 559193L, 573576L, 587785L, 601815L, 615661L, 629320L,
        642788L, 656059L, 669131L, 681998L, 694658L, 707107L, 719340L, 731354L, 743145L, 754710L,
        766044L, 777146L, 788011L, 798636L, 809017L, 819152L, 829038L, 838671L, 848048L, 857167L,
        866025L, 874620L, 882948L, 891007L, 898794L, 906308L, 913545L, 920505L, 927184L, 933580L,
        939693L, 945519L, 951057L, 956305L, 961262L, 965926L, 970296L, 974370L, 978148L, 981627L,
        984808L, 987688L, 990268L, 992546L, 994522L, 996195L, 997564L, 998630L, 999391L, 999848L,
        1000000L
    )

    data class SimulationResult(
        val finalBalls: List<PoolBall>,
        val ticks: Int,
        val firstHitBallId: Int?,
        val pocketedInOrder: List<Int>,
        val pocketedByPocket: Map<Int, Int>,
        val cushionHitAfterContact: Boolean,
        val frames: List<LongArray>
    )

    fun isqrt(value: Long): Long {
        if (value <= 0L) return 0L
        if (value == 1L) return 1L
        var lo = 1L
        var hi = minOf(value, 3_037_000_499L)
        var ans = 1L
        while (lo <= hi) {
            val mid = lo + ((hi - lo) ushr 1)
            val q = value / mid
            if (mid <= q) {
                ans = mid
                lo = mid + 1L
            } else {
                hi = mid - 1L
            }
        }
        return ans
    }

    fun normalizeAngleFp(angleFp: Long): Long {
        val mod = angleFp % FULL_ANGLE_FP
        return if (mod < 0L) mod + FULL_ANGLE_FP else mod
    }

    private fun sinMicro(angleFp: Long): Long {
        val a = normalizeAngleFp(angleFp)
        return when {
            a <= RIGHT_ANGLE_FP -> sinQ1Micro(a)
            a <= STRAIGHT_ANGLE_FP -> sinQ1Micro(STRAIGHT_ANGLE_FP - a)
            a <= REFLEX_ANGLE_FP -> -sinQ1Micro(a - STRAIGHT_ANGLE_FP)
            else -> -sinQ1Micro(FULL_ANGLE_FP - a)
        }
    }

    private fun cosMicro(angleFp: Long): Long = sinMicro(angleFp + RIGHT_ANGLE_FP)

    private fun sinQ1Micro(angleFp: Long): Long {
        if (angleFp <= 0L) return 0L
        if (angleFp >= RIGHT_ANGLE_FP) return MICRO_FP
        val idx = (angleFp / DEG_FP).toInt()
        val frac = angleFp % DEG_FP
        val v0 = SIN_Q1[idx]
        val v1 = SIN_Q1[idx + 1]
        return v0 + ((v1 - v0) * frac) / DEG_FP
    }

    fun sinFp(angleFp: Long): Long = roundDiv(sinMicro(angleFp), 100L)

    fun cosFp(angleFp: Long): Long = roundDiv(cosMicro(angleFp), 100L)

    fun atan2Fp(dyFp: Long, dxFp: Long): Long {
        if (dxFp == 0L && dyFp == 0L) return 0L
        if (dxFp == 0L) return if (dyFp > 0L) RIGHT_ANGLE_FP else REFLEX_ANGLE_FP
        if (dyFp == 0L) return if (dxFp > 0L) 0L else STRAIGHT_ANGLE_FP

        val absX = if (dxFp == Long.MIN_VALUE) BigInteger.valueOf(dxFp).abs() else BigInteger.valueOf(if (dxFp < 0L) -dxFp else dxFp)
        val absY = if (dyFp == Long.MIN_VALUE) BigInteger.valueOf(dyFp).abs() else BigInteger.valueOf(if (dyFp < 0L) -dyFp else dyFp)
        val mag = sqrtBigInteger(absX.multiply(absX).add(absY.multiply(absY)))
        val targetSin = if (mag.signum() == 0) 0L else absY.multiply(BigInteger.valueOf(MICRO_FP)).divide(mag).toLong()

        var lo = 0L
        var hi = RIGHT_ANGLE_FP
        while (lo < hi) {
            val mid = lo + ((hi - lo) ushr 1)
            if (sinQ1Micro(mid) < targetSin) {
                lo = mid + 1L
            } else {
                hi = mid
            }
        }
        val q1 = lo
        return when {
            dxFp > 0L && dyFp > 0L -> q1
            dxFp < 0L && dyFp > 0L -> STRAIGHT_ANGLE_FP - q1
            dxFp < 0L && dyFp < 0L -> STRAIGHT_ANGLE_FP + q1
            else -> normalizeAngleFp(FULL_ANGLE_FP - q1)
        }
    }

    fun initialRack(): List<PoolBall> {
        val halfStep = RACK_SPACING / 2L
        val rowDx = isqrt(RACK_SPACING * RACK_SPACING - halfStep * halfStep)
        val rows = listOf(
            intArrayOf(1),
            intArrayOf(9, 2),
            intArrayOf(3, 8, 10),
            intArrayOf(11, 4, 12, 5),
            intArrayOf(6, 13, 14, 7, 15)
        )
        val balls = ArrayList<PoolBall>(Pool8Constants.BALL_COUNT)
        balls.add(
            PoolBall(
                id = Pool8Constants.CUE_BALL_ID,
                xFp = Pool8Constants.HEAD_STRING_X,
                yFp = Pool8Constants.TABLE_CENTER_Y
            )
        )
        for (r in rows.indices) {
            val row = rows[r]
            val x = Pool8Constants.FOOT_SPOT_X + r * rowDx
            for (c in row.indices) {
                val y = Pool8Constants.TABLE_CENTER_Y + (2L * c - r) * halfStep
                balls.add(PoolBall(id = row[c], xFp = x, yFp = y))
            }
        }
        return balls.sortedBy { it.id }
    }

    fun isValidCuePlacement(
        balls: List<PoolBall>,
        xFp: Long,
        yFp: Long,
        behindHeadString: Boolean
    ): Boolean {
        val maxCueX = if (behindHeadString) Pool8Constants.HEAD_STRING_X else MAX_X
        if (xFp !in MIN_X..maxCueX) return false
        if (yFp !in MIN_Y..MAX_Y) return false
        for (pocket in Pool8Constants.POCKETS) {
            if (distSqSafe(xFp, yFp, pocket.xFp, pocket.yFp) <= POCKET_R_SQ) return false
        }
        for (ball in balls) {
            if (ball.id == Pool8Constants.CUE_BALL_ID || ball.pocketed) continue
            if (distSqSafe(xFp, yFp, ball.xFp, ball.yFp) < D_SQ) return false
        }
        return true
    }

    fun findSafeCueSpot(balls: List<PoolBall>, behindHeadString: Boolean): Pair<Long, Long> {
        val preferredX = Pool8Constants.HEAD_STRING_X
        val preferredY = Pool8Constants.TABLE_CENTER_Y
        if (isValidCuePlacement(balls, preferredX, preferredY, behindHeadString)) {
            return preferredX to preferredY
        }
        val maxCueX = if (behindHeadString) Pool8Constants.HEAD_STRING_X else MAX_X
        val step = 20_000L
        var x = preferredX
        while (x >= MIN_X) {
            var offset = 0L
            while (offset <= Pool8Constants.TABLE_HEIGHT / 2L) {
                val yUp = preferredY - offset
                if (yUp >= MIN_Y && isValidCuePlacement(balls, x, yUp, behindHeadString)) {
                    return x to yUp
                }
                if (offset > 0L) {
                    val yDown = preferredY + offset
                    if (yDown <= MAX_Y && isValidCuePlacement(balls, x, yDown, behindHeadString)) {
                        return x to yDown
                    }
                }
                offset += step
            }
            x -= step
        }
        if (!behindHeadString) {
            x = preferredX + step
            while (x <= maxCueX) {
                var offset = 0L
                while (offset <= Pool8Constants.TABLE_HEIGHT / 2L) {
                    val yUp = preferredY - offset
                    if (yUp >= MIN_Y && isValidCuePlacement(balls, x, yUp, behindHeadString = false)) {
                        return x to yUp
                    }
                    if (offset > 0L) {
                        val yDown = preferredY + offset
                        if (yDown <= MAX_Y && isValidCuePlacement(balls, x, yDown, behindHeadString = false)) {
                            return x to yDown
                        }
                    }
                    offset += step
                }
                x += step
            }
        }
        return preferredX to preferredY
    }

    fun findRespotSpot(balls: List<PoolBall>, ballIdToIgnore: Int): Pair<Long, Long> {
        val baseX = Pool8Constants.FOOT_SPOT_X
        val baseY = Pool8Constants.TABLE_CENTER_Y
        if (isSpotClear(balls, ballIdToIgnore, baseX, baseY)) return baseX to baseY
        val step = 10_000L
        var x = baseX + step
        while (x <= MAX_X) {
            if (isSpotClear(balls, ballIdToIgnore, x, baseY)) return x to baseY
            x += step
        }
        x = baseX - step
        while (x >= MIN_X) {
            if (isSpotClear(balls, ballIdToIgnore, x, baseY)) return x to baseY
            x -= step
        }
        var offset = step
        while (offset <= Pool8Constants.TABLE_HEIGHT / 2L) {
            if (baseY - offset >= MIN_Y && isSpotClear(balls, ballIdToIgnore, baseX, baseY - offset)) {
                return baseX to (baseY - offset)
            }
            if (baseY + offset <= MAX_Y && isSpotClear(balls, ballIdToIgnore, baseX, baseY + offset)) {
                return baseX to (baseY + offset)
            }
            offset += step
        }
        return baseX to baseY
    }

    private fun isSpotClear(balls: List<PoolBall>, ignoreId: Int, xFp: Long, yFp: Long): Boolean {
        if (xFp !in MIN_X..MAX_X || yFp !in MIN_Y..MAX_Y) return false
        for (pocket in Pool8Constants.POCKETS) {
            if (distSqSafe(xFp, yFp, pocket.xFp, pocket.yFp) <= POCKET_R_SQ) return false
        }
        for (ball in balls) {
            if (ball.id == ignoreId || ball.pocketed) continue
            if (distSqSafe(xFp, yFp, ball.xFp, ball.yFp) < D_SQ) return false
        }
        return true
    }

    fun simulateShot(
        balls: List<PoolBall>,
        shot: PoolShotVector,
        recordFrames: Boolean = false
    ): SimulationResult {
        require(balls.size == Pool8Constants.BALL_COUNT) { "Expected 16 balls" }
        require(shot.isWithinBounds()) { "Shot vector out of bounds" }

        val xs = LongArray(Pool8Constants.BALL_COUNT)
        val ys = LongArray(Pool8Constants.BALL_COUNT)
        val vxs = LongArray(Pool8Constants.BALL_COUNT)
        val vys = LongArray(Pool8Constants.BALL_COUNT)
        val pocketed = BooleanArray(Pool8Constants.BALL_COUNT)

        for (b in balls) {
            val id = b.id
            require(id in 0 until Pool8Constants.BALL_COUNT) { "Invalid ball id" }
            xs[id] = b.xFp.coerceIn(MIN_X, MAX_X)
            ys[id] = b.yFp.coerceIn(MIN_Y, MAX_Y)
            vxs[id] = 0L
            vys[id] = 0L
            pocketed[id] = b.pocketed
        }

        if (shot.cueXFp != null && shot.cueYFp != null) {
            xs[Pool8Constants.CUE_BALL_ID] = shot.cueXFp
            ys[Pool8Constants.CUE_BALL_ID] = shot.cueYFp
            pocketed[Pool8Constants.CUE_BALL_ID] = false
        }

        val speed = launchSpeedForPower(shot.powerFp)
        val dirCosMicro = cosMicro(shot.angleFp)
        val dirSinMicro = sinMicro(shot.angleFp)
        val cueId = Pool8Constants.CUE_BALL_ID
        vxs[cueId] = clampSpeed((speed * dirCosMicro) / MICRO_FP)
        vys[cueId] = clampSpeed((speed * dirSinMicro) / MICRO_FP)

        var pendingFollowDraw = shot.spinYFp
        var cueSideSpin = shot.spinXFp
        var followDrawApplied = false

        var firstHitBallId: Int? = null
        val pocketedInOrder = ArrayList<Int>(Pool8Constants.BALL_COUNT)
        val pocketedByPocket = LinkedHashMap<Int, Int>()
        var cushionHitAfterContact = false

        val frames = if (recordFrames) ArrayList<LongArray>(Pool8Constants.MAX_TICKS) else null
        frames?.add(snapshotFrame(xs, ys, pocketed))

        var ticks = 0
        while (ticks < Pool8Constants.MAX_TICKS) {
            var anyMovingInTick = false
            for (sub in 0 until Pool8Constants.SUBSTEPS_PER_TICK) {
                for (i in 0 until Pool8Constants.BALL_COUNT) {
                    if (pocketed[i]) continue
                    if (vxs[i] != 0L || vys[i] != 0L) {
                        xs[i] += vxs[i]
                        ys[i] += vys[i]
                    }
                }

                for (i in 0 until Pool8Constants.BALL_COUNT) {
                    if (pocketed[i]) continue
                    val pId = findCapturingPocket(xs[i], ys[i])
                    if (pId >= 0) {
                        pocketed[i] = true
                        vxs[i] = 0L
                        vys[i] = 0L
                        pocketedInOrder.add(i)
                        pocketedByPocket[i] = pId
                    }
                }

                for (i in 0 until Pool8Constants.BALL_COUNT) {
                    if (pocketed[i]) continue
                    for (j in i + 1 until Pool8Constants.BALL_COUNT) {
                        if (pocketed[j]) continue
                        val dx = xs[j] - xs[i]
                        val dy = ys[j] - ys[i]
                        val distSq = dx * dx + dy * dy
                        if (distSq >= D_SQ) continue

                        val dist = isqrt(distSq)
                        val nxFp: Long
                        val nyFp: Long
                        if (dist == 0L) {
                            nxFp = FP
                            nyFp = 0L
                        } else {
                            nxFp = (dx * FP) / dist
                            nyFp = (dy * FP) / dist
                        }

                        val overlap = D - dist + CUE_SEPARATION_PAD
                        val push = (overlap + 1L) / 2L
                        val px = (nxFp * push) / FP
                        val py = (nyFp * push) / FP
                        xs[i] = (xs[i] - px).coerceIn(0L, Pool8Constants.TABLE_WIDTH)
                        ys[i] = (ys[i] - py).coerceIn(0L, Pool8Constants.TABLE_HEIGHT)
                        xs[j] = (xs[j] + px).coerceIn(0L, Pool8Constants.TABLE_WIDTH)
                        ys[j] = (ys[j] + py).coerceIn(0L, Pool8Constants.TABLE_HEIGHT)

                        if (firstHitBallId == null) {
                            if (i == cueId) firstHitBallId = j
                            else if (j == cueId) firstHitBallId = i
                        }

                        val rvx = vxs[i] - vxs[j]
                        val rvy = vys[i] - vys[j]
                        val vn = (rvx * nxFp + rvy * nyFp) / FP
                        if (vn <= 0L) continue

                        val preCueVx = vxs[cueId]
                        val preCueVy = vys[cueId]

                        val impulse = (vn * RESTITUTION_NUM) / RESTITUTION_DEN
                        val ix = (impulse * nxFp) / FP
                        val iy = (impulse * nyFp) / FP
                        vxs[i] = clampSpeed(vxs[i] - ix)
                        vys[i] = clampSpeed(vys[i] - iy)
                        vxs[j] = clampSpeed(vxs[j] + ix)
                        vys[j] = clampSpeed(vys[j] + iy)

                        if (!followDrawApplied && (i == cueId || j == cueId) && pendingFollowDraw != 0L) {
                            followDrawApplied = true
                            val impactSpeed = isqrt(preCueVx * preCueVx + preCueVy * preCueVy)
                            if (impactSpeed > 0L) {
                                val followScale = (impactSpeed * pendingFollowDraw) / (Pool8Constants.MAX_SPIN_FP * 2L)
                                val fx = (followScale * preCueVx) / impactSpeed
                                val fy = (followScale * preCueVy) / impactSpeed
                                vxs[cueId] = clampSpeed(vxs[cueId] + fx)
                                vys[cueId] = clampSpeed(vys[cueId] + fy)
                            }
                            pendingFollowDraw = 0L
                        }
                    }
                }

                for (i in 0 until Pool8Constants.BALL_COUNT) {
                    if (pocketed[i]) continue
                    val pId = findCapturingPocket(xs[i], ys[i])
                    if (pId >= 0) {
                        pocketed[i] = true
                        vxs[i] = 0L
                        vys[i] = 0L
                        pocketedInOrder.add(i)
                        pocketedByPocket[i] = pId
                    }
                }

                for (i in 0 until Pool8Constants.BALL_COUNT) {
                    if (pocketed[i]) continue
                    var bounced = false
                    if (xs[i] < MIN_X) {
                        xs[i] = MIN_X
                        if (vxs[i] < 0L) {
                            vxs[i] = clampSpeed((-vxs[i] * RAIL_RESTITUTION_NUM) / RAIL_RESTITUTION_DEN)
                            if (i == cueId && cueSideSpin != 0L) {
                                val eng = (absLong(vxs[i]) * cueSideSpin) / (Pool8Constants.MAX_SPIN_FP * 3L)
                                vys[i] = clampSpeed(vys[i] - eng)
                                cueSideSpin = cueSideSpin / 2L
                            }
                            bounced = true
                        }
                    } else if (xs[i] > MAX_X) {
                        xs[i] = MAX_X
                        if (vxs[i] > 0L) {
                            vxs[i] = clampSpeed((-vxs[i] * RAIL_RESTITUTION_NUM) / RAIL_RESTITUTION_DEN)
                            if (i == cueId && cueSideSpin != 0L) {
                                val eng = (absLong(vxs[i]) * cueSideSpin) / (Pool8Constants.MAX_SPIN_FP * 3L)
                                vys[i] = clampSpeed(vys[i] + eng)
                                cueSideSpin = cueSideSpin / 2L
                            }
                            bounced = true
                        }
                    }

                    if (ys[i] < MIN_Y) {
                        ys[i] = MIN_Y
                        if (vys[i] < 0L) {
                            vys[i] = clampSpeed((-vys[i] * RAIL_RESTITUTION_NUM) / RAIL_RESTITUTION_DEN)
                            if (i == cueId && cueSideSpin != 0L) {
                                val eng = (absLong(vys[i]) * cueSideSpin) / (Pool8Constants.MAX_SPIN_FP * 3L)
                                vxs[i] = clampSpeed(vxs[i] + eng)
                                cueSideSpin = cueSideSpin / 2L
                            }
                            bounced = true
                        }
                    } else if (ys[i] > MAX_Y) {
                        ys[i] = MAX_Y
                        if (vys[i] > 0L) {
                            vys[i] = clampSpeed((-vys[i] * RAIL_RESTITUTION_NUM) / RAIL_RESTITUTION_DEN)
                            if (i == cueId && cueSideSpin != 0L) {
                                val eng = (absLong(vys[i]) * cueSideSpin) / (Pool8Constants.MAX_SPIN_FP * 3L)
                                vxs[i] = clampSpeed(vxs[i] - eng)
                                cueSideSpin = cueSideSpin / 2L
                            }
                            bounced = true
                        }
                    }

                    if (bounced && firstHitBallId != null) {
                        cushionHitAfterContact = true
                    }
                }

                var movingSubstep = false
                for (i in 0 until Pool8Constants.BALL_COUNT) {
                    if (pocketed[i]) continue
                    val vx = vxs[i]
                    val vy = vys[i]
                    if (vx == 0L && vy == 0L) continue
                    val spdSq = vx * vx + vy * vy
                    if (spdSq <= STOP_SPEED_THRESHOLD * STOP_SPEED_THRESHOLD) {
                        vxs[i] = 0L
                        vys[i] = 0L
                        continue
                    }
                    val spd = isqrt(spdSq)
                    val newSpd = spd - ROLL_DECEL_PER_SUBSTEP
                    if (newSpd <= STOP_SPEED_THRESHOLD) {
                        vxs[i] = 0L
                        vys[i] = 0L
                    } else {
                        vxs[i] = (vx * newSpd) / spd
                        vys[i] = (vy * newSpd) / spd
                        movingSubstep = true
                    }
                }
                if (movingSubstep) {
                    anyMovingInTick = true
                }
            }

            ticks++
            frames?.add(snapshotFrame(xs, ys, pocketed))
            if (!anyMovingInTick) break
        }

        val finalBalls = ArrayList<PoolBall>(Pool8Constants.BALL_COUNT)
        for (i in 0 until Pool8Constants.BALL_COUNT) {
            finalBalls.add(
                PoolBall(
                    id = i,
                    xFp = xs[i],
                    yFp = ys[i],
                    vxFp = vxs[i],
                    vyFp = vys[i],
                    pocketed = pocketed[i]
                )
            )
        }
        return SimulationResult(
            finalBalls = finalBalls,
            ticks = ticks,
            firstHitBallId = firstHitBallId,
            pocketedInOrder = pocketedInOrder,
            pocketedByPocket = pocketedByPocket,
            cushionHitAfterContact = cushionHitAfterContact,
            frames = frames ?: emptyList()
        )
    }

    fun computeStateHash(state: PoolTableState): String {
        val sb = StringBuilder(512)
        sb.append("kyrn-pool8-v1|")
        sb.append(state.shotNumber).append('|')
        sb.append(if (state.isBreakShot) '1' else '0').append('|')
        sb.append(if (state.ballInHand) '1' else '0').append('|')
        sb.append(if (state.ballInHandBehindHeadString) '1' else '0').append('|')
        sb.append(state.player0Group?.wireId ?: "_").append('|')
        sb.append(state.player1Group?.wireId ?: "_").append('|')
        sb.append(state.activePlayerIndex).append('|')
        sb.append(state.winnerIndex?.toString() ?: "_").append('|')
        sb.append(state.winReason ?: "_").append('|')
        sb.append(state.lastFoul ?: "_")
        for (b in state.balls.sortedBy { it.id }) {
            sb.append('|')
                .append(b.id).append(',')
                .append(b.xFp).append(',')
                .append(b.yFp).append(',')
                .append(b.vxFp).append(',')
                .append(b.vyFp).append(',')
                .append(if (b.pocketed) '1' else '0')
        }
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(sb.toString().toByteArray(Charsets.UTF_8))
        val hexChars = "0123456789abcdef"
        val out = CharArray(Pool8Constants.STATE_HASH_HEX_LEN)
        for (i in 0 until Pool8Constants.STATE_HASH_HEX_LEN / 2) {
            val v = digest[i].toInt() and 0xFF
            out[i * 2] = hexChars[v ushr 4]
            out[i * 2 + 1] = hexChars[v and 0x0F]
        }
        return String(out)
    }

    fun distSqSafe(x1: Long, y1: Long, x2: Long, y2: Long): Long {
        val bx = BigInteger.valueOf(x2).subtract(BigInteger.valueOf(x1))
        val by = BigInteger.valueOf(y2).subtract(BigInteger.valueOf(y1))
        val sum = bx.multiply(bx).add(by.multiply(by))
        val maxLong = BigInteger.valueOf(Long.MAX_VALUE)
        return if (sum > maxLong) Long.MAX_VALUE else sum.toLong()
    }

    private fun findCapturingPocket(xFp: Long, yFp: Long): Int {
        for (p in Pool8Constants.POCKETS) {
            val dx = xFp - p.xFp
            val dy = yFp - p.yFp
            if (dx * dx + dy * dy <= POCKET_R_SQ) return p.id
        }
        return -1
    }

    private fun launchSpeedForPower(powerFp: Long): Long {
        val clamped = powerFp.coerceIn(Pool8Constants.MIN_POWER_FP, Pool8Constants.MAX_POWER_FP)
        val span = Pool8Constants.MAX_POWER_FP - Pool8Constants.MIN_POWER_FP
        val speedSpan = MAX_LAUNCH_SPEED - MIN_LAUNCH_SPEED
        return MIN_LAUNCH_SPEED + (speedSpan * (clamped - Pool8Constants.MIN_POWER_FP)) / span
    }

    private fun clampSpeed(v: Long): Long = v.coerceIn(-MAX_CLAMP_SPEED, MAX_CLAMP_SPEED)

    private fun absLong(v: Long): Long = if (v < 0L) -v else v

    private fun roundDiv(num: Long, den: Long): Long {
        val half = den / 2L
        return if (num >= 0L) (num + half) / den else (num - half) / den
    }

    private fun snapshotFrame(xs: LongArray, ys: LongArray, pocketed: BooleanArray): LongArray {
        val frame = LongArray(Pool8Constants.BALL_COUNT * 2)
        for (i in 0 until Pool8Constants.BALL_COUNT) {
            if (pocketed[i]) {
                frame[i * 2] = -1L
                frame[i * 2 + 1] = -1L
            } else {
                frame[i * 2] = xs[i]
                frame[i * 2 + 1] = ys[i]
            }
        }
        return frame
    }

    private fun sqrtBigInteger(n: BigInteger): BigInteger {
        if (n.signum() <= 0) return BigInteger.ZERO
        var x = BigInteger.ONE.shiftLeft((n.bitLength() + 1) / 2)
        while (true) {
            val y = x.add(n.divide(x)).shiftRight(1)
            if (y >= x) return x
            x = y
        }
    }
}
