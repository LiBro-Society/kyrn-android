package app.kyrn.nostr

import com.google.gson.Gson
import com.google.gson.GsonBuilder
import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonSerializationContext
import com.google.gson.JsonSerializer
import com.google.gson.Strictness
import com.google.gson.annotations.SerializedName
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import java.io.StringReader
import java.lang.reflect.Type
import java.math.BigDecimal
import java.math.BigInteger
import kotlin.math.floor

private val HEX_ALPHABET = "0123456789abcdef".toCharArray()
private val LOWER_HEX64 = Regex("^[0-9a-f]{64}$")
private val LOWER_HEX128 = Regex("^[0-9a-f]{128}$")
private val PLAIN_UINT = Regex("^(0|[1-9][0-9]{0,9})$")

private fun asciiHexNibble(c: Char): Int = when (c) {
    in '0'..'9' -> c - '0'
    in 'a'..'f' -> c - 'a' + 10
    in 'A'..'F' -> c - 'A' + 10
    else -> -1
}

fun String.hexToByteArray(): ByteArray {
    require(length % 2 == 0) { "Hex string must have even length" }
    val out = ByteArray(length / 2)
    for (i in out.indices) {
        val hi = asciiHexNibble(this[i * 2])
        val lo = asciiHexNibble(this[i * 2 + 1])
        if (hi < 0 || lo < 0) {
            out.fill(0)
            throw IllegalArgumentException("Invalid hex character at index ${i * 2}")
        }
        out[i] = ((hi shl 4) or lo).toByte()
    }
    return out
}

fun ByteArray.toHexString(): String {
    val chars = CharArray(size * 2)
    for (i in indices) {
        val v = this[i].toInt() and 0xFF
        chars[i * 2] = HEX_ALPHABET[v ushr 4]
        chars[i * 2 + 1] = HEX_ALPHABET[v and 0x0F]
    }
    return String(chars)
}

object NostrKind {
    const val METADATA = 0
    const val TEXT_NOTE = 1
    const val CONTACTS = 3
    const val DELETION = 5
    const val REPOST = 6
    const val REACTION = 7
    const val SEAL = 13
    const val DIRECT_MESSAGE = 14
    const val FILE_MESSAGE = 15
    const val GENERIC_REPOST = 16
    const val GIFT_WRAP = 1059
    const val COURIER_DROP = 1401
    const val KASPA_TIP_RECEIPT = 9736
    const val BASE_TIP_RECEIPT = 9737
    const val RELAY_LIST = 10002
    const val DM_RELAY_LIST = 10050
    const val EPHEMERAL_EVENT = 20000
    const val GEOHASH_PRESENCE = 20001
    const val FOLLOW_PACK = 39089
}

object NostrWireModel {
    const val MAX_EVENT_JSON_BYTES = 512 * 1024
    const val MAX_CONTENT_CHARS = 512 * 1024
    const val MAX_TAG_ITEMS = 16
    const val DEFAULT_MAX_TAGS = 256
    const val EXTENDED_MAX_TAGS = 2_000
    const val MAX_KIND = 65_535
    private const val MAX_SKIP_DEPTH = 16
    private const val MAX_SKIP_TOKENS = 4_096

    private val eventGson: Gson = GsonBuilder().disableHtmlEscaping().create()

    fun maxTagsForKind(kind: Int): Int =
        if (kind == NostrKind.CONTACTS || kind == NostrKind.FOLLOW_PACK) EXTENDED_MAX_TAGS else DEFAULT_MAX_TAGS

    fun parseEventStrict(json: String, requireSignature: Boolean = false): NostrEvent? {
        if (json.isEmpty() || json.length > MAX_EVENT_JSON_BYTES) return null
        if (json.toByteArray(Charsets.UTF_8).size > MAX_EVENT_JSON_BYTES) return null

        return try {
            val reader = JsonReader(StringReader(json))
            reader.strictness = Strictness.STRICT
            val event = readEventObjectStrict(reader, requireSignature) ?: return null
            if (reader.peek() != JsonToken.END_DOCUMENT) return null
            event
        } catch (_: Exception) {
            null
        } catch (_: StackOverflowError) {
            null
        }
    }

    internal fun readEventObjectStrict(reader: JsonReader, requireSignature: Boolean = false): NostrEvent? {
        if (reader.peek() != JsonToken.BEGIN_OBJECT) return null
        reader.beginObject()

        val seenKeys = HashSet<String>(12)
        var id: String? = null
        var hasId = false
        var pubkey: String? = null
        var createdAt: Int? = null
        var kind: Int? = null
        var tags: List<List<String>>? = null
        var content: String? = null
        var sig: String? = null

        while (reader.hasNext()) {
            val key = reader.nextName()
            if (!seenKeys.add(key)) return null

            when (key) {
                "id" -> {
                    if (reader.peek() != JsonToken.STRING) return null
                    val value = reader.nextString()
                    if (!LOWER_HEX64.matches(value)) return null
                    id = value
                    hasId = true
                }
                "pubkey" -> {
                    if (reader.peek() != JsonToken.STRING) return null
                    val value = reader.nextString()
                    if (!LOWER_HEX64.matches(value)) return null
                    pubkey = value
                }
                "created_at" -> {
                    createdAt = readStrictNonNegativeInt(reader, Int.MAX_VALUE) ?: return null
                }
                "kind" -> {
                    kind = readStrictNonNegativeInt(reader, MAX_KIND) ?: return null
                }
                "tags" -> {
                    tags = readStrictTags(reader) ?: return null
                }
                "content" -> {
                    if (reader.peek() != JsonToken.STRING) return null
                    val value = reader.nextString()
                    if (value.length > MAX_CONTENT_CHARS) return null
                    content = value
                }
                "sig" -> {
                    when (reader.peek()) {
                        JsonToken.NULL -> {
                            reader.nextNull()
                            sig = null
                        }
                        JsonToken.STRING -> {
                            val value = reader.nextString()
                            if (!LOWER_HEX128.matches(value)) return null
                            sig = value
                        }
                        else -> return null
                    }
                }
                else -> {
                    if (!skipValueBounded(reader)) return null
                }
            }
        }
        reader.endObject()

        val finalPubkey = pubkey ?: return null
        val finalCreatedAt = createdAt ?: return null
        val finalKind = kind ?: return null
        val finalTags = tags ?: return null
        val finalContent = content ?: return null

        if (finalTags.size > maxTagsForKind(finalKind)) return null

        val event = NostrEvent(
            id = id ?: "",
            pubkey = finalPubkey,
            createdAt = finalCreatedAt,
            kind = finalKind,
            tags = finalTags,
            content = finalContent,
            sig = sig
        )
        if (requireSignature) {
            if (!hasId || sig == null || !event.isValidSignature()) return null
        }
        return event
    }

    fun parseVerifiedEventStrict(json: String): NostrEvent? =
        parseEventStrict(json, requireSignature = true)

    internal fun serializeEvent(event: NostrEvent): String = eventGson.toJson(event)

    private fun readStrictNonNegativeInt(reader: JsonReader, maxValue: Int): Int? {
        if (reader.peek() != JsonToken.NUMBER) return null
        val raw = reader.nextString()
        if (!PLAIN_UINT.matches(raw)) return null
        val parsed = raw.toLongOrNull() ?: return null
        if (parsed < 0L || parsed > maxValue.toLong()) return null
        return parsed.toInt()
    }

    private fun readStrictTags(reader: JsonReader): List<List<String>>? {
        if (reader.peek() != JsonToken.BEGIN_ARRAY) return null
        reader.beginArray()
        val outer = ArrayList<List<String>>()
        while (reader.hasNext()) {
            if (outer.size >= EXTENDED_MAX_TAGS) return null
            if (reader.peek() != JsonToken.BEGIN_ARRAY) return null
            reader.beginArray()
            val inner = ArrayList<String>()
            while (reader.hasNext()) {
                if (inner.size >= MAX_TAG_ITEMS) return null
                if (reader.peek() != JsonToken.STRING) return null
                inner.add(reader.nextString())
            }
            reader.endArray()
            outer.add(inner)
        }
        reader.endArray()
        return outer
    }

    internal fun skipValueBounded(reader: JsonReader): Boolean {
        val stack = ArrayDeque<Boolean>()
        var tokens = 0
        while (true) {
            if (++tokens > MAX_SKIP_TOKENS) return false
            if (stack.isNotEmpty() && stack.last()) {
                if (reader.hasNext()) {
                    reader.nextName()
                } else {
                    reader.endObject()
                    stack.removeLast()
                    if (stack.isEmpty()) return true
                    continue
                }
            } else if (stack.isNotEmpty() && !stack.last()) {
                if (!reader.hasNext()) {
                    reader.endArray()
                    stack.removeLast()
                    if (stack.isEmpty()) return true
                    continue
                }
            }

            when (reader.peek()) {
                JsonToken.BEGIN_OBJECT -> {
                    if (stack.size >= MAX_SKIP_DEPTH) return false
                    reader.beginObject()
                    stack.addLast(true)
                }
                JsonToken.BEGIN_ARRAY -> {
                    if (stack.size >= MAX_SKIP_DEPTH) return false
                    reader.beginArray()
                    stack.addLast(false)
                }
                JsonToken.STRING -> reader.nextString()
                JsonToken.NUMBER -> reader.nextString()
                JsonToken.BOOLEAN -> reader.nextBoolean()
                JsonToken.NULL -> reader.nextNull()
                else -> return false
            }
            if (stack.isEmpty()) return true
        }
    }
}

data class NostrEvent(
    @SerializedName("id") var id: String = "",
    @SerializedName("pubkey") val pubkey: String,
    @SerializedName("created_at") val createdAt: Int,
    @SerializedName("kind") val kind: Int,
    @SerializedName("tags") val tags: List<List<String>>,
    @SerializedName("content") val content: String,
    @SerializedName("sig") var sig: String? = null
) {
    fun sign(privateKeyHex: String): NostrEvent {
        val hash = NostrKeyCrypto.computeEventIdHash(pubkey, createdAt, kind, tags, content)
        val signatureHex = NostrKeyCrypto.schnorrSign(hash, privateKeyHex)
        return copy(id = hash.toHexString(), sig = signatureHex)
    }

    internal fun signWithKeyBytes(privateKeyBytes: ByteArray): NostrEvent {
        val hash = NostrKeyCrypto.computeEventIdHash(pubkey, createdAt, kind, tags, content)
        val signatureHex = NostrKeyCrypto.schnorrSignBytes(hash, privateKeyBytes).toHexString()
        return copy(id = hash.toHexString(), sig = signatureHex)
    }

    fun computeEventIdHex(): String =
        NostrKeyCrypto.computeEventIdHash(pubkey, createdAt, kind, tags, content).toHexString()

    fun toJsonString(): String = NostrWireModel.serializeEvent(this)

    fun isValidSignature(): Boolean {
        val signatureHex = sig ?: return false
        if (!LOWER_HEX64.matches(id) || !LOWER_HEX64.matches(pubkey) || !LOWER_HEX128.matches(signatureHex)) {
            return false
        }
        return try {
            val hash = NostrKeyCrypto.computeEventIdHash(pubkey, createdAt, kind, tags, content)
            if (hash.toHexString() != id) return false
            NostrKeyCrypto.schnorrVerify(hash, signatureHex, pubkey)
        } catch (_: Exception) {
            false
        }
    }

    fun isValid(): Boolean =
        kind in 0..NostrWireModel.MAX_KIND &&
            createdAt >= 0 &&
            isValidSignature()

    companion object {
        private val HEX64_ANY_CASE = Regex("^[0-9a-fA-F]{64}$")

        private fun nowSeconds(): Int = (System.currentTimeMillis() / 1000L).toInt()

        fun fromJson(json: Map<String, Any>): NostrEvent? = try {
            val id = if (!json.containsKey("id")) {
                ""
            } else {
                val rawId = json["id"] as? String ?: return null
                if (!LOWER_HEX64.matches(rawId)) return null
                rawId
            }
            val pubkey = (json["pubkey"] as? String)?.takeIf { LOWER_HEX64.matches(it) } ?: return null
            val createdAt = parseIntegralNonNegativeInt(json["created_at"], Int.MAX_VALUE) ?: return null
            val kind = parseIntegralNonNegativeInt(json["kind"], NostrWireModel.MAX_KIND) ?: return null
            val content = (json["content"] as? String)?.takeIf {
                it.length <= NostrWireModel.MAX_CONTENT_CHARS
            } ?: return null
            val sig = when (val rawSig = json["sig"]) {
                null -> null
                is String -> {
                    if (!LOWER_HEX128.matches(rawSig)) return null
                    rawSig
                }
                else -> return null
            }

            val rawTags = json["tags"] as? List<*> ?: return null
            if (rawTags.size > NostrWireModel.maxTagsForKind(kind)) return null

            var approxBytes = id.length + pubkey.length + (sig?.length ?: 0) +
                content.toByteArray(Charsets.UTF_8).size + 64
            if (approxBytes > NostrWireModel.MAX_EVENT_JSON_BYTES) return null

            val tags = ArrayList<List<String>>(rawTags.size)
            for (rawTag in rawTags) {
                val rawItems = rawTag as? List<*> ?: return null
                if (rawItems.size > NostrWireModel.MAX_TAG_ITEMS) return null
                val items = ArrayList<String>(rawItems.size)
                for (rawItem in rawItems) {
                    val item = rawItem as? String ?: return null
                    approxBytes += item.toByteArray(Charsets.UTF_8).size + 4
                    if (approxBytes > NostrWireModel.MAX_EVENT_JSON_BYTES) return null
                    items.add(item)
                }
                tags.add(items)
            }

            val event = NostrEvent(
                id = id,
                pubkey = pubkey,
                createdAt = createdAt,
                kind = kind,
                tags = tags,
                content = content,
                sig = sig
            )
            if (event.toJsonString().toByteArray(Charsets.UTF_8).size > NostrWireModel.MAX_EVENT_JSON_BYTES) {
                return null
            }
            event
        } catch (_: Exception) {
            null
        }

        private fun parseIntegralNonNegativeInt(raw: Any?, maxValue: Int): Int? = when (raw) {
            is Int -> raw.takeIf { it in 0..maxValue }
            is Long -> raw.takeIf { it in 0L..maxValue.toLong() }?.toInt()
            is Short -> raw.toInt().takeIf { it in 0..maxValue }
            is Byte -> raw.toInt().takeIf { it in 0..maxValue }
            is BigInteger -> {
                if (raw >= BigInteger.ZERO && raw <= BigInteger.valueOf(maxValue.toLong())) raw.toInt() else null
            }
            is BigDecimal -> {
                if (raw.compareTo(BigDecimal.ZERO) < 0 || raw.compareTo(BigDecimal.valueOf(maxValue.toLong())) > 0) {
                    null
                } else {
                    val stripped = raw.stripTrailingZeros()
                    if (stripped.scale() <= 0) {
                        stripped.toBigIntegerExact().toInt()
                    } else {
                        null
                    }
                }
            }
            is Double -> {
                if (!raw.isFinite() || raw < 0.0 || raw > maxValue.toDouble() || raw != floor(raw)) {
                    null
                } else {
                    raw.toInt()
                }
            }
            is Float -> {
                val d = raw.toDouble()
                if (!d.isFinite() || d < 0.0 || d > maxValue.toDouble() || d != floor(d)) {
                    null
                } else {
                    d.toInt()
                }
            }
            is Number -> {
                val d = raw.toDouble()
                if (!d.isFinite() || d < 0.0 || d > maxValue.toDouble() || d != floor(d)) {
                    null
                } else {
                    val l = raw.toLong()
                    if (l in 0L..maxValue.toLong() && l.toDouble() == d) l.toInt() else null
                }
            }
            else -> null
        }

        fun fromJsonString(jsonString: String): NostrEvent? =
            NostrWireModel.parseEventStrict(jsonString, requireSignature = false)

        fun createTextNote(
            content: String,
            publicKeyHex: String,
            privateKeyHex: String,
            tags: List<List<String>> = emptyList(),
            createdAt: Int = nowSeconds()
        ): NostrEvent = NostrEvent(
            pubkey = publicKeyHex,
            createdAt = createdAt,
            kind = NostrKind.TEXT_NOTE,
            tags = tags,
            content = content
        ).sign(privateKeyHex)

        fun createMetadata(
            metadata: String,
            publicKeyHex: String,
            privateKeyHex: String,
            createdAt: Int = nowSeconds()
        ): NostrEvent = NostrEvent(
            pubkey = publicKeyHex,
            createdAt = createdAt,
            kind = NostrKind.METADATA,
            tags = emptyList(),
            content = metadata
        ).sign(privateKeyHex)

        fun createReply(
            content: String,
            rootId: String,
            replyToId: String,
            replyToPubkey: String,
            publicKeyHex: String,
            privateKeyHex: String,
            createdAt: Int = nowSeconds(),
            extraTags: List<List<String>> = emptyList()
        ): NostrEvent {
            val threadTags = if (replyToId == rootId) {
                listOf(
                    listOf("e", rootId, "", "root"),
                    listOf("p", replyToPubkey)
                )
            } else {
                listOf(
                    listOf("e", rootId, "", "root"),
                    listOf("e", replyToId, "", "reply"),
                    listOf("p", replyToPubkey)
                )
            }
            return NostrEvent(
                pubkey = publicKeyHex,
                createdAt = createdAt,
                kind = NostrKind.TEXT_NOTE,
                tags = threadTags + extraTags,
                content = content
            ).sign(privateKeyHex)
        }

        fun createReaction(
            targetEventId: String,
            targetPubkey: String,
            emoji: String = "+",
            publicKeyHex: String,
            privateKeyHex: String,
            createdAt: Int = nowSeconds()
        ): NostrEvent = NostrEvent(
            pubkey = publicKeyHex,
            createdAt = createdAt,
            kind = NostrKind.REACTION,
            tags = listOf(listOf("e", targetEventId), listOf("p", targetPubkey)),
            content = emoji
        ).sign(privateKeyHex)

        fun createRepost(
            targetId: String,
            targetPubkey: String,
            rawEventJson: String = "",
            publicKeyHex: String,
            privateKeyHex: String,
            createdAt: Int = nowSeconds()
        ): NostrEvent = NostrEvent(
            pubkey = publicKeyHex,
            createdAt = createdAt,
            kind = NostrKind.REPOST,
            tags = listOf(listOf("e", targetId, ""), listOf("p", targetPubkey)),
            content = rawEventJson
        ).sign(privateKeyHex)

        fun createContactList(
            followedPubkeys: Collection<String>,
            publicKeyHex: String,
            privateKeyHex: String,
            createdAt: Int = nowSeconds(),
            baseEvent: NostrEvent? = null
        ): NostrEvent {
            val normalized = followedPubkeys
                .asSequence()
                .map { it.trim().lowercase() }
                .filter { HEX64_ANY_CASE.matches(it) }
                .distinct()
                .toList()
            val nonPTags = baseEvent?.tags?.filter { it.firstOrNull() != "p" }.orEmpty()
            val existingPTags = LinkedHashMap<String, List<String>>()
            baseEvent?.tags?.forEach { tag ->
                if (tag.size >= 2 && tag[0] == "p") {
                    val key = tag[1].trim().lowercase()
                    if (HEX64_ANY_CASE.matches(key) && !existingPTags.containsKey(key)) {
                        existingPTags[key] = tag
                    }
                }
            }
            val pTags = normalized.map { pk ->
                val existing = existingPTags[pk]
                if (existing != null && existing.size > 2) {
                    listOf("p", pk) + existing.drop(2)
                } else {
                    listOf("p", pk)
                }
            }
            val effectiveCreatedAt = if (baseEvent != null) {
                val nextTs = (baseEvent.createdAt.toLong() + 1L).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
                maxOf(createdAt, nextTs)
            } else {
                createdAt
            }
            return NostrEvent(
                pubkey = publicKeyHex,
                createdAt = effectiveCreatedAt,
                kind = NostrKind.CONTACTS,
                tags = nonPTags + pTags,
                content = baseEvent?.content ?: ""
            ).sign(privateKeyHex)
        }

        fun createDeletion(
            targetEventIds: Collection<String>,
            targetKind: Int? = null,
            reason: String = "",
            publicKeyHex: String,
            privateKeyHex: String,
            createdAt: Int = nowSeconds()
        ): NostrEvent {
            val tags = buildList {
                targetEventIds.asSequence()
                    .map { it.trim().lowercase() }
                    .filter { it.isNotEmpty() }
                    .distinct()
                    .forEach { id -> add(listOf("e", id)) }
                if (targetKind != null) {
                    add(listOf("k", targetKind.toString()))
                }
            }
            return NostrEvent(
                pubkey = publicKeyHex,
                createdAt = createdAt,
                kind = NostrKind.DELETION,
                tags = tags,
                content = reason
            ).sign(privateKeyHex)
        }

        fun createRelayList(
            entries: List<Pair<String, String?>>,
            publicKeyHex: String,
            privateKeyHex: String,
            createdAt: Int = nowSeconds()
        ): NostrEvent {
            val seen = HashSet<String>()
            val tags = buildList {
                for ((rawUrl, marker) in entries) {
                    val url = rawUrl.trim().trimEnd('/')
                    if (url.isEmpty() || !seen.add(url.lowercase())) continue
                    val cleanMarker = marker?.trim()?.lowercase()?.takeIf { it == "read" || it == "write" }
                    if (cleanMarker != null) {
                        add(listOf("r", url, cleanMarker))
                    } else {
                        add(listOf("r", url))
                    }
                }
            }
            return NostrEvent(
                pubkey = publicKeyHex,
                createdAt = createdAt,
                kind = NostrKind.RELAY_LIST,
                tags = tags,
                content = ""
            ).sign(privateKeyHex)
        }

        fun createKaspaTipReceipt(
            targetEventId: String?,
            recipientPubkey: String,
            address: String,
            amountSompi: Long?,
            txId: String? = null,
            note: String = "",
            publicKeyHex: String,
            privateKeyHex: String,
            createdAt: Int = nowSeconds(),
            kaspaSigHex: String? = null
        ): NostrEvent {
            val tags = buildList {
                if (!targetEventId.isNullOrBlank()) add(listOf("e", targetEventId))
                add(listOf("p", recipientPubkey))
                add(listOf("kaspa_addr", address))
                if (amountSompi != null && amountSompi > 0L) add(listOf("amount_sompi", amountSompi.toString()))
                if (!txId.isNullOrBlank()) add(listOf("txid", txId))
                if (!kaspaSigHex.isNullOrBlank()) add(listOf("kaspa_sig", kaspaSigHex))
            }
            return NostrEvent(
                pubkey = publicKeyHex,
                createdAt = createdAt,
                kind = NostrKind.KASPA_TIP_RECEIPT,
                tags = tags,
                content = note
            ).sign(privateKeyHex)
        }
    }
}

data class NostrFilter(
    val ids: List<String>? = null,
    val authors: List<String>? = null,
    val kinds: List<Int>? = null,
    val since: Int? = null,
    val until: Int? = null,
    val limit: Int? = null,
    private val tagFilters: Map<String, List<String>>? = null
) {
    fun matches(event: NostrEvent): Boolean {
        if (ids != null && event.id !in ids) return false
        if (authors != null && event.pubkey !in authors) return false
        if (kinds != null && event.kind !in kinds) return false
        if (since != null && event.createdAt < since) return false
        if (until != null && event.createdAt > until) return false
        if (tagFilters != null) {
            for ((tagName, requiredValues) in tagFilters) {
                val eventValues = event.tags
                    .asSequence()
                    .filter { it.size >= 2 && it[0] == tagName }
                    .map { it[1] }
                    .toSet()
                if (requiredValues.none { it in eventValues }) return false
            }
        }
        return true
    }

    fun getDebugDescription(): String {
        val parts = ArrayList<String>()
        kinds?.let { parts.add("kinds=$it") }
        authors?.let { parts.add("authors=${it.size}") }
        ids?.let { parts.add("ids=${it.size}") }
        since?.let { parts.add("since=$it") }
        until?.let { parts.add("until=$it") }
        limit?.let { parts.add("limit=$it") }
        tagFilters?.let { map ->
            for ((k, v) in map) {
                parts.add("#$k=${v.size}")
            }
        }
        return parts.joinToString(", ")
    }

    class FilterSerializer : JsonSerializer<NostrFilter> {
        override fun serialize(
            src: NostrFilter,
            typeOfSrc: Type,
            context: JsonSerializationContext
        ): JsonElement {
            val obj = JsonObject()
            src.ids?.let { obj.add("ids", stringArray(it)) }
            src.authors?.let { obj.add("authors", stringArray(it)) }
            src.kinds?.let { list ->
                val arr = JsonArray()
                list.forEach { arr.add(it) }
                obj.add("kinds", arr)
            }
            src.since?.let { obj.addProperty("since", it) }
            src.until?.let { obj.addProperty("until", it) }
            src.limit?.let { obj.addProperty("limit", it) }
            src.tagFilters?.forEach { (tagName, values) ->
                obj.add("#$tagName", stringArray(values))
            }
            return obj
        }

        private fun stringArray(values: List<String>): JsonArray =
            JsonArray().apply { values.forEach { add(it) } }
    }

    class Builder {
        private var ids: List<String>? = null
        private var authors: List<String>? = null
        private var kinds: List<Int>? = null
        private var since: Int? = null
        private var until: Int? = null
        private var limit: Int? = null
        private val tagFilters = LinkedHashMap<String, List<String>>()

        fun ids(vararg ids: String) = apply { this.ids = ids.toList() }
        fun authors(vararg authors: String) = apply { this.authors = authors.toList() }
        fun kinds(vararg kinds: Int) = apply { this.kinds = kinds.toList() }
        fun since(timestamp: Long) = apply { this.since = (timestamp / 1000L).toInt() }
        fun until(timestamp: Long) = apply { this.until = (timestamp / 1000L).toInt() }
        fun limit(count: Int) = apply { this.limit = count }
        fun tagP(vararg pubkeys: String) = apply { tagFilters["p"] = pubkeys.toList() }
        fun tagE(vararg eventIds: String) = apply { tagFilters["e"] = eventIds.toList() }
        fun tag(name: String, vararg values: String) = apply { tagFilters[name] = values.toList() }

        fun build(): NostrFilter = NostrFilter(
            ids = ids,
            authors = authors,
            kinds = kinds,
            since = since,
            until = until,
            limit = limit,
            tagFilters = tagFilters.takeIf { it.isNotEmpty() }?.toMap()
        )
    }

    companion object {
        fun giftWrapsFor(pubkey: String, since: Long? = null): NostrFilter = NostrFilter(
            kinds = listOf(NostrKind.GIFT_WRAP),
            since = since?.let { (it / 1000L).toInt() },
            tagFilters = mapOf("p" to listOf(pubkey))
        )

        fun textNotesFrom(authors: List<String>, since: Long? = null, limit: Int = 50): NostrFilter = NostrFilter(
            authors = authors,
            kinds = listOf(NostrKind.TEXT_NOTE),
            since = since?.let { (it / 1000L).toInt() },
            limit = limit
        )

        fun forEvents(ids: List<String>): NostrFilter = NostrFilter(ids = ids)

        fun hashtagNotes(tag: String, limit: Int = 25): NostrFilter = NostrFilter(
            kinds = listOf(NostrKind.TEXT_NOTE),
            limit = limit,
            tagFilters = mapOf("t" to listOf(tag.trim().lowercase().removePrefix("#")))
        )
    }
}

sealed class NostrRequest {
    data class Event(val event: NostrEvent) : NostrRequest()
    data class Subscribe(val subscriptionId: String, val filters: List<NostrFilter>) : NostrRequest()
    data class Close(val subscriptionId: String) : NostrRequest()

    class RequestSerializer : JsonSerializer<NostrRequest> {
        override fun serialize(
            src: NostrRequest,
            typeOfSrc: Type,
            context: JsonSerializationContext
        ): JsonElement {
            val array = JsonArray()
            when (src) {
                is Event -> {
                    array.add("EVENT")
                    array.add(context.serialize(src.event))
                }
                is Subscribe -> {
                    array.add("REQ")
                    array.add(src.subscriptionId)
                    src.filters.forEach { filter ->
                        array.add(context.serialize(filter, NostrFilter::class.java))
                    }
                }
                is Close -> {
                    array.add("CLOSE")
                    array.add(src.subscriptionId)
                }
            }
            return array
        }
    }

    companion object {
        private val sharedGson: Gson = GsonBuilder()
            .registerTypeAdapter(NostrRequest::class.java, RequestSerializer())
            .registerTypeAdapter(NostrFilter::class.java, NostrFilter.FilterSerializer())
            .disableHtmlEscaping()
            .create()

        fun createGson(): Gson = sharedGson

        fun toJson(request: NostrRequest): String = sharedGson.toJson(request, NostrRequest::class.java)
    }
}

sealed class NostrResponse {
    data class Event(val subscriptionId: String, val event: NostrEvent) : NostrResponse()
    data class EndOfStoredEvents(val subscriptionId: String) : NostrResponse()
    data class Ok(val eventId: String, val accepted: Boolean, val message: String?) : NostrResponse()
    data class Closed(val subscriptionId: String, val reason: String) : NostrResponse()
    data class Notice(val message: String) : NostrResponse()
    data class Unknown(val raw: String) : NostrResponse()

    companion object {
        const val MAX_RESPONSE_JSON_BYTES = NostrWireModel.MAX_EVENT_JSON_BYTES + 4 * 1024
        const val MAX_SUB_ID_CHARS = 128
        const val MAX_MESSAGE_CHARS = 4_096
        const val MAX_UNKNOWN_RAW_CHARS = 256
        private const val MAX_UNKNOWN_ELEMENTS = 8

        fun parseStrict(rawJson: String): NostrResponse? {
            if (rawJson.isEmpty() || rawJson.length > MAX_RESPONSE_JSON_BYTES) return null
            if (rawJson.toByteArray(Charsets.UTF_8).size > MAX_RESPONSE_JSON_BYTES) return null

            return try {
                val reader = JsonReader(StringReader(rawJson))
                reader.strictness = Strictness.STRICT
                if (reader.peek() != JsonToken.BEGIN_ARRAY) return null
                reader.beginArray()
                if (!reader.hasNext() || reader.peek() != JsonToken.STRING) return null
                val type = reader.nextString()

                val response: NostrResponse = when (type) {
                    "EVENT" -> {
                        val subId = readBoundedSubId(reader) ?: return null
                        if (!reader.hasNext()) return null
                        val event = NostrWireModel.readEventObjectStrict(reader, requireSignature = false)
                            ?: return null
                        if (reader.hasNext()) return null
                        Event(subId, event)
                    }
                    "EOSE" -> {
                        val subId = readBoundedSubId(reader) ?: return null
                        if (reader.hasNext()) return null
                        EndOfStoredEvents(subId)
                    }
                    "OK" -> {
                        if (!reader.hasNext() || reader.peek() != JsonToken.STRING) return null
                        val eventId = reader.nextString()
                        if (!LOWER_HEX64.matches(eventId)) return null
                        if (!reader.hasNext() || reader.peek() != JsonToken.BOOLEAN) return null
                        val accepted = reader.nextBoolean()
                        val message = if (reader.hasNext()) {
                            when (reader.peek()) {
                                JsonToken.NULL -> {
                                    reader.nextNull()
                                    null
                                }
                                JsonToken.STRING -> {
                                    val msg = reader.nextString()
                                    if (msg.length > MAX_MESSAGE_CHARS) return null
                                    msg
                                }
                                else -> return null
                            }
                        } else {
                            null
                        }
                        if (reader.hasNext()) return null
                        Ok(eventId, accepted, message)
                    }
                    "CLOSED" -> {
                        val subId = readBoundedSubId(reader) ?: return null
                        val reason = if (reader.hasNext()) {
                            when (reader.peek()) {
                                JsonToken.NULL -> {
                                    reader.nextNull()
                                    ""
                                }
                                JsonToken.STRING -> {
                                    val msg = reader.nextString()
                                    if (msg.length > MAX_MESSAGE_CHARS) return null
                                    msg
                                }
                                else -> return null
                            }
                        } else {
                            ""
                        }
                        if (reader.hasNext()) return null
                        Closed(subId, reason)
                    }
                    "NOTICE" -> {
                        if (!reader.hasNext() || reader.peek() != JsonToken.STRING) return null
                        val message = reader.nextString()
                        if (message.length > MAX_MESSAGE_CHARS) return null
                        if (reader.hasNext()) return null
                        Notice(message)
                    }
                    else -> {
                        if (type.isEmpty() || type.length > MAX_SUB_ID_CHARS) return null
                        var skipped = 0
                        while (reader.hasNext()) {
                            if (++skipped > MAX_UNKNOWN_ELEMENTS) return null
                            if (!NostrWireModel.skipValueBounded(reader)) return null
                        }
                        Unknown(rawJson.take(MAX_UNKNOWN_RAW_CHARS))
                    }
                }

                reader.endArray()
                if (reader.peek() != JsonToken.END_DOCUMENT) return null
                response
            } catch (_: Exception) {
                null
            } catch (_: StackOverflowError) {
                null
            }
        }

        fun fromJsonArray(jsonArray: JsonArray): NostrResponse {
            if (jsonArray.size() == 0) return unknownPreview(jsonArray)
            val type = stringPrimitive(jsonArray[0]) ?: return unknownPreview(jsonArray)
            return when (type) {
                "EVENT" -> {
                    if (jsonArray.size() < 3) return unknownPreview(jsonArray)
                    val subId = stringPrimitive(jsonArray[1]) ?: return unknownPreview(jsonArray)
                    val eventEl = jsonArray[2]
                    if (!eventEl.isJsonObject) return unknownPreview(jsonArray)
                    val event = NostrWireModel.parseEventStrict(eventEl.toString(), requireSignature = false)
                        ?: return unknownPreview(jsonArray)
                    Event(subId, event)
                }
                "EOSE" -> {
                    if (jsonArray.size() < 2) return unknownPreview(jsonArray)
                    val subId = stringPrimitive(jsonArray[1]) ?: return unknownPreview(jsonArray)
                    EndOfStoredEvents(subId)
                }
                "OK" -> {
                    if (jsonArray.size() < 3) return unknownPreview(jsonArray)
                    val eventId = stringPrimitive(jsonArray[1]) ?: return unknownPreview(jsonArray)
                    val acceptedEl = jsonArray[2]
                    if (!acceptedEl.isJsonPrimitive || !acceptedEl.asJsonPrimitive.isBoolean) {
                        return unknownPreview(jsonArray)
                    }
                    val message = if (jsonArray.size() >= 4 && !jsonArray[3].isJsonNull) {
                        stringPrimitive(jsonArray[3]) ?: return unknownPreview(jsonArray)
                    } else {
                        null
                    }
                    Ok(eventId, acceptedEl.asBoolean, message)
                }
                "CLOSED" -> {
                    if (jsonArray.size() < 2) return unknownPreview(jsonArray)
                    val subId = stringPrimitive(jsonArray[1]) ?: return unknownPreview(jsonArray)
                    val reason = if (jsonArray.size() >= 3 && !jsonArray[2].isJsonNull) {
                        stringPrimitive(jsonArray[2]) ?: ""
                    } else {
                        ""
                    }
                    Notice("CLOSED:$subId:$reason")
                }
                "NOTICE" -> {
                    if (jsonArray.size() < 2) return unknownPreview(jsonArray)
                    val message = stringPrimitive(jsonArray[1]) ?: return unknownPreview(jsonArray)
                    Notice(message)
                }
                else -> unknownPreview(jsonArray)
            }
        }

        private fun readBoundedSubId(reader: JsonReader): String? {
            if (!reader.hasNext() || reader.peek() != JsonToken.STRING) return null
            val subId = reader.nextString()
            return if (subId.isNotEmpty() && subId.length <= MAX_SUB_ID_CHARS) subId else null
        }

        private fun unknownPreview(jsonArray: JsonArray): Unknown =
            Unknown(jsonArray.toString().take(MAX_UNKNOWN_RAW_CHARS))

        private fun stringPrimitive(element: JsonElement): String? =
            if (element.isJsonPrimitive && element.asJsonPrimitive.isString) element.asString else null
    }
}
