package app.kyrn.nostr

object RelayListConfig {
    val SIGNER_PUBKEYS: List<String> = listOf("a9b3ba34682f942d5cde39823172df3bc527976721990bf4b69702d590e13437")

    const val FLOOR_RELAY = "wss://relay.kyrn.app"

    const val MIN_CREATED_AT: Long = 1_796_860_800L

    const val FETCH_INTERVAL_MS: Long = 24L * 60 * 60 * 1000

    const val FETCH_TIMEOUT_MS: Long = 8_000L

    const val FETCH_MIN_RELAYS: Int = 3

    const val FETCH_WAIT_FOR_RELAYS_MS: Long = 10_000L
}
