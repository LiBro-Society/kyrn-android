package app.kyrn.play.wild8s

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

class Wild8sHandStore {
    private val lock = Any()

    private val handsByOwner = HashMap<String, LinkedHashMap<String, Wild8sPrivateHand>>()
    private val hostDecksByOwner = HashMap<String, LinkedHashMap<String, Wild8sHostDeck>>()

    private val _hands = MutableStateFlow<Map<String, Wild8sPrivateHand>>(emptyMap())
    val hands: StateFlow<Map<String, Wild8sPrivateHand>> = _hands.asStateFlow()

    fun storeHand(ownerPubkey: String, hand: Wild8sPrivateHand): Boolean = synchronized(lock) {
        val owner = normalizeOwner(ownerPubkey) ?: return@synchronized false
        val key = entryKey(hand.sessionId, hand.round)
        val map = handsByOwner.getOrPut(owner) { LinkedHashMap() }
        if (map.containsKey(key)) return@synchronized false
        while (map.size >= MAX_ENTRIES_PER_OWNER) {
            val oldest = map.keys.firstOrNull() ?: break
            map.remove(oldest)
        }
        map[key] = hand
        publishHandsLocked()
        true
    }

    fun getHand(ownerPubkey: String, sessionId: String, round: Int): Wild8sPrivateHand? =
        synchronized(lock) {
            val owner = normalizeOwner(ownerPubkey) ?: return@synchronized null
            val sid = normalizeSid(sessionId) ?: return@synchronized null
            if (round !in 1..Wild8sProtocol.MAX_ROUND) return@synchronized null
            handsByOwner[owner]?.get(entryKey(sid, round))
        }

    fun hasHand(ownerPubkey: String, sessionId: String, round: Int): Boolean =
        getHand(ownerPubkey, sessionId, round) != null

    fun removeCard(
        ownerPubkey: String,
        sessionId: String,
        round: Int,
        cardId: Int,
        usedSlotKey: String? = null
    ): Boolean =
        synchronized(lock) {
            val owner = normalizeOwner(ownerPubkey) ?: return@synchronized false
            val sid = normalizeSid(sessionId) ?: return@synchronized false
            if (round !in 1..Wild8sProtocol.MAX_ROUND || cardId !in 0 until Wild8sProtocol.DECK_SIZE) {
                return@synchronized false
            }
            val map = handsByOwner[owner] ?: return@synchronized false
            val key = entryKey(sid, round)
            val current = map[key] ?: return@synchronized false
            if (cardId !in current.cards) return@synchronized false
            val nextUsed = if (usedSlotKey != null) current.usedSlots + usedSlotKey else current.usedSlots
            val nextBatches = LinkedHashMap<Int, Wild8sDrawBatch>(current.drawBatches.size)
            val prunedSlotKeys = HashSet<String>()
            for ((dseq, batch) in current.drawBatches) {
                val allSpent = (0 until batch.cards.size).all { slot -> "$dseq:$slot" in nextUsed }
                if (allSpent) {
                    for (slot in 0 until batch.cards.size) {
                        prunedSlotKeys.add("$dseq:$slot")
                    }
                } else {
                    nextBatches[dseq] = batch
                }
            }
            val cleanedUsed = if (prunedSlotKeys.isEmpty()) nextUsed else nextUsed - prunedSlotKeys
            val next = current.copy(
                cards = current.cards.filter { it != cardId },
                drawBatches = nextBatches,
                usedSlots = cleanedUsed
            )
            map[key] = next
            publishHandsLocked()
            true
        }

    fun addDrawnCards(
        ownerPubkey: String,
        sessionId: String,
        round: Int,
        drawSeq: Int,
        drawnCards: List<Int>,
        drawnTokens: List<String> = emptyList()
    ): Boolean = synchronized(lock) {
        val owner = normalizeOwner(ownerPubkey) ?: return@synchronized false
        val sid = normalizeSid(sessionId) ?: return@synchronized false
        if (round !in 1..Wild8sProtocol.MAX_ROUND) return@synchronized false
        if (drawSeq !in 1..Wild8sProtocol.MAX_DRAW_SEQ) return@synchronized false
        if (drawnCards.size > 4) return@synchronized false
        if (drawnCards.any { it !in 0 until Wild8sProtocol.DECK_SIZE }) return@synchronized false
        if (drawnCards.distinct().size != drawnCards.size) return@synchronized false
        if (drawnTokens.isNotEmpty() &&
            (drawnTokens.size != drawnCards.size || drawnTokens.any { !Wild8sProtocol.HEX32.matches(it) })
        ) {
            return@synchronized false
        }

        val map = handsByOwner[owner] ?: return@synchronized false
        val key = entryKey(sid, round)
        val current = map[key] ?: return@synchronized false
        if (drawSeq in current.appliedDrawSeqs) return@synchronized false
        if (drawnCards.any { it in current.cards }) return@synchronized false
        if (current.cards.size + drawnCards.size > Wild8sProtocol.DECK_SIZE) {
            return@synchronized false
        }
        val nextBatches = if (drawnCards.isNotEmpty() && drawnTokens.size == drawnCards.size) {
            current.drawBatches + (drawSeq to Wild8sDrawBatch(drawnCards, drawnTokens))
        } else {
            current.drawBatches
        }
        map[key] = current.copy(
            cards = current.cards + drawnCards,
            appliedDrawSeqs = current.appliedDrawSeqs + drawSeq,
            drawBatches = nextBatches
        )
        publishHandsLocked()
        true
    }

    fun storeHostDeck(ownerPubkey: String, deck: Wild8sHostDeck): Boolean = synchronized(lock) {
        val owner = normalizeOwner(ownerPubkey) ?: return@synchronized false
        val key = entryKey(deck.sessionId, deck.round)
        val map = hostDecksByOwner.getOrPut(owner) { LinkedHashMap() }
        if (map.containsKey(key)) return@synchronized false
        while (map.size >= MAX_ENTRIES_PER_OWNER) {
            val oldest = map.keys.firstOrNull() ?: break
            map.remove(oldest)
        }
        map[key] = deck
        true
    }

    fun updateHostDeck(ownerPubkey: String, deck: Wild8sHostDeck): Boolean = synchronized(lock) {
        val owner = normalizeOwner(ownerPubkey) ?: return@synchronized false
        val key = entryKey(deck.sessionId, deck.round)
        val map = hostDecksByOwner[owner] ?: return@synchronized false
        if (!map.containsKey(key)) return@synchronized false
        map[key] = deck
        true
    }

    fun getHostDeck(ownerPubkey: String, sessionId: String, round: Int): Wild8sHostDeck? =
        synchronized(lock) {
            val owner = normalizeOwner(ownerPubkey) ?: return@synchronized null
            val sid = normalizeSid(sessionId) ?: return@synchronized null
            if (round !in 1..Wild8sProtocol.MAX_ROUND) return@synchronized null
            hostDecksByOwner[owner]?.get(entryKey(sid, round))
        }

    fun clearBleRooms(bleSessionIds: Set<String>) = synchronized(lock) {
        if (bleSessionIds.isEmpty()) return@synchronized
        val targets = bleSessionIds.asSequence()
            .mapNotNull(::normalizeSid)
            .toSet()
        if (targets.isEmpty()) return@synchronized
        var changed = false
        handsByOwner.values.forEach { map ->
            val it = map.entries.iterator()
            while (it.hasNext()) {
                if (it.next().value.sessionId in targets) {
                    it.remove()
                    changed = true
                }
            }
        }
        hostDecksByOwner.values.forEach { map ->
            val it = map.entries.iterator()
            while (it.hasNext()) {
                if (it.next().value.sessionId in targets) {
                    it.remove()
                }
            }
        }
        if (changed) {
            publishHandsLocked()
        }
    }

    fun clearOtherOwners(keepOwnerPubkey: String) = synchronized(lock) {
        val keep = normalizeOwner(keepOwnerPubkey)
        if (keep == null) {
            handsByOwner.clear()
            hostDecksByOwner.clear()
            _hands.value = emptyMap()
            return@synchronized
        }
        handsByOwner.keys.retainAll(setOf(keep))
        hostDecksByOwner.keys.retainAll(setOf(keep))
        publishHandsLocked()
    }

    fun wipe() = synchronized(lock) {
        handsByOwner.clear()
        hostDecksByOwner.clear()
        _hands.value = emptyMap()
    }

    private fun publishHandsLocked() {
        val out = LinkedHashMap<String, Wild8sPrivateHand>()
        for ((owner, map) in handsByOwner) {
            for ((k, hand) in map) {
                out["$owner:$k"] = hand
            }
        }
        _hands.value = out
    }

    private fun entryKey(sessionId: String, round: Int): String = "$sessionId:$round"

    private fun normalizeOwner(raw: String?): String? {
        val norm = raw?.trim()?.lowercase() ?: return null
        return if (Wild8sProtocol.HEX64.matches(norm)) norm else null
    }

    private fun normalizeSid(raw: String?): String? {
        val norm = raw?.trim()?.lowercase() ?: return null
        return if (Wild8sProtocol.SID32.matches(norm)) norm else null
    }

    companion object {
        const val MAX_ENTRIES_PER_OWNER = 16

        fun flowKey(ownerPubkey: String, sessionId: String, round: Int): String =
            "${ownerPubkey.trim().lowercase()}:${sessionId.trim().lowercase()}:$round"
    }
}
