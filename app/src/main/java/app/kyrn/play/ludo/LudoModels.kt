package app.kyrn.play.ludo

object LudoProtocol {
    const val MIN_PLAYERS = 2
    const val MAX_PLAYERS = 4
    const val TOKENS_PER_PLAYER = 4
    const val TRACK_LENGTH = 52
    const val HOME_STRETCH_LENGTH = 5
    const val PROGRESS_YARD = -1
    const val PROGRESS_TRACK_START = 0
    const val PROGRESS_TRACK_END = 50
    const val PROGRESS_HOME = 56

    const val DICE_FACES = 6
    const val ENTRY_ROLL = 6
    const val MAX_CONSECUTIVE_SIXES = 3
    const val MAX_ROLL_SEQ = 100_000L

    const val ACTION_MOVE = "move"
    const val ACTION_PASS = "pass"

    val SAFE_SQUARES: Set<Int> = setOf(0, 8, 13, 21, 26, 34, 39, 47)

    internal val HEX64 = Regex("^[0-9a-f]{64}$")
    internal val SID32 = Regex("^[0-9a-f]{32}$")

    fun seatColors(playerCount: Int): List<LudoColor>? = when (playerCount) {
        2 -> listOf(LudoColor.RED, LudoColor.YELLOW)
        3 -> listOf(LudoColor.RED, LudoColor.GREEN, LudoColor.YELLOW)
        4 -> listOf(LudoColor.RED, LudoColor.GREEN, LudoColor.YELLOW, LudoColor.BLUE)
        else -> null
    }

    fun colorForSeat(playerCount: Int, seatIndex: Int): LudoColor? =
        seatColors(playerCount)?.getOrNull(seatIndex)

    fun absoluteSquare(color: LudoColor, progress: Int): Int? {
        if (progress !in PROGRESS_TRACK_START..PROGRESS_TRACK_END) return null
        return (color.startOffset + progress) % TRACK_LENGTH
    }

    fun isSafeSquare(absoluteSquare: Int): Boolean = absoluteSquare in SAFE_SQUARES

    fun isValidProgress(progress: Int): Boolean = progress in PROGRESS_YARD..PROGRESS_HOME

    fun parseStrictNonNegativeLong(raw: String?, max: Long): Long? {
        if (raw.isNullOrEmpty() || raw.length > 19) return null
        if (raw != "0" && (raw.startsWith("0") || !raw.all { it in '0'..'9' })) return null
        if (raw == "0") return 0L.takeIf { max >= 0L }
        val v = raw.toLongOrNull() ?: return null
        return if (v in 0L..max) v else null
    }

    fun parseStrictNonNegativeInt(raw: String?, max: Int): Int? =
        parseStrictNonNegativeLong(raw, max.toLong())?.toInt()
}

enum class LudoColor(val wireId: String, val startOffset: Int) {
    RED("red", 0),
    GREEN("green", 13),
    YELLOW("yellow", 26),
    BLUE("blue", 39);

    val quarter: Int get() = ordinal
}

data class LudoState(
    val rollSeq: Long = 0L,
    val consecutiveSixes: Int = 0,
    val seats: List<String> = emptyList(),
    val tokens: List<List<Int>> = emptyList(),
    val lastDice: Int? = null,
    val lastMoverIndex: Int? = null,
    val lastMovedToken: Int? = null,
    val lastCapturedPlayer: Int? = null,
    val lastCapturedToken: Int? = null,
    val winnerPubkey: String? = null
) {
    val playerCount: Int get() = seats.size

    fun colorOf(seatIndex: Int): LudoColor? = LudoProtocol.colorForSeat(seats.size, seatIndex)

    companion object {
        fun initial(seats: List<String>): LudoState = LudoState(
            rollSeq = 0L,
            consecutiveSixes = 0,
            seats = seats,
            tokens = List(seats.size) { List(LudoProtocol.TOKENS_PER_PLAYER) { LudoProtocol.PROGRESS_YARD } }
        )
    }
}

class LudoNonceStore {
    private val lock = Any()
    private val byOwner = HashMap<String, LinkedHashMap<String, String>>()

    fun put(ownerPubkey: String, sessionId: String, roundSeq: Long, nonceHex: String): Boolean =
        synchronized(lock) {
            val owner = normalizeOwner(ownerPubkey) ?: return@synchronized false
            val sid = normalizeSid(sessionId) ?: return@synchronized false
            if (roundSeq !in 0L..LudoProtocol.MAX_ROLL_SEQ) return@synchronized false
            if (!LudoProtocol.HEX64.matches(nonceHex)) return@synchronized false
            val map = byOwner.getOrPut(owner) { LinkedHashMap() }
            val key = entryKey(sid, roundSeq)
            if (map.containsKey(key)) return@synchronized false
            while (map.size >= MAX_ENTRIES_PER_OWNER) {
                val oldest = map.keys.firstOrNull() ?: break
                map.remove(oldest)
            }
            map[key] = nonceHex
            true
        }

    fun get(ownerPubkey: String, sessionId: String, roundSeq: Long): String? = synchronized(lock) {
        val owner = normalizeOwner(ownerPubkey) ?: return@synchronized null
        val sid = normalizeSid(sessionId) ?: return@synchronized null
        if (roundSeq !in 0L..LudoProtocol.MAX_ROLL_SEQ) return@synchronized null
        byOwner[owner]?.get(entryKey(sid, roundSeq))
    }

    fun remove(ownerPubkey: String, sessionId: String, roundSeq: Long): Boolean = synchronized(lock) {
        val owner = normalizeOwner(ownerPubkey) ?: return@synchronized false
        val sid = normalizeSid(sessionId) ?: return@synchronized false
        val map = byOwner[owner] ?: return@synchronized false
        val removed = map.remove(entryKey(sid, roundSeq)) != null
        if (map.isEmpty()) byOwner.remove(owner)
        removed
    }

    fun clearSession(ownerPubkey: String, sessionId: String) = synchronized(lock) {
        val owner = normalizeOwner(ownerPubkey) ?: return@synchronized
        val sid = normalizeSid(sessionId) ?: return@synchronized
        val map = byOwner[owner] ?: return@synchronized
        map.keys.removeAll { it.startsWith("$sid:") }
        if (map.isEmpty()) byOwner.remove(owner)
    }

    fun clearOwner(ownerPubkey: String) = synchronized(lock) {
        val owner = normalizeOwner(ownerPubkey) ?: return@synchronized
        byOwner.remove(owner)
    }

    fun clearOtherOwners(keepOwnerPubkey: String) = synchronized(lock) {
        val keep = normalizeOwner(keepOwnerPubkey)
        if (keep == null) {
            byOwner.clear()
            return@synchronized
        }
        byOwner.keys.retainAll(setOf(keep))
    }

    fun clearBleRooms(bleSessionIds: Set<String>) = synchronized(lock) {
        val targets = bleSessionIds.mapNotNull(::normalizeSid).toSet()
        if (targets.isEmpty()) return@synchronized
        val ownerIter = byOwner.entries.iterator()
        while (ownerIter.hasNext()) {
            val map = ownerIter.next().value
            map.keys.removeAll { key -> key.substringBefore(':') in targets }
            if (map.isEmpty()) ownerIter.remove()
        }
    }

    fun clearAll() = synchronized(lock) {
        byOwner.clear()
    }

    fun size(): Int = synchronized(lock) { byOwner.values.sumOf { it.size } }

    private fun entryKey(sessionId: String, roundSeq: Long): String = "$sessionId:$roundSeq"

    private fun normalizeOwner(raw: String?): String? {
        val norm = raw?.trim()?.lowercase() ?: return null
        return if (LudoProtocol.HEX64.matches(norm)) norm else null
    }

    private fun normalizeSid(raw: String?): String? {
        val norm = raw?.trim()?.lowercase() ?: return null
        return if (LudoProtocol.SID32.matches(norm)) norm else null
    }

    companion object {
        const val MAX_ENTRIES_PER_OWNER = 32
    }
}
