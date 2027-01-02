package app.kyrn.play.pool

import app.kyrn.play.core.GameEnvelope
import app.kyrn.play.core.GameKind
import app.kyrn.play.core.GameMoveValidator
import app.kyrn.play.core.GameOp
import app.kyrn.play.core.GameSession
import app.kyrn.play.core.GameSessionStatus
import app.kyrn.play.core.GameSessionStore
import app.kyrn.play.core.MoveValidationResult
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.Strictness
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import java.io.StringReader
import java.util.LinkedHashMap

class Pool8Engine : GameMoveValidator {
    override fun validateMove(
        session: GameSession,
        senderPubkey: String,
        envelope: GameEnvelope
    ): MoveValidationResult {
        if (session.game != GameKind.POOL_8) {
            return MoveValidationResult.Rejected("Wrong game kind")
        }
        if (envelope.op != GameOp.MOVE) {
            return MoveValidationResult.Rejected("Expected MOVE op")
        }
        if (session.status != GameSessionStatus.ACTIVE) {
            return MoveValidationResult.Rejected("Session is not active")
        }
        if (session.players.size != 2) {
            return MoveValidationResult.Rejected("8-Ball requires exactly 2 players")
        }
        val sender = senderPubkey.trim().lowercase()
        if (!HEX64.matches(sender) || sender !in session.players) {
            return MoveValidationResult.Rejected("Sender not in session")
        }

        val state = if (session.stateJson == null) {
            Pool8Rules.initialState()
        } else {
            decodeState(session.stateJson)
                ?: return MoveValidationResult.Rejected("Corrupt 8-Ball state")
        }
        if (state.phase == PoolPhase.FINISHED) {
            return MoveValidationResult.Rejected("Game already finished")
        }
        val expectedPlayer = session.players[state.activePlayerIndex]
        if (sender != expectedPlayer) {
            return MoveValidationResult.Rejected("Not your turn")
        }

        val decoded = decodeShotPayload(envelope.payload)
            ?: return MoveValidationResult.Rejected("Invalid shot payload")
        val (shot, claimedHash) = decoded

        val outcome = Pool8Rules.applyShot(state, shot, recordFrames = false)
        if (outcome.rejectedReason != null) {
            return MoveValidationResult.Rejected(outcome.rejectedReason)
        }
        if (outcome.nextState.stateHash != claimedHash) {
            return MoveValidationResult.Rejected("State hash mismatch")
        }
        val encoded = encodeState(outcome.nextState)
            ?: return MoveValidationResult.Rejected("State exceeds max size")
        return MoveValidationResult.Accepted(
            nextStateJson = encoded,
            nextTurnIndex = outcome.nextState.activePlayerIndex,
            completed = outcome.nextState.phase == PoolPhase.FINISHED
        )
    }

    companion object {
        const val KIND_SHOT = "shot"

        private val HEX64 = Regex("^[0-9a-f]{64}$")
        private val HEX16 = Regex("^[0-9a-f]{16}$")

        private val REQUIRED_SHOT_KEYS = setOf("kind", "a", "p", "sx", "sy", "h")
        private val ALLOWED_SHOT_KEYS = setOf("kind", "a", "p", "sx", "sy", "cx", "cy", "cp", "h")

        private val STATE_TOP_KEYS = setOf(
            "balls", "sn", "brk", "bih", "bihs",
            "g0", "g1", "ap", "wi", "wr", "lf", "h"
        )
        private val BALL_OBJ_KEYS = setOf("i", "x", "y", "vx", "vy", "pk")

        private const val MAX_SHOT_NUM = 100_000
        private const val MAX_ABS_VELOCITY = 20_000L

        fun encodeShotPayload(shot: PoolShotVector, nextStateHash: String): Map<String, String> {
            require(shot.isWithinBounds()) { "Shot vector out of bounds" }
            require(HEX16.matches(nextStateHash)) { "Invalid state hash" }
            val out = LinkedHashMap<String, String>(9)
            out["kind"] = KIND_SHOT
            out["a"] = shot.angleFp.toString()
            out["p"] = shot.powerFp.toString()
            out["sx"] = shot.spinXFp.toString()
            out["sy"] = shot.spinYFp.toString()
            if (shot.cueXFp != null && shot.cueYFp != null) {
                out["cx"] = shot.cueXFp.toString()
                out["cy"] = shot.cueYFp.toString()
            }
            if (shot.calledPocket != null) {
                out["cp"] = shot.calledPocket.toString()
            }
            out["h"] = nextStateHash
            return out
        }

        fun decodeShotPayload(payload: Map<String, String>): Pair<PoolShotVector, String>? {
            if (!payload.keys.containsAll(REQUIRED_SHOT_KEYS)) return null
            if (!ALLOWED_SHOT_KEYS.containsAll(payload.keys)) return null
            if (payload["kind"] != KIND_SHOT) return null

            val hasCx = payload.containsKey("cx")
            val hasCy = payload.containsKey("cy")
            if (hasCx != hasCy) return null

            val angle = parseStrictLong(payload["a"], 0L, Pool8Constants.FULL_ANGLE_FP - 1L) ?: return null
            val power = parseStrictLong(payload["p"], Pool8Constants.MIN_POWER_FP, Pool8Constants.MAX_POWER_FP) ?: return null
            val spinX = parseStrictLong(payload["sx"], -Pool8Constants.MAX_SPIN_FP, Pool8Constants.MAX_SPIN_FP) ?: return null
            val spinY = parseStrictLong(payload["sy"], -Pool8Constants.MAX_SPIN_FP, Pool8Constants.MAX_SPIN_FP) ?: return null

            val cueX = if (hasCx) parseStrictLong(payload["cx"], 0L, Pool8Constants.TABLE_WIDTH) ?: return null else null
            val cueY = if (hasCy) parseStrictLong(payload["cy"], 0L, Pool8Constants.TABLE_HEIGHT) ?: return null else null

            val calledPocket = if (payload.containsKey("cp")) {
                parseStrictLong(payload["cp"], 0L, (Pool8Constants.POCKET_COUNT - 1).toLong())?.toInt()
                    ?: return null
            } else {
                null
            }

            val hash = payload["h"] ?: return null
            if (!HEX16.matches(hash)) return null

            val shot = PoolShotVector(
                angleFp = angle,
                powerFp = power,
                spinXFp = spinX,
                spinYFp = spinY,
                cueXFp = cueX,
                cueYFp = cueY,
                calledPocket = calledPocket
            )
            if (!shot.isWithinBounds()) return null
            return shot to hash
        }

        fun encodeState(state: PoolTableState): String? {
            if (state.balls.size != Pool8Constants.BALL_COUNT) return null
            val obj = JsonObject().apply {
                add("balls", JsonArray().apply {
                    state.balls.sortedBy { it.id }.forEach { b ->
                        add(JsonObject().apply {
                            addProperty("i", b.id)
                            addProperty("x", b.xFp)
                            addProperty("y", b.yFp)
                            addProperty("vx", b.vxFp)
                            addProperty("vy", b.vyFp)
                            addProperty("pk", b.pocketed)
                        })
                    }
                })
                addProperty("sn", state.shotNumber)
                addProperty("brk", state.isBreakShot)
                addProperty("bih", state.ballInHand)
                addProperty("bihs", state.ballInHandBehindHeadString)
                state.player0Group?.let { addProperty("g0", it.wireId) }
                state.player1Group?.let { addProperty("g1", it.wireId) }
                addProperty("ap", state.activePlayerIndex)
                state.winnerIndex?.let { addProperty("wi", it) }
                state.winReason?.let { addProperty("wr", it) }
                state.lastFoul?.let { addProperty("lf", it) }
                addProperty("h", state.stateHash)
            }
            val json = obj.toString()
            return if (json.length <= GameSessionStore.MAX_STATE_JSON_CHARS) json else null
        }

        fun decodeState(raw: String?): PoolTableState? {
            if (raw.isNullOrEmpty() || raw.length > GameSessionStore.MAX_STATE_JSON_CHARS) return null
            return try {
                val reader = JsonReader(StringReader(raw)).apply {
                    strictness = Strictness.STRICT
                }
                if (reader.peek() != JsonToken.BEGIN_OBJECT) return null
                reader.beginObject()

                val seen = HashSet<String>(STATE_TOP_KEYS.size)
                var balls: List<PoolBall>? = null
                var shotNumber: Int? = null
                var isBreakShot: Boolean? = null
                var ballInHand: Boolean? = null
                var ballInHandBehindHeadString: Boolean? = null
                var g0: BallGroup? = null
                var g1: BallGroup? = null
                var activePlayer: Int? = null
                var winnerIndex: Int? = null
                var winReason: String? = null
                var lastFoul: String? = null
                var hash: String? = null

                while (reader.hasNext()) {
                    val key = reader.nextName()
                    if (key !in STATE_TOP_KEYS || !seen.add(key)) return null
                    when (key) {
                        "balls" -> balls = readBalls(reader) ?: return null
                        "sn" -> shotNumber = readStrictLong(reader, 0L, MAX_SHOT_NUM.toLong())?.toInt() ?: return null
                        "brk" -> isBreakShot = readStrictBoolean(reader) ?: return null
                        "bih" -> ballInHand = readStrictBoolean(reader) ?: return null
                        "bihs" -> ballInHandBehindHeadString = readStrictBoolean(reader) ?: return null
                        "g0" -> {
                            if (reader.peek() != JsonToken.STRING) return null
                            g0 = BallGroup.fromWireId(reader.nextString()) ?: return null
                        }
                        "g1" -> {
                            if (reader.peek() != JsonToken.STRING) return null
                            g1 = BallGroup.fromWireId(reader.nextString()) ?: return null
                        }
                        "ap" -> activePlayer = readStrictLong(reader, 0L, 1L)?.toInt() ?: return null
                        "wi" -> winnerIndex = readStrictLong(reader, 0L, 1L)?.toInt() ?: return null
                        "wr" -> {
                            if (reader.peek() != JsonToken.STRING) return null
                            val r = reader.nextString()
                            if (r !in Pool8Constants.ALLOWED_WIN_REASONS) return null
                            winReason = r
                        }
                        "lf" -> {
                            if (reader.peek() != JsonToken.STRING) return null
                            val f = reader.nextString()
                            if (f !in Pool8Constants.ALLOWED_FOULS) return null
                            lastFoul = f
                        }
                        "h" -> {
                            if (reader.peek() != JsonToken.STRING) return null
                            val h = reader.nextString()
                            if (!HEX16.matches(h)) return null
                            hash = h
                        }
                    }
                }
                reader.endObject()
                if (reader.peek() != JsonToken.END_DOCUMENT) return null

                val finalBalls = balls ?: return null
                val finalSn = shotNumber ?: return null
                val finalBrk = isBreakShot ?: return null
                val finalBih = ballInHand ?: return null
                val finalBihs = ballInHandBehindHeadString ?: return null
                val finalAp = activePlayer ?: return null
                val finalHash = hash ?: return null

                if ((g0 == null) != (g1 == null)) return null
                if (g0 != null && g1 != g0.opposite) return null
                if ((winnerIndex == null) != (winReason == null)) return null

                val state = PoolTableState(
                    balls = finalBalls,
                    shotNumber = finalSn,
                    isBreakShot = finalBrk,
                    ballInHand = finalBih,
                    ballInHandBehindHeadString = finalBihs,
                    player0Group = g0,
                    player1Group = g1,
                    activePlayerIndex = finalAp,
                    winnerIndex = winnerIndex,
                    winReason = winReason,
                    lastFoul = lastFoul,
                    stateHash = finalHash
                )
                if (Pool8Physics.computeStateHash(state) != finalHash) return null
                state
            } catch (_: Exception) {
                null
            }
        }

        private fun readBalls(reader: JsonReader): List<PoolBall>? {
            if (reader.peek() != JsonToken.BEGIN_ARRAY) return null
            reader.beginArray()
            val out = ArrayList<PoolBall>(Pool8Constants.BALL_COUNT)
            val seenIds = BooleanArray(Pool8Constants.BALL_COUNT)
            while (reader.hasNext()) {
                if (out.size >= Pool8Constants.BALL_COUNT) return null
                if (reader.peek() != JsonToken.BEGIN_OBJECT) return null
                reader.beginObject()
                val seen = HashSet<String>(BALL_OBJ_KEYS.size)
                var id: Int? = null
                var x: Long? = null
                var y: Long? = null
                var vx: Long? = null
                var vy: Long? = null
                var pk: Boolean? = null
                while (reader.hasNext()) {
                    val k = reader.nextName()
                    if (k !in BALL_OBJ_KEYS || !seen.add(k)) return null
                    when (k) {
                        "i" -> id = readStrictLong(reader, 0L, (Pool8Constants.BALL_COUNT - 1).toLong())?.toInt() ?: return null
                        "x" -> x = readStrictLong(reader, 0L, Pool8Constants.TABLE_WIDTH) ?: return null
                        "y" -> y = readStrictLong(reader, 0L, Pool8Constants.TABLE_HEIGHT) ?: return null
                        "vx" -> vx = readStrictLong(reader, -MAX_ABS_VELOCITY, MAX_ABS_VELOCITY) ?: return null
                        "vy" -> vy = readStrictLong(reader, -MAX_ABS_VELOCITY, MAX_ABS_VELOCITY) ?: return null
                        "pk" -> pk = readStrictBoolean(reader) ?: return null
                    }
                }
                reader.endObject()
                val bid = id ?: return null
                if (seenIds[bid]) return null
                seenIds[bid] = true
                out.add(
                    PoolBall(
                        id = bid,
                        xFp = x ?: return null,
                        yFp = y ?: return null,
                        vxFp = vx ?: return null,
                        vyFp = vy ?: return null,
                        pocketed = pk ?: return null
                    )
                )
            }
            reader.endArray()
            if (out.size != Pool8Constants.BALL_COUNT) return null
            return out.sortedBy { it.id }
        }

        private fun readStrictBoolean(reader: JsonReader): Boolean? {
            if (reader.peek() != JsonToken.BOOLEAN) return null
            return reader.nextBoolean()
        }

        private fun readStrictLong(reader: JsonReader, min: Long, max: Long): Long? {
            if (reader.peek() != JsonToken.NUMBER) return null
            return parseStrictLong(reader.nextString(), min, max)
        }

        private fun parseStrictLong(raw: String?, min: Long, max: Long): Long? {
            if (raw.isNullOrEmpty() || raw.length > 20) return null
            val neg = raw.startsWith("-")
            val digits = if (neg) raw.substring(1) else raw
            if (digits.isEmpty()) return null
            if (neg && digits == "0") return null
            if (digits != "0" && digits.startsWith("0")) return null
            if (!digits.all { it in '0'..'9' }) return null
            val value = raw.toLongOrNull() ?: return null
            return if (value in min..max) value else null
        }
    }
}
