package app.kyrn.shell

enum class DmRoute { MESH, NOSTR }

data class DmMessage(
    val id: String,
    val timeMs: Long,
    val fromMe: Boolean,
    val text: String,
    val route: DmRoute,
    val delivered: Boolean = false,
    val sentToRelay: Boolean = false,
    val forwardSecret: Boolean = true,
    val isPaymentSummary: Boolean = false,
    val localImagePath: String? = null,
    val transferSent: Int? = null,
    val transferTotal: Int? = null,
    val transferFailed: Boolean = false
)

data class DmConversationInput(
    val key: String,
    val accountPubkey: String?,
    val noiseFingerprint: String?,
    val nickname: String?,
    val aliases: Set<String>,
    val messages: List<DmMessage>
)

data class MergedConversation(
    val id: String,
    val accountPubkey: String?,
    val nickname: String?,
    val aliases: Set<String>,
    val messages: List<DmMessage>
) {
    val lastTimeMs: Long get() = messages.lastOrNull()?.timeMs ?: 0L
}

enum class OutStatus { DELIVERED, DELIVERED_NEARBY, VIA_NEARBY, ON_ITS_WAY, WAITING }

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

object InboxLogic {
    fun idFor(i: DmConversationInput): String = when {
        i.accountPubkey != null -> "acct:" + i.accountPubkey.lowercase()
        i.noiseFingerprint != null -> "fp:" + i.noiseFingerprint.lowercase()
        else -> "key:" + i.key
    }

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

    fun isRequest(conv: MergedConversation, follows: Set<String>, accepted: Set<String>): Boolean {
        if (conv.id in accepted) return false
        if (conv.messages.any { it.fromMe }) return false
        val followed = conv.accountPubkey != null && conv.accountPubkey.lowercase() in follows.map { it.lowercase() }.toSet()
        return !followed
    }

    fun split(all: List<MergedConversation>, follows: Set<String>, accepted: Set<String>): Pair<List<MergedConversation>, List<MergedConversation>> {
        val (requests, inbox) = all.partition { isRequest(it, follows, accepted) }
        return inbox to requests
    }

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

    fun preview(
        conv: MergedConversation,
        photoLabel: String = "Photo",
        videoLabel: String = "Video"
    ): String {
        val last = conv.messages.lastOrNull() ?: return ""
        if (last.localImagePath != null) return photoLabel
        val media = app.kyrn.feed.media.NoteMediaExtractor.extract(last.text)
        if (media.text.isNotBlank()) return media.text
        if (media.video != null) return videoLabel
        if (media.pictures.isNotEmpty()) return photoLabel
        return last.text
    }
}
