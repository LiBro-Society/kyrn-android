package app.kyrn.link.crypto

data class VerifiedNearbyPeer(
    val peerId: String,
    val accountPubkeyHex: String,
    val capabilities: UByte,
    val nickname: String,
    val verifiedAtMs: Long
) {
    val isGatewayOnline: Boolean
        get() = (capabilities.toInt() and LinkCryptoConstants.CAP_GATEWAY_ONLINE.toInt()) != 0

    val isGatewayKaspa: Boolean
        get() = (capabilities.toInt() and LinkCryptoConstants.CAP_GATEWAY_KASPA.toInt()) != 0

    val isGateway: Boolean
        get() = isGatewayOnline || isGatewayKaspa

    override fun toString(): String =
        "VerifiedNearbyPeer(gatewayOnline=$isGatewayOnline, gatewayKaspa=$isGatewayKaspa)"
}

class LinkPeerRegistry(
    private val clockMs: () -> Long = { System.nanoTime() / 1_000_000L },
    private val maxPeers: Int = DEFAULT_MAX_PEERS,
    private val ttlMs: Long = DEFAULT_TTL_MS,
    private val isProtectedPeer: (accountPubkeyHex: String) -> Boolean = { false }
) {
    init {
        require(maxPeers >= 1) { "maxPeers must be >= 1" }
        require(ttlMs >= 1L) { "ttlMs must be >= 1" }
    }

    private val lock = Any()
    private val entries = LinkedHashMap<String, VerifiedNearbyPeer>(maxPeers, 0.75f, true)

    fun register(hello: VerifiedHello): VerifiedNearbyPeer =
        register(
            accountPubkeyHex = hello.accountPubkeyHex,
            capabilities = hello.capabilities,
            nickname = hello.nickname
        )

    fun register(
        accountPubkeyHex: String,
        capabilities: UByte,
        nickname: String
    ): VerifiedNearbyPeer = registerInternal(accountPubkeyHex, capabilities, nickname, clockMs())

    internal fun registerInternal(
        accountPubkeyHex: String,
        capabilities: UByte,
        nickname: String,
        verifiedAtMs: Long
    ): VerifiedNearbyPeer {
        require(isLowercaseHex(accountPubkeyHex, PUBKEY_HEX_LEN)) {
            "accountPubkeyHex must be 64 lowercase hex characters"
        }
        val cleanNickname = String(LinkHello.sanitizeNicknameToUtf8(nickname), Charsets.UTF_8)
        val peer = VerifiedNearbyPeer(
            peerId = accountPubkeyHex.take(PEER_ID_HEX_LEN),
            accountPubkeyHex = accountPubkeyHex,
            capabilities = (capabilities.toInt() and LinkCryptoConstants.CAP_KNOWN_MASK.toInt()).toUByte(),
            nickname = cleanNickname,
            verifiedAtMs = verifiedAtMs
        )
        synchronized(lock) {
            pruneExpiredLocked(verifiedAtMs)
            val existing = entries[accountPubkeyHex]
            if (existing != null && verifiedAtMs - existing.verifiedAtMs < 0L) {
                return existing
            }
            if (existing == null && entries.size >= maxPeers) {
                evictOldestLocked()
            }
            entries[accountPubkeyHex] = peer
        }
        return peer
    }

    fun activePeers(): List<VerifiedNearbyPeer> = synchronized(lock) {
        pruneExpiredLocked(clockMs())
        entries.values.sortedByDescending { it.verifiedAtMs }
    }

    fun gatewayPeers(): List<VerifiedNearbyPeer> = synchronized(lock) {
        pruneExpiredLocked(clockMs())
        entries.values
            .filter { it.isGateway }
            .sortedByDescending { it.verifiedAtMs }
    }

    fun getByPeerId(peerId: String): VerifiedNearbyPeer? {
        if (!isLowercaseHex(peerId, PEER_ID_HEX_LEN)) return null
        return synchronized(lock) {
            pruneExpiredLocked(clockMs())
            entries.values.firstOrNull { it.peerId == peerId }
        }
    }

    fun getByAccountPubkey(accountPubkeyHex: String): VerifiedNearbyPeer? {
        if (!isLowercaseHex(accountPubkeyHex, PUBKEY_HEX_LEN)) return null
        return synchronized(lock) {
            pruneExpiredLocked(clockMs())
            entries[accountPubkeyHex]
        }
    }

    fun removePeer(accountPubkeyOrPeerId: String): Boolean = synchronized(lock) {
        if (accountPubkeyOrPeerId.length == PUBKEY_HEX_LEN) {
            entries.remove(accountPubkeyOrPeerId) != null
        } else if (accountPubkeyOrPeerId.length == PEER_ID_HEX_LEN) {
            val iter = entries.entries.iterator()
            var removed = false
            while (iter.hasNext()) {
                if (iter.next().value.peerId == accountPubkeyOrPeerId) {
                    iter.remove()
                    removed = true
                }
            }
            removed
        } else {
            false
        }
    }

    fun size(): Int = synchronized(lock) {
        pruneExpiredLocked(clockMs())
        entries.size
    }

    fun clear() {
        synchronized(lock) {
            entries.clear()
        }
    }

    private fun pruneExpiredLocked(nowMs: Long) {
        val iter = entries.entries.iterator()
        while (iter.hasNext()) {
            val peer = iter.next().value
            if (nowMs - peer.verifiedAtMs >= ttlMs) {
                iter.remove()
            }
        }
    }

    private fun evictOldestLocked() {
        var oldestUnprotectedKey: String? = null
        var oldestUnprotectedTs = 0L
        var oldestAnyKey: String? = null
        var oldestAnyTs = 0L
        for ((key, peer) in entries) {
            if (oldestAnyKey == null || peer.verifiedAtMs - oldestAnyTs < 0L) {
                oldestAnyTs = peer.verifiedAtMs
                oldestAnyKey = key
            }
            if (!isProtectedPeer(key)) {
                if (oldestUnprotectedKey == null || peer.verifiedAtMs - oldestUnprotectedTs < 0L) {
                    oldestUnprotectedTs = peer.verifiedAtMs
                    oldestUnprotectedKey = key
                }
            }
        }
        val toEvict = oldestUnprotectedKey ?: oldestAnyKey
        if (toEvict != null) {
            entries.remove(toEvict)
        }
    }

    private fun isLowercaseHex(value: String, expectedLength: Int): Boolean {
        if (value.length != expectedLength) return false
        for (i in 0 until value.length) {
            val ch = value[i]
            val valid = ch in '0'..'9' || ch in 'a'..'f'
            if (!valid) return false
        }
        return true
    }

    companion object {
        const val DEFAULT_MAX_PEERS = 64
        const val DEFAULT_TTL_MS = 180_000L

        private const val PUBKEY_HEX_LEN = 64
        private const val PEER_ID_HEX_LEN = 16
    }
}
