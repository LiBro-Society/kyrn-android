package app.kyrn.nostr

data class OwnMadeList(
    val ids: List<String> = emptyList(),
    val relays: List<String> = emptyList()
)

object OwnInboxListLogic {
    enum class Action {
        PUBLISH,
        KEEP_MADE,
        FOREIGN,
        RETRY
    }

    fun decide(
        made: OwnMadeList,
        inbox: Collection<String>,
        lookup: DmInboxLookup,
        knownSets: Collection<Collection<String>>
    ): Action = when (lookup) {
        DmInboxLookup.Failed -> Action.RETRY
        DmInboxLookup.None -> Action.PUBLISH
        is DmInboxLookup.Found -> {
            val id = lookup.eventId.trim().lowercase()
            val found = relaySet(lookup.relays)
            val ours = id.isNotEmpty() && (id in made.ids || (lookup.complete && isKnownSet(found, inbox, knownSets)))
            when {
                !ours -> Action.FOREIGN
                found == relaySet(inbox) -> Action.KEEP_MADE
                else -> Action.PUBLISH
            }
        }
    }

    private fun isKnownSet(
        found: Set<String>,
        inbox: Collection<String>,
        knownSets: Collection<Collection<String>>
    ): Boolean = found.isNotEmpty() && (knownSets + listOf(inbox)).any { relaySet(it) == found }

    fun needsUpdate(made: OwnMadeList, inbox: Collection<String>): Boolean =
        made.ids.isNotEmpty() && relaySet(made.relays) != relaySet(inbox)

    private fun relaySet(relays: Collection<String>): Set<String> =
        relays.mapNotNull(Nip17InboxRelays::normalizeRelayUrl).toSet()
}
