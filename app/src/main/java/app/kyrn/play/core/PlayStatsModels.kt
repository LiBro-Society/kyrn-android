package app.kyrn.play.core

data class PlayRecord(
    val wins: Int = 0,
    val losses: Int = 0,
    val currentStreak: Int = 0,
    val bestStreak: Int = 0
) {
    val total: Int get() = wins + losses

    fun merge(other: PlayRecord): PlayRecord = PlayRecord(
        wins = (wins.toLong() + other.wins.toLong()).coerceAtMost(MAX_STAT_COUNT.toLong()).toInt(),
        losses = (losses.toLong() + other.losses.toLong()).coerceAtMost(MAX_STAT_COUNT.toLong()).toInt(),
        currentStreak = maxOf(currentStreak, other.currentStreak),
        bestStreak = maxOf(bestStreak, other.bestStreak)
    )

    companion object {
        const val MAX_STAT_COUNT = 1_000_000
    }
}

data class PlayStatsSnapshot(
    val records: Map<String, PlayRecord> = emptyMap()
) {
    val hasAnyStats: Boolean get() = records.values.any { it.total > 0 }

    fun recordFor(game: GameKind, opponentKey: String): PlayRecord =
        records["${game.wireId}:${opponentKey.trim().lowercase()}"] ?: PlayRecord()

    fun vsPeer(game: GameKind, peerPubkeyHex: String): PlayRecord =
        recordFor(game, peerPubkeyHex)

    fun vsBot(game: GameKind): PlayRecord =
        recordFor(game, OPPONENT_BOT)

    fun vsGroup(game: GameKind): PlayRecord =
        recordFor(game, OPPONENT_GROUP)

    fun overallForGame(game: GameKind): PlayRecord {
        val prefix = "${game.wireId}:"
        var wins = 0L
        var losses = 0L
        var bestStreak = 0
        var latestStreak = 0
        for ((key, rec) in records) {
            if (!key.startsWith(prefix)) continue
            wins = (wins + rec.wins).coerceAtMost(PlayRecord.MAX_STAT_COUNT.toLong())
            losses = (losses + rec.losses).coerceAtMost(PlayRecord.MAX_STAT_COUNT.toLong())
            if (rec.bestStreak > bestStreak) bestStreak = rec.bestStreak
            if (rec.currentStreak > latestStreak) latestStreak = rec.currentStreak
        }
        return PlayRecord(
            wins = wins.toInt(),
            losses = losses.toInt(),
            currentStreak = latestStreak,
            bestStreak = bestStreak
        )
    }

    companion object {
        const val OPPONENT_BOT = "bot"
        const val OPPONENT_GROUP = "group"
        val EMPTY = PlayStatsSnapshot()

        fun statKey(game: GameKind, opponentKey: String): String =
            "${game.wireId}:${opponentKey.trim().lowercase()}"
    }
}
