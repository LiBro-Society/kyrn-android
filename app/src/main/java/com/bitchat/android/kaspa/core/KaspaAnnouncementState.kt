package com.bitchat.android.kaspa.core

import java.util.concurrent.ConcurrentHashMap

/**
 * The address this device announces to peers. It is non-null only while the user has saved an
 * address AND switched sharing on; null means nothing is announced.
 */
object LocalKaspaAddress {
    @Volatile
    var value: String? = null
        set(v) {
            field = v?.takeIf { KaspaAddress.isValid(it) }
        }
}

/** Persistent record of the first (or user-accepted) address seen per peer. Android implements it. */
interface KaspaPinStore {
    fun get(peerID: String): String?
    fun put(peerID: String, address: String)
    fun clear()
}

/**
 * Kaspa addresses learned from signature-verified announcements, by mesh peer ID (derived from
 * that peer's Noise key, so it follows the key, not the nickname). The current address lives in
 * memory; the first address seen per peer is pinned in [pinStore] and survives restarts. If a peer
 * later announces a different address, [addressChanged] is true until the user accepts it.
 */
object KaspaPeerDirectory {
    private val current = ConcurrentHashMap<String, String>()

    @Volatile
    var pinStore: KaspaPinStore? = null

    /** Call only for announcements whose signature and sender binding were verified. */
    fun record(peerID: String, address: String?) {
        val valid = address?.takeIf { KaspaAddress.isValid(it) }
        if (valid == null) {
            current.remove(peerID)
            return
        }
        current[peerID] = valid
        val store = pinStore
        if (store != null && store.get(peerID) == null) store.put(peerID, valid)
    }

    fun addressFor(peerID: String): String? = current[peerID]

    fun addressChanged(peerID: String): Boolean {
        val now = current[peerID] ?: return false
        val pinned = pinStore?.get(peerID) ?: return false
        return pinned != now
    }

    /** The user chose to trust the peer's new address. */
    fun acceptCurrent(peerID: String) {
        current[peerID]?.let { pinStore?.put(peerID, it) }
    }

    fun clearMemory() = current.clear()
}
