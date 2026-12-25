package app.kyrn.nostr

import com.google.gson.Gson
import com.google.gson.GsonBuilder
import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonPrimitive
import com.google.gson.Strictness
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import java.io.StringReader

object RemoteRelayList {
    const val KIND = 30078
    const val D_TAG = "relay-pool-v1"
    const val VERSION = "1"
    const val MARKER_POOL = "pool"
    const val MARKER_INBOX = "inbox"

    const val MAX_EVENT_BYTES = 16 * 1024
    const val MAX_TAGS = 40
    const val MIN_POOL = 3
    const val MAX_POOL = 12
    const val MIN_INBOX = 1
    const val MAX_INBOX = 3
    const val MAX_FUTURE_SKEW_SEC = 15L * 60

    enum class Reason {
        NO_PINNED_KEY,
        TOO_LARGE,
        NOT_JSON,
        BAD_FIELDS,
        TOO_MANY_TAGS,
        WRONG_KIND,
        UNPINNED_AUTHOR,
        BAD_D_TAG,
        BAD_VERSION,
        TOO_OLD,
        IN_FUTURE,
        BAD_RELAY_TAG,
        BAD_URL,
        DUPLICATE_RELAY,
        POOL_COUNT,
        INBOX_COUNT,
        BAD_ID,
        BAD_SIGNATURE
    }

    sealed class Result {
        data class Accepted(
            val pool: List<String>,
            val inbox: List<String>,
            val createdAt: Long,
            val eventId: String
        ) : Result()

        data class Rejected(val reason: Reason) : Result()
    }

    private val HEX64 = Regex("^[0-9a-f]{64}$")
    private val HEX128 = Regex("^[0-9a-f]{128}$")
    private val DIGITS = Regex("^[0-9]{1,12}$")
    private val ALL_DIGITS = Regex("^[0-9]+$")
    private val BLOCKED_HOST_SUFFIXES = listOf(".local", ".onion", ".localhost")

    private val canonicalGson: Gson = GsonBuilder().disableHtmlEscaping().create()
    private val elementAdapter = Gson().getAdapter(JsonElement::class.java)

    fun toJson(event: NostrEvent): String = canonicalGson.toJson(event)

    fun parse(
        event: NostrEvent,
        pinnedKeys: Collection<String>,
        nowSec: Long,
        minCreatedAt: Long
    ): Result = try {
        parse(toJson(event), pinnedKeys, nowSec, minCreatedAt)
    } catch (_: Exception) {
        Result.Rejected(Reason.BAD_FIELDS)
    }

    fun parse(
        eventJson: String?,
        pinnedKeys: Collection<String>,
        nowSec: Long,
        minCreatedAt: Long
    ): Result = try {
        parseOrThrow(eventJson, pinnedKeys, nowSec, minCreatedAt)
    } catch (_: Exception) {
        Result.Rejected(Reason.NOT_JSON)
    }

    private fun parseOrThrow(
        eventJson: String?,
        pinnedKeys: Collection<String>,
        nowSec: Long,
        minCreatedAt: Long
    ): Result {
        val pinned = pinnedKeys.map { it.trim().lowercase() }.filter { HEX64.matches(it) }.toSet()
        if (pinned.isEmpty()) return Result.Rejected(Reason.NO_PINNED_KEY)
        if (eventJson == null) return Result.Rejected(Reason.NOT_JSON)
        if (eventJson.length > MAX_EVENT_BYTES || eventJson.toByteArray(Charsets.UTF_8).size > MAX_EVENT_BYTES) {
            return Result.Rejected(Reason.TOO_LARGE)
        }
        val root = readStrictObject(eventJson) ?: return Result.Rejected(Reason.NOT_JSON)

        val id = stringField(root, "id") ?: return Result.Rejected(Reason.BAD_FIELDS)
        val pubkey = stringField(root, "pubkey") ?: return Result.Rejected(Reason.BAD_FIELDS)
        val sig = stringField(root, "sig") ?: return Result.Rejected(Reason.BAD_FIELDS)
        val content = stringField(root, "content") ?: return Result.Rejected(Reason.BAD_FIELDS)
        val createdAt = integerField(root, "created_at") ?: return Result.Rejected(Reason.BAD_FIELDS)
        val kind = integerField(root, "kind") ?: return Result.Rejected(Reason.BAD_FIELDS)
        if (!HEX64.matches(id) || !HEX64.matches(pubkey) || !HEX128.matches(sig)) {
            return Result.Rejected(Reason.BAD_FIELDS)
        }
        if (createdAt > Int.MAX_VALUE) return Result.Rejected(Reason.BAD_FIELDS)
        val tagsElement = root.get("tags")
        if (tagsElement == null || !tagsElement.isJsonArray) return Result.Rejected(Reason.BAD_FIELDS)
        val tagsArray = tagsElement.asJsonArray
        if (tagsArray.size() > MAX_TAGS) return Result.Rejected(Reason.TOO_MANY_TAGS)
        val tags = readTags(tagsArray) ?: return Result.Rejected(Reason.BAD_FIELDS)

        if (kind != KIND.toLong()) return Result.Rejected(Reason.WRONG_KIND)
        if (pubkey !in pinned) return Result.Rejected(Reason.UNPINNED_AUTHOR)

        val dTags = tags.filter { it.isNotEmpty() && it[0] == "d" }
        if (dTags.size != 1 || dTags[0].size != 2 || dTags[0][1] != D_TAG) return Result.Rejected(Reason.BAD_D_TAG)
        val vTags = tags.filter { it.isNotEmpty() && it[0] == "v" }
        if (vTags.size != 1 || vTags[0].size != 2 || vTags[0][1] != VERSION) return Result.Rejected(Reason.BAD_VERSION)

        if (createdAt < minCreatedAt) return Result.Rejected(Reason.TOO_OLD)
        if (createdAt > nowSec + MAX_FUTURE_SKEW_SEC) return Result.Rejected(Reason.IN_FUTURE)

        val pool = LinkedHashSet<String>()
        val inbox = LinkedHashSet<String>()
        for (tag in tags) {
            if (tag.isEmpty() || tag[0] != "relay") continue
            if (tag.size != 3) return Result.Rejected(Reason.BAD_RELAY_TAG)
            val target = when (tag[2]) {
                MARKER_POOL -> pool
                MARKER_INBOX -> inbox
                else -> return Result.Rejected(Reason.BAD_RELAY_TAG)
            }
            val url = normalizeListRelayUrl(tag[1]) ?: return Result.Rejected(Reason.BAD_URL)
            if (!target.add(url)) return Result.Rejected(Reason.DUPLICATE_RELAY)
        }
        if (pool.size !in MIN_POOL..MAX_POOL) return Result.Rejected(Reason.POOL_COUNT)
        if (inbox.size !in MIN_INBOX..MAX_INBOX) return Result.Rejected(Reason.INBOX_COUNT)

        val event = NostrEvent(
            id = id,
            pubkey = pubkey,
            createdAt = createdAt.toInt(),
            kind = kind.toInt(),
            tags = tags,
            content = content,
            sig = sig
        )
        if (event.computeEventIdHex() != id) return Result.Rejected(Reason.BAD_ID)
        if (!event.isValidSignature()) return Result.Rejected(Reason.BAD_SIGNATURE)
        return Result.Accepted(pool.toList(), inbox.toList(), createdAt, id)
    }

    fun normalizeListRelayUrl(raw: String?): String? {
        val url = Nip17InboxRelays.normalizeRelayUrl(raw) ?: return null
        val host = url.removePrefix("wss://").substringBefore('/').substringBefore(':')
        if (host == "localhost") return null
        if (BLOCKED_HOST_SUFFIXES.any { host.endsWith(it) }) return null
        if (ALL_DIGITS.matches(host.substringAfterLast('.'))) return null
        return url
    }

    fun shouldReplace(current: Result.Accepted?, incoming: Result.Accepted): Boolean =
        current == null || incoming.createdAt > current.createdAt

    private fun readStrictObject(json: String): JsonObject? {
        val reader = JsonReader(StringReader(json)).apply { strictness = Strictness.STRICT }
        val element = elementAdapter.read(reader)
        if (reader.peek() != JsonToken.END_DOCUMENT) return null
        return if (element != null && element.isJsonObject) element.asJsonObject else null
    }

    private fun stringField(obj: JsonObject, name: String): String? {
        val el = obj.get(name) ?: return null
        if (!el.isJsonPrimitive) return null
        val p = el.asJsonPrimitive
        return if (p.isString) p.asString else null
    }

    private fun integerField(obj: JsonObject, name: String): Long? {
        val el = obj.get(name) ?: return null
        if (!el.isJsonPrimitive) return null
        val p: JsonPrimitive = el.asJsonPrimitive
        if (!p.isNumber) return null
        val text = p.asNumber.toString()
        if (!DIGITS.matches(text)) return null
        return text.toLong()
    }

    private fun readTags(array: JsonArray): List<List<String>>? {
        val out = ArrayList<List<String>>(array.size())
        for (tagEl in array) {
            if (tagEl == null || !tagEl.isJsonArray) return null
            val items = ArrayList<String>()
            for (item in tagEl.asJsonArray) {
                if (item == null || !item.isJsonPrimitive || !item.asJsonPrimitive.isString) return null
                items.add(item.asString)
            }
            out.add(items)
        }
        return out
    }
}
