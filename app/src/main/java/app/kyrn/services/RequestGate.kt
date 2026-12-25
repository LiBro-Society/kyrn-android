package app.kyrn.services

object RequestGate {
    @Volatile
    private var requestKeys: Set<String> = emptySet()

    @Volatile
    private var allowedInboxKeys: Set<String> = emptySet()

    @Volatile
    private var liveAllowPredicate: ((Collection<String>) -> Boolean)? = null

    fun update(keys: Collection<String>) {
        requestKeys = keys.mapTo(HashSet()) { it.lowercase() }
    }

    fun updateAllowed(keys: Collection<String>) {
        allowedInboxKeys = keys.mapTo(HashSet()) { it.lowercase() }
    }

    fun setLiveAllowPredicate(predicate: ((Collection<String>) -> Boolean)?) {
        liveAllowPredicate = predicate
    }

    fun isExplicitlyAllowed(normalizedIds: Collection<String>): Boolean {
        val allowed = allowedInboxKeys
        if (allowed.isEmpty()) return false
        return normalizedIds.any { it in allowed }
    }

    fun clear() {
        requestKeys = emptySet()
        allowedInboxKeys = emptySet()
        liveAllowPredicate = null
    }

    fun blocksReceipt(vararg ids: String?): Boolean {
        val norm = ids.mapNotNull { it?.trim()?.lowercase()?.takeIf { s -> s.isNotEmpty() } }
        if (norm.isEmpty()) return true
        val blocked = requestKeys
        if (blocked.isNotEmpty() && norm.any { it in blocked }) return true
        val allowCheck = liveAllowPredicate ?: return !isExplicitlyAllowed(norm)
        return !allowCheck(norm)
    }
}
