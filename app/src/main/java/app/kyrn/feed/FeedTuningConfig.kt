package app.kyrn.feed

import app.kyrn.nostr.NostrEvent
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

data class FeedTuning(
    val halfLifeHours: Double = 12.0,
    val likeWeight: Double = 1.0,
    val replyWeight: Double = 2.0,
    val repostWeight: Double = 2.0,
    val tipWeight: Double = 3.0,
    val openWeight: Double = 0.4,
    val scrollPastPenalty: Double = 0.15,
    val topicBoost: Double = 0.35,
    val languageBoost: Double = 0.25,
    val showLessPenalty: Double = 0.75,
    val discoveryShare: Double = 0.20
) {
    companion object {
        val DEFAULT = FeedTuning()
    }
}

object FeedTuningConfig {
    const val KIND = 30078
    const val D_TAG = "feed-tuning-v1"
    const val VERSION = "1"

    val SIGNER_PUBKEYS: List<String> = listOf(
        "679ca0b0b335e8970c980d39ea8f1f232f8110721878eda2a882a07776ccef99"
    )

    const val MIN_CREATED_AT: Long = 1_797_724_800L

    const val MAX_EVENT_BYTES = 8 * 1024
    const val MAX_TAGS = 20
    const val MAX_FUTURE_SKEW_SEC = 15L * 60
    const val FETCH_INTERVAL_MS: Long = 24L * 60 * 60 * 1000
    const val FETCH_TIMEOUT_MS: Long = 8_000L

    const val MIN_HALF_LIFE_HOURS = 2.0
    const val MAX_HALF_LIFE_HOURS = 72.0
    const val MIN_LIKE_WEIGHT = 0.0
    const val MAX_LIKE_WEIGHT = 5.0
    const val MIN_REPLY_WEIGHT = 0.0
    const val MAX_REPLY_WEIGHT = 8.0
    const val MIN_REPOST_WEIGHT = 0.0
    const val MAX_REPOST_WEIGHT = 8.0
    const val MIN_TIP_WEIGHT = 0.0
    const val MAX_TIP_WEIGHT = 10.0
    const val MIN_OPEN_WEIGHT = 0.0
    const val MAX_OPEN_WEIGHT = 3.0
    const val MIN_SCROLL_PENALTY = 0.0
    const val MAX_SCROLL_PENALTY = 1.0
    const val MIN_TOPIC_BOOST = 0.0
    const val MAX_TOPIC_BOOST = 2.0
    const val MIN_LANGUAGE_BOOST = 0.0
    const val MAX_LANGUAGE_BOOST = 1.5
    const val MIN_SHOW_LESS_PENALTY = 0.20
    const val MAX_SHOW_LESS_PENALTY = 0.95
    const val MIN_DISCOVERY_SHARE = 0.20
    const val MAX_DISCOVERY_SHARE = 0.40

    private val EXPECTED_CONTENT_KEYS = setOf(
        "half_life_hours",
        "like_weight",
        "reply_weight",
        "repost_weight",
        "tip_weight",
        "open_weight",
        "scroll_past_penalty",
        "topic_boost",
        "language_boost",
        "show_less_penalty",
        "discovery_share"
    )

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
        BAD_CONTENT,
        OUT_OF_BOUNDS,
        BAD_ID,
        BAD_SIGNATURE
    }

    sealed class Result {
        data class Accepted(
            val tuning: FeedTuning,
            val createdAt: Long,
            val eventId: String
        ) : Result()

        data class Rejected(val reason: Reason) : Result()
    }

    private val HEX64 = Regex("^[0-9a-f]{64}$")
    private val HEX128 = Regex("^[0-9a-f]{128}$")
    private val DIGITS = Regex("^[0-9]{1,12}$")

    private val canonicalGson: Gson = GsonBuilder().disableHtmlEscaping().create()

    fun toJson(event: NostrEvent): String = canonicalGson.toJson(event)

    fun parse(
        event: NostrEvent,
        pinnedKeys: Collection<String>,
        nowSec: Long,
        minCreatedAt: Long = MIN_CREATED_AT
    ): Result = try {
        if (event.tags.size > MAX_TAGS) {
            Result.Rejected(Reason.TOO_MANY_TAGS)
        } else if (event.content.length > MAX_EVENT_BYTES) {
            Result.Rejected(Reason.TOO_LARGE)
        } else {
            parse(toJson(event), pinnedKeys, nowSec, minCreatedAt)
        }
    } catch (_: Exception) {
        Result.Rejected(Reason.BAD_FIELDS)
    }

    fun parse(
        eventJson: String?,
        pinnedKeys: Collection<String>,
        nowSec: Long,
        minCreatedAt: Long = MIN_CREATED_AT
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

        val tuningResult = parseContent(content)
        if (tuningResult is Result.Rejected) return tuningResult
        val tuning = (tuningResult as Result.Accepted).tuning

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
        return Result.Accepted(tuning, createdAt, id)
    }

    private fun parseContent(content: String): Result {
        if (content.isBlank() || content.length > MAX_EVENT_BYTES) {
            return Result.Rejected(Reason.BAD_CONTENT)
        }
        val obj = try {
            readStrictObject(content)
        } catch (_: Exception) {
            null
        } ?: return Result.Rejected(Reason.BAD_CONTENT)
        if (obj.keySet() != EXPECTED_CONTENT_KEYS) {
            return Result.Rejected(Reason.BAD_CONTENT)
        }
        val halfLife = finiteDouble(obj, "half_life_hours") ?: return Result.Rejected(Reason.BAD_CONTENT)
        val likeW = finiteDouble(obj, "like_weight") ?: return Result.Rejected(Reason.BAD_CONTENT)
        val replyW = finiteDouble(obj, "reply_weight") ?: return Result.Rejected(Reason.BAD_CONTENT)
        val repostW = finiteDouble(obj, "repost_weight") ?: return Result.Rejected(Reason.BAD_CONTENT)
        val tipW = finiteDouble(obj, "tip_weight") ?: return Result.Rejected(Reason.BAD_CONTENT)
        val openW = finiteDouble(obj, "open_weight") ?: return Result.Rejected(Reason.BAD_CONTENT)
        val scrollP = finiteDouble(obj, "scroll_past_penalty") ?: return Result.Rejected(Reason.BAD_CONTENT)
        val topicB = finiteDouble(obj, "topic_boost") ?: return Result.Rejected(Reason.BAD_CONTENT)
        val langB = finiteDouble(obj, "language_boost") ?: return Result.Rejected(Reason.BAD_CONTENT)
        val showLessP = finiteDouble(obj, "show_less_penalty") ?: return Result.Rejected(Reason.BAD_CONTENT)
        val discShare = finiteDouble(obj, "discovery_share") ?: return Result.Rejected(Reason.BAD_CONTENT)

        if (halfLife !in MIN_HALF_LIFE_HOURS..MAX_HALF_LIFE_HOURS ||
            likeW !in MIN_LIKE_WEIGHT..MAX_LIKE_WEIGHT ||
            replyW !in MIN_REPLY_WEIGHT..MAX_REPLY_WEIGHT ||
            repostW !in MIN_REPOST_WEIGHT..MAX_REPOST_WEIGHT ||
            tipW !in MIN_TIP_WEIGHT..MAX_TIP_WEIGHT ||
            openW !in MIN_OPEN_WEIGHT..MAX_OPEN_WEIGHT ||
            scrollP !in MIN_SCROLL_PENALTY..MAX_SCROLL_PENALTY ||
            topicB !in MIN_TOPIC_BOOST..MAX_TOPIC_BOOST ||
            langB !in MIN_LANGUAGE_BOOST..MAX_LANGUAGE_BOOST ||
            showLessP !in MIN_SHOW_LESS_PENALTY..MAX_SHOW_LESS_PENALTY ||
            discShare !in MIN_DISCOVERY_SHARE..MAX_DISCOVERY_SHARE
        ) {
            return Result.Rejected(Reason.OUT_OF_BOUNDS)
        }

        return Result.Accepted(
            tuning = FeedTuning(
                halfLifeHours = halfLife,
                likeWeight = likeW,
                replyWeight = replyW,
                repostWeight = repostW,
                tipWeight = tipW,
                openWeight = openW,
                scrollPastPenalty = scrollP,
                topicBoost = topicB,
                languageBoost = langB,
                showLessPenalty = showLessP,
                discoveryShare = discShare
            ),
            createdAt = 0L,
            eventId = ""
        )
    }

    fun shouldReplace(current: Result.Accepted?, incoming: Result.Accepted): Boolean =
        current == null || incoming.createdAt > current.createdAt

    private const val MAX_JSON_DEPTH = 8

    private fun readStrictObject(json: String): JsonObject? {
        val reader = JsonReader(StringReader(json)).apply { strictness = Strictness.STRICT }
        if (reader.peek() != JsonToken.BEGIN_OBJECT) return null
        val obj = readNoDupObject(reader, 1) ?: return null
        if (reader.peek() != JsonToken.END_DOCUMENT) return null
        return obj
    }

    private fun readNoDupObject(reader: JsonReader, depth: Int): JsonObject? {
        if (depth > MAX_JSON_DEPTH) return null
        reader.beginObject()
        val obj = JsonObject()
        val seen = HashSet<String>()
        while (reader.hasNext()) {
            val name = reader.nextName()
            if (!seen.add(name)) return null
            val value = readNoDupValue(reader, depth + 1) ?: return null
            obj.add(name, value)
        }
        reader.endObject()
        return obj
    }

    private fun readNoDupArray(reader: JsonReader, depth: Int): JsonArray? {
        if (depth > MAX_JSON_DEPTH) return null
        reader.beginArray()
        val arr = JsonArray()
        while (reader.hasNext()) {
            val value = readNoDupValue(reader, depth + 1) ?: return null
            arr.add(value)
        }
        reader.endArray()
        return arr
    }

    private fun readNoDupValue(reader: JsonReader, depth: Int): JsonElement? {
        if (depth > MAX_JSON_DEPTH) return null
        return when (reader.peek()) {
            JsonToken.BEGIN_OBJECT -> readNoDupObject(reader, depth)
            JsonToken.BEGIN_ARRAY -> readNoDupArray(reader, depth)
            JsonToken.STRING -> JsonPrimitive(reader.nextString())
            JsonToken.NUMBER -> {
                val raw = reader.nextString()
                val num = com.google.gson.internal.LazilyParsedNumber(raw)
                JsonPrimitive(num)
            }
            JsonToken.BOOLEAN -> JsonPrimitive(reader.nextBoolean())
            JsonToken.NULL -> {
                reader.nextNull()
                com.google.gson.JsonNull.INSTANCE
            }
            else -> null
        }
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

    private fun finiteDouble(obj: JsonObject, name: String): Double? {
        val el = obj.get(name) ?: return null
        if (!el.isJsonPrimitive) return null
        val p: JsonPrimitive = el.asJsonPrimitive
        if (!p.isNumber) return null
        val v = try {
            p.asDouble
        } catch (_: Exception) {
            return null
        }
        return if (v.isFinite()) v else null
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
