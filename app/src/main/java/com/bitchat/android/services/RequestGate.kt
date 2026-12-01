package com.bitchat.android.services

/**
 * While a conversation is a message request (you do not follow the sender and never wrote to them) no read
 * receipt goes out, on either route. Keys are lower case: conversation ids, mesh peer ids, Noise key hex,
 * Nostr aliases and Nostr public keys.
 *
 * When the app attaches its live allowlist predicate ([setLiveAllowPredicate]), [blocksReceipt] fails
 * closed on cold/race paths: any sender not explicitly allowed (followed, accepted, or already written to)
 * is blocked even before the Requests UI composes.
 */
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
    }

    /** True when any of the ids belongs to a request conversation (or fails closed when allowlist is active). */
    fun blocksReceipt(vararg ids: String?): Boolean {
        val norm = ids.mapNotNull { it?.trim()?.lowercase()?.takeIf { s -> s.isNotEmpty() } }
        if (norm.isEmpty()) return liveAllowPredicate != null
        val blocked = requestKeys
        if (blocked.isNotEmpty() && norm.any { it in blocked }) return true
        val allowCheck = liveAllowPredicate ?: return false
        return !allowCheck(norm)
    }
}
