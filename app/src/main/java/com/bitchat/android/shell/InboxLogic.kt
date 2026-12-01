package com.bitchat.android.shell

/** Which route carried a message. Only used to explain a status; conversations never show routes. */
enum class DmRoute { MESH, NOSTR }

/** One direct message as the inbox sees it. [timeMs] is the message time; [id] is unique across routes. */
data class DmMessage(
    val id: String,
    val timeMs: Long,
    val fromMe: Boolean,
    val text: String,
    val route: DmRoute,
    /** The other side confirmed delivery (or reading). */
    val delivered: Boolean = false,
    /** A relay accepted the event (internet route), no delivery confirmation yet. */
    val sentToRelay: Boolean = false,
    /** False when a courier carried it with a static key (shown only in message details). */
    val forwardSecret: Boolean = true,
    /** True for synthetic inbox-preview entries generated from [ChatPaymentStore]. */
    val isPaymentSummary: Boolean = false,
    /** App-private local file path for an offline mesh photo message (never shown as raw text). */
    val localImagePath: String? = null,
    /** In-flight transfer progress counts when sending a local media attachment. */
    val transferSent: Int? = null,
    val transferTotal: Int? = null,
    /** True when sending this local media attachment failed and can be retried. */
    val transferFailed: Boolean = false
)

/**
 * One stored conversation before merging: its key (a mesh peer id, a contact id or a Nostr alias), the account
 * key it is bound to (0xE2/0xE3 binding, or the Nostr key of a NIP-17 chat), the Noise fingerprint of a mesh peer,
 * and the keys that point at it.
 */
data class DmConversationInput(
    val key: String,
    val accountPubkey: String?,
    val noiseFingerprint: String?,
    val nickname: String?,
    val aliases: Set<String>,
    val messages: List<DmMessage>
)

/** A conversation after merging. [id] is stable across restarts: `acct:<pubkey>`, `fp:<fingerprint>` or `key:<key>`. */
data class MergedConversation(
    val id: String,
    val accountPubkey: String?,
    val nickname: String?,
    val aliases: Set<String>,
    val messages: List<DmMessage>
) {
    val lastTimeMs: Long get() = messages.lastOrNull()?.timeMs ?: 0L
}

/** The five status texts under your own messages. */
enum class OutStatus { DELIVERED, DELIVERED_NEARBY, VIA_NEARBY, ON_ITS_WAY, WAITING }

/**
 * Which account a stored conversation may be joined to. Only proof counts: the signed NIP-17 sender (a Nostr chat),
 * a live verified nearby binding, or a stored verified binding (0xE2/0xE3 checked against the peer's mesh keys).
 * What a peer merely claims (favorites, a [FAVORITED] npub) is never an input here.
 */
object InboxIdentity {
    private val HEX64 = Regex("^[0-9a-f]{64}$")

    fun accountFor(
        nostrAliasPubkey: String?,
        signedSenderPubkey: String?,
        liveVerifiedBinding: String?,
        storedVerifiedBinding: String?
    ): String? =
        (nostrAliasPubkey ?: signedSenderPubkey ?: liveVerifiedBinding ?: storedVerifiedBinding)
            ?.lowercase()?.takeIf { HEX64.matches(it) }
}

/** Pure rules of the inbox: merging, the request rule and the status line. */
object InboxLogic {
    fun idFor(i: DmConversationInput): String = when {
        i.accountPubkey != null -> "acct:" + i.accountPubkey.lowercase()
        i.noiseFingerprint != null -> "fp:" + i.noiseFingerprint.lowercase()
        else -> "key:" + i.key
    }

    /**
     * One conversation per person, whatever the route: stored chats bound to the same account key become one.
     * A stock peer with no binding keeps its own conversation (by Noise fingerprint). The timeline holds both
     * histories ordered by time and each message once (same id).
     */
    fun merge(inputs: List<DmConversationInput>): List<MergedConversation> {
        val groups = LinkedHashMap<String, MutableList<DmConversationInput>>()
        for (i in inputs) groups.getOrPut(idFor(i)) { ArrayList() }.add(i)
        return groups.map { (id, list) ->
            val timeline = list.flatMap { it.messages }
                .distinctBy { it.id }
                .sortedWith(compareBy<DmMessage> { it.timeMs }.thenBy { it.id })
            MergedConversation(
                id = id,
                accountPubkey = list.firstNotNullOfOrNull { it.accountPubkey }?.lowercase(),
                nickname = list.firstNotNullOfOrNull { it.nickname?.takeIf(String::isNotBlank) },
                aliases = list.flatMapTo(LinkedHashSet()) { it.aliases + it.key },
                messages = timeline
            )
        }.filter { it.messages.isNotEmpty() }.sortedByDescending { it.lastTimeMs }
    }

    /**
     * A conversation is a request when you do not follow the sender and have never written to them, and you
     * have not accepted it. [accepted] holds conversation ids moved to the inbox by the user.
     */
    fun isRequest(conv: MergedConversation, follows: Set<String>, accepted: Set<String>): Boolean {
        if (conv.id in accepted) return false
        if (conv.messages.any { it.fromMe }) return false
        val followed = conv.accountPubkey != null && conv.accountPubkey.lowercase() in follows.map { it.lowercase() }.toSet()
        return !followed
    }

    /** Splits merged conversations into the inbox and the requests. */
    fun split(all: List<MergedConversation>, follows: Set<String>, accepted: Set<String>): Pair<List<MergedConversation>, List<MergedConversation>> {
        val (requests, inbox) = all.partition { isRequest(it, follows, accepted) }
        return inbox to requests
    }

    /**
     * The one-line status under one of your own messages.
     * - delivered and the person is on a nearby link: "Delivered · nearby"; otherwise "Delivered"
     * - not delivered, handed to a nearby phone that has the internet: "Sent through a nearby phone"
     * - not delivered, a courier carries it: "On its way · a nearby phone is carrying it"
     * - a relay has it: "Delivered" (it is out of this phone)
     * - nothing has taken it yet: "Waiting · goes out when a connection appears"
     */
    fun status(
        message: DmMessage,
        personNearby: Boolean,
        viaNearbyPhone: Boolean,
        carriedByCourier: Boolean
    ): OutStatus = when {
        message.delivered -> if (personNearby) OutStatus.DELIVERED_NEARBY else OutStatus.DELIVERED
        viaNearbyPhone -> OutStatus.VIA_NEARBY
        carriedByCourier -> OutStatus.ON_ITS_WAY
        message.sentToRelay -> OutStatus.DELIVERED
        else -> OutStatus.WAITING
    }

    /** The newest message of the other side, as the preview line of the list. */
    fun preview(conv: MergedConversation, photoLabel: String = "Photo"): String {
        val last = conv.messages.lastOrNull() ?: return ""
        if (last.localImagePath != null) return photoLabel
        return last.text
    }
}
