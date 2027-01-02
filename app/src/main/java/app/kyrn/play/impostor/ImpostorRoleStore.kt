package app.kyrn.play.impostor

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

class ImpostorRoleStore {
    private val lock = Any()

    private val rolesByOwner = HashMap<String, LinkedHashMap<String, ImpostorPrivateRole>>()
    private val hostSecretsByOwner = HashMap<String, LinkedHashMap<String, HostDealSecret>>()

    private val _roles = MutableStateFlow<Map<String, ImpostorPrivateRole>>(emptyMap())
    val roles: StateFlow<Map<String, ImpostorPrivateRole>> = _roles.asStateFlow()

    fun storeRole(ownerPubkey: String, role: ImpostorPrivateRole): Boolean = synchronized(lock) {
        val owner = normalizeOwner(ownerPubkey) ?: return@synchronized false
        val key = entryKey(role.sessionId, role.round)
        val map = rolesByOwner.getOrPut(owner) { LinkedHashMap() }
        if (map.containsKey(key)) return@synchronized false
        while (map.size >= MAX_ENTRIES_PER_OWNER) {
            val oldest = map.keys.firstOrNull() ?: break
            map.remove(oldest)
        }
        map[key] = role
        publishRolesLocked()
        true
    }

    fun getRole(ownerPubkey: String, sessionId: String, round: Int): ImpostorPrivateRole? =
        synchronized(lock) {
            val owner = normalizeOwner(ownerPubkey) ?: return@synchronized null
            val sid = sessionId.trim().lowercase()
            if (!ImpostorProtocol.SID32.matches(sid) || round < 1) return@synchronized null
            rolesByOwner[owner]?.get(entryKey(sid, round))
        }

    fun hasRole(ownerPubkey: String, sessionId: String, round: Int): Boolean =
        getRole(ownerPubkey, sessionId, round) != null

    fun storeHostSecret(ownerPubkey: String, secret: HostDealSecret): Boolean = synchronized(lock) {
        val owner = normalizeOwner(ownerPubkey) ?: return@synchronized false
        val key = entryKey(secret.sessionId, secret.round)
        val map = hostSecretsByOwner.getOrPut(owner) { LinkedHashMap() }
        if (map.containsKey(key)) return@synchronized false
        while (map.size >= MAX_ENTRIES_PER_OWNER) {
            val oldest = map.keys.firstOrNull() ?: break
            map.remove(oldest)
        }
        map[key] = secret
        true
    }

    fun getHostSecret(ownerPubkey: String, sessionId: String, round: Int): HostDealSecret? =
        synchronized(lock) {
            val owner = normalizeOwner(ownerPubkey) ?: return@synchronized null
            val sid = sessionId.trim().lowercase()
            if (!ImpostorProtocol.SID32.matches(sid) || round < 1) return@synchronized null
            hostSecretsByOwner[owner]?.get(entryKey(sid, round))
        }

    fun rolesForOwner(ownerPubkey: String): Map<String, ImpostorPrivateRole> = synchronized(lock) {
        val owner = normalizeOwner(ownerPubkey) ?: return@synchronized emptyMap()
        rolesByOwner[owner]?.toMap().orEmpty()
    }

    fun clearBleRooms(bleSessionIds: Set<String>) = synchronized(lock) {
        if (bleSessionIds.isEmpty()) return@synchronized
        val targets = bleSessionIds.asSequence()
            .map { it.trim().lowercase() }
            .filter { ImpostorProtocol.SID32.matches(it) }
            .toSet()
        if (targets.isEmpty()) return@synchronized
        var changed = false
        rolesByOwner.values.forEach { map ->
            val it = map.entries.iterator()
            while (it.hasNext()) {
                if (it.next().value.sessionId in targets) {
                    it.remove()
                    changed = true
                }
            }
        }
        hostSecretsByOwner.values.forEach { map ->
            val it = map.entries.iterator()
            while (it.hasNext()) {
                if (it.next().value.sessionId in targets) {
                    it.remove()
                }
            }
        }
        if (changed) {
            publishRolesLocked()
        }
    }

    fun clearOtherOwners(keepOwnerPubkey: String) = synchronized(lock) {
        val keep = normalizeOwner(keepOwnerPubkey)
        if (keep == null) {
            rolesByOwner.clear()
            hostSecretsByOwner.clear()
            _roles.value = emptyMap()
            return@synchronized
        }
        rolesByOwner.keys.retainAll(setOf(keep))
        hostSecretsByOwner.keys.retainAll(setOf(keep))
        publishRolesLocked()
    }

    fun wipe() = synchronized(lock) {
        rolesByOwner.clear()
        hostSecretsByOwner.clear()
        _roles.value = emptyMap()
    }

    private fun publishRolesLocked() {
        val out = LinkedHashMap<String, ImpostorPrivateRole>()
        for ((owner, map) in rolesByOwner) {
            for ((k, role) in map) {
                out["$owner:$k"] = role
            }
        }
        _roles.value = out
    }

    private fun entryKey(sessionId: String, round: Int): String = "$sessionId:$round"

    private fun normalizeOwner(raw: String?): String? {
        val norm = raw?.trim()?.lowercase() ?: return null
        return if (ImpostorProtocol.HEX64.matches(norm)) norm else null
    }

    companion object {
        const val MAX_ENTRIES_PER_OWNER = 16

        fun flowKey(ownerPubkey: String, sessionId: String, round: Int): String =
            "${ownerPubkey.trim().lowercase()}:${sessionId.trim().lowercase()}:$round"
    }
}
