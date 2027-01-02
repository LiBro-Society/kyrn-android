package app.kyrn.play.pool

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class Pool8PhysicsTest {
    @Test
    fun isqrtAndTrigIdentitiesHold() {
        assertEquals(0L, Pool8Physics.isqrt(0L))
        assertEquals(1L, Pool8Physics.isqrt(1L))
        assertEquals(10L, Pool8Physics.isqrt(100L))
        assertEquals(3_037_000_499L, Pool8Physics.isqrt(Long.MAX_VALUE))

        assertEquals(0L, Pool8Physics.sinFp(0L))
        assertEquals(10_000L, Pool8Physics.cosFp(0L))
        assertEquals(10_000L, Pool8Physics.sinFp(900_000L))
        assertEquals(0L, Pool8Physics.cosFp(900_000L))
        assertEquals(0L, Pool8Physics.sinFp(1_800_000L))
        assertEquals(-10_000L, Pool8Physics.cosFp(1_800_000L))
        assertEquals(-10_000L, Pool8Physics.sinFp(2_700_000L))
        assertEquals(0L, Pool8Physics.cosFp(2_700_000L))

        var angle = 0L
        while (angle < Pool8Constants.FULL_ANGLE_FP) {
            val s = Pool8Physics.sinFp(angle)
            val c = Pool8Physics.cosFp(angle)
            val sumSq = s * s + c * c
            val expected = Pool8Constants.FP * Pool8Constants.FP
            assertTrue("angle=$angle sumSq=$sumSq", kotlin.math.abs(sumSq - expected) <= 50_000L)
            angle += 75_000L
        }

        assertEquals(0L, Pool8Physics.atan2Fp(0L, 1_000L))
        assertEquals(900_000L, Pool8Physics.atan2Fp(1_000L, 0L))
        assertEquals(1_800_000L, Pool8Physics.atan2Fp(0L, -1_000L))
        assertEquals(2_700_000L, Pool8Physics.atan2Fp(-1_000L, 0L))
        val diag = Pool8Physics.atan2Fp(500_000L, 500_000L)
        assertTrue("diag=$diag", kotlin.math.abs(diag - 450_000L) <= 2_000L)
    }

    @Test
    fun initialRackIsValidAndOverlapFree() {
        val rack = Pool8Physics.initialRack()
        assertEquals(16, rack.size)
        assertEquals((0..15).toList(), rack.map { it.id })

        val cue = rack[0]
        assertEquals(Pool8Constants.HEAD_STRING_X, cue.xFp)
        assertEquals(Pool8Constants.TABLE_CENTER_Y, cue.yFp)

        val minDistSq = Pool8Constants.BALL_DIAMETER * Pool8Constants.BALL_DIAMETER
        for (i in rack.indices) {
            val a = rack[i]
            assertFalse(a.pocketed)
            assertTrue(a.xFp in Pool8Constants.BALL_RADIUS..(Pool8Constants.TABLE_WIDTH - Pool8Constants.BALL_RADIUS))
            assertTrue(a.yFp in Pool8Constants.BALL_RADIUS..(Pool8Constants.TABLE_HEIGHT - Pool8Constants.BALL_RADIUS))
            for (j in i + 1 until rack.size) {
                val b = rack[j]
                val dSq = Pool8Physics.distSqSafe(a.xFp, a.yFp, b.xFp, b.yFp)
                assertTrue("Balls ${a.id} and ${b.id} overlap: dSq=$dSq", dSq >= minDistSq)
            }
        }

        val maxX = rack.maxOf { it.xFp }
        val backRow = rack.filter { it.xFp == maxX }.sortedBy { it.yFp }
        assertEquals(5, backRow.size)
        val c1 = BallGroup.forBall(backRow.first().id)
        val c2 = BallGroup.forBall(backRow.last().id)
        assertNotNull(c1)
        assertNotNull(c2)
        assertEquals(c1!!.opposite, c2)

        val eight = rack[8]
        assertTrue(eight.xFp > Pool8Constants.FOOT_SPOT_X && eight.xFp < maxX)
        assertEquals(Pool8Constants.TABLE_CENTER_Y, eight.yFp)
    }

    @Test
    fun simulationIsBitIdenticalAndBoundedByMaxTicks() {
        val start = Pool8Rules.initialState()
        val shot = PoolShotVector(
            angleFp = 0L,
            powerFp = Pool8Constants.MAX_POWER_FP,
            spinXFp = 1_500L,
            spinYFp = 2_000L
        )
        val run1 = Pool8Rules.applyShot(start, shot, recordFrames = true)
        val run2 = Pool8Rules.applyShot(start, shot, recordFrames = true)

        assertEquals(run1.nextState.stateHash, run2.nextState.stateHash)
        assertEquals(run1.nextState.balls, run2.nextState.balls)
        assertEquals(run1.simulation.ticks, run2.simulation.ticks)
        assertEquals(run1.simulation.firstHitBallId, run2.simulation.firstHitBallId)
        assertEquals(run1.simulation.pocketedInOrder, run2.simulation.pocketedInOrder)
        assertTrue(run1.simulation.ticks in 1..Pool8Constants.MAX_TICKS)
        assertEquals(run1.simulation.ticks + 1, run1.simulation.frames.size)
        assertEquals(32, run1.simulation.frames.first().size)
        assertEquals(1, run1.simulation.firstHitBallId)
    }

    @Test
    fun ballCollisionCushionBounceAndPocketCaptureWork() {
        val balls = clearTableWith(
            PoolBall(0, 400_000L, 500_000L),
            PoolBall(1, 800_000L, 500_000L)
        )
        val hitSim = Pool8Physics.simulateShot(
            balls,
            PoolShotVector(angleFp = 0L, powerFp = 5_000L),
            recordFrames = false
        )
        assertEquals(1, hitSim.firstHitBallId)
        assertTrue(hitSim.finalBalls[1].xFp > 900_000L)

        val railBalls = clearTableWith(PoolBall(0, 700_000L, 200_000L))
        val railSim = Pool8Physics.simulateShot(
            railBalls,
            PoolShotVector(angleFp = 2_700_000L, powerFp = 7_500L, spinXFp = 5_000L)
        )
        assertTrue("y=${railSim.finalBalls[0].yFp}", railSim.finalBalls[0].yFp > 200_000L)
        assertTrue("x=${railSim.finalBalls[0].xFp}", railSim.finalBalls[0].xFp != 700_000L)

        val pocketBalls = clearTableWith(
            PoolBall(0, 1_500_000L, 500_000L),
            PoolBall(1, 1_750_000L, 250_000L)
        )
        val pocketAngle = Pool8Physics.atan2Fp(250_000L - 500_000L, 1_750_000L - 1_500_000L)
        val pocketSim = Pool8Physics.simulateShot(
            pocketBalls,
            PoolShotVector(angleFp = pocketAngle, powerFp = 8_000L)
        )
        assertTrue("Expected ball 1 pocketed, got ${pocketSim.pocketedInOrder}", 1 in pocketSim.pocketedInOrder)
        assertEquals(2, pocketSim.pocketedByPocket[1])
        assertTrue(pocketSim.finalBalls[1].pocketed)
    }

    @Test
    fun overflowSafeDistSqHandlesExtremeLongs() {
        val extreme = Pool8Physics.distSqSafe(Long.MIN_VALUE, 0L, Long.MAX_VALUE, 0L)
        assertEquals(Long.MAX_VALUE, extreme)
    }

    @Test
    fun cuePlacementValidationEnforcesBoundsHeadStringAndClearance() {
        val rack = Pool8Physics.initialRack()
        assertTrue(Pool8Physics.isValidCuePlacement(rack, 300_000L, 500_000L, behindHeadString = true))
        assertFalse(Pool8Physics.isValidCuePlacement(rack, 700_000L, 500_000L, behindHeadString = true))
        assertTrue(Pool8Physics.isValidCuePlacement(rack, 700_000L, 500_000L, behindHeadString = false))
        assertFalse(Pool8Physics.isValidCuePlacement(rack, rack[1].xFp, rack[1].yFp, behindHeadString = false))
        assertFalse(Pool8Physics.isValidCuePlacement(rack, 10_000L, 10_000L, behindHeadString = true))
    }

    private fun clearTableWith(vararg active: PoolBall): List<PoolBall> {
        val map = active.associateBy { it.id }
        return (0 until Pool8Constants.BALL_COUNT).map { id ->
            map[id] ?: PoolBall(id = id, xFp = 0L, yFp = 0L, pocketed = true)
        }
    }
}
