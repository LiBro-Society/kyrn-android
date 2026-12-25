package app.kyrn.kaspa.core

import java.util.concurrent.ConcurrentHashMap

object LocalKaspaAddress {
    @Volatile
    var value: String? = null
        set(v) {
            field = v?.takeIf { KaspaAddress.isValid(it) }
        }
}

interface KaspaPinStore {
    fun get(peerID: String): String?
    fun put(peerID: String, address: String)
    fun clear()
}

object KaspaPeerDirectory {
    private val current = ConcurrentHashMap<String, String>()

    @Volatile
    var pinStore: KaspaPinStore? = null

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

    fun acceptCurrent(peerID: String) {
        current[peerID]?.let { pinStore?.put(peerID, it) }
    }

    fun clearMemory() = current.clear()
}
