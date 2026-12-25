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
import java.security.MessageDigest
import java.util.Base64

object PqPrekey {
    const val KIND = 30078
    const val D_TAG = "pqdm-mlkem768"
    const val VERSION = "1"

    const val MAX_EVENT_BYTES = RemoteRelayList.MAX_EVENT_BYTES
    const val MAX_TAGS = RemoteRelayList.MAX_TAGS
    const val MAX_FUTURE_SKEW_SEC = 15L * 60

    const val MAX_VERIFY_PER_FETCH = 64

    const val CONTENT_CHARS = ((PqKeys.PUBLIC_KEY_BYTES + 2) / 3) * 4

    enum class Reason {
        TOO_LARGE,
        NOT_JSON,
        BAD_FIELDS,
        TOO_MANY_TAGS,
        WRONG_KIND,
        WRONG_AUTHOR,
        BAD_D_TAG,
        BAD_VERSION,
        IN_FUTURE,
        BAD_CONTENT,
        BAD_KEY,
        BAD_ID,
        BAD_SIGNATURE
    }

    sealed class Result {
        class Accepted(val publicKey: ByteArray, val createdAt: Long, val eventId: String) : Result() {
            override fun equals(other: Any?): Boolean =
                other is Accepted && other.createdAt == createdAt && other.eventId == eventId &&
                    other.publicKey.contentEquals(publicKey)

            override fun hashCode(): Int = eventId.hashCode()
        }

        data class Rejected(val reason: Reason) : Result()
    }

    private val HEX64 = Regex("^[0-9a-f]{64}$")
    private val HEX128 = Regex("^[0-9a-f]{128}$")
    private val DIGITS = Regex("^[0-9]{1,12}$")

    private val canonicalGson: Gson = GsonBuilder().disableHtmlEscaping().create()
    private val elementAdapter = Gson().getAdapter(JsonElement::class.java)

    fun toJson(event: NostrEvent): String = canonicalGson.toJson(event)

    fun template(ownPubkeyHex: String, publicKey: ByteArray, createdAt: Int): NostrEvent {
        require(publicKey.size == PqKeys.PUBLIC_KEY_BYTES) { "public key must be 1184 bytes" }
        return NostrEvent(
            pubkey = ownPubkeyHex.lowercase(),
            createdAt = createdAt,
            kind = KIND,
            tags = listOf(listOf("d", D_TAG), listOf("v", VERSION)),
            content = Base64.getEncoder().encodeToString(publicKey)
        )
    }

    fun build(signer: NostrEventSigner, publicKey: ByteArray, createdAt: Int): NostrEvent =
        signer.sign(template(signer.pubkeyHex, publicKey, createdAt))

    fun verify(event: NostrEvent, expectedAuthor: String, nowSec: Long): Result = try {
        verify(toJson(event), expectedAuthor, nowSec)
    } catch (_: Exception) {
        Result.Rejected(Reason.BAD_FIELDS)
    }

    fun verify(eventJson: String?, expectedAuthor: String, nowSec: Long): Result = try {
        verifyOrThrow(eventJson, expectedAuthor, nowSec)
    } catch (_: Exception) {
        Result.Rejected(Reason.NOT_JSON)
    }

    fun isNewer(current: Result.Accepted?, incoming: Result.Accepted): Boolean = when {
        current == null -> true
        incoming.createdAt != current.createdAt -> incoming.createdAt > current.createdAt
        else -> incoming.eventId < current.eventId
    }

    private fun verifyOrThrow(eventJson: String?, expectedAuthor: String, nowSec: Long): Result {
        val author = expectedAuthor.trim().lowercase()
        if (!HEX64.matches(author)) return Result.Rejected(Reason.WRONG_AUTHOR)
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
        if (pubkey != author) return Result.Rejected(Reason.WRONG_AUTHOR)

        val dTags = tags.filter { it.isNotEmpty() && it[0] == "d" }
        if (dTags.size != 1 || dTags[0].size != 2 || dTags[0][1] != D_TAG) return Result.Rejected(Reason.BAD_D_TAG)
        val vTags = tags.filter { it.isNotEmpty() && it[0] == "v" }
        if (vTags.size != 1 || vTags[0].size != 2 || vTags[0][1] != VERSION) return Result.Rejected(Reason.BAD_VERSION)

        if (createdAt > nowSec + MAX_FUTURE_SKEW_SEC) return Result.Rejected(Reason.IN_FUTURE)

        val key = decodeKey(content) ?: return Result.Rejected(Reason.BAD_CONTENT)
        if (PqKeys.parsePublicKey(key) == null) return Result.Rejected(Reason.BAD_KEY)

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
        return Result.Accepted(key, createdAt, id)
    }

    private fun decodeKey(content: String): ByteArray? {
        if (content.length != CONTENT_CHARS) return null
        val bytes = try {
            Base64.getDecoder().decode(content)
        } catch (_: IllegalArgumentException) {
            return null
        }
        if (bytes.size != PqKeys.PUBLIC_KEY_BYTES) return null
        if (Base64.getEncoder().encodeToString(bytes) != content) return null
        return bytes
    }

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

sealed class PqPrekeyLookup {
    data class Found(val prekey: PqPrekey.Result.Accepted) : PqPrekeyLookup()

    object None : PqPrekeyLookup()

    object Failed : PqPrekeyLookup()
}

object PqPrekeyLogic {
    const val MAX_PUBLISH_AHEAD_SEC = 14L * 60

    const val MAX_REMEMBERED_KEYS = 8

    sealed class Action {
        object Keep : Action()

        object Retry : Action()

        data class Publish(val createdAt: Int) : Action()

        object OwnedElsewhere : Action()
    }

    private val HEX64 = Regex("^[0-9a-f]{64}$")

    fun keySha256(publicKey: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(publicKey).joinToString("") { "%02x".format(it) }

    fun decide(
        ownKey: ByteArray,
        lookup: PqPrekeyLookup,
        nowSec: Long,
        publishedKeys: Set<String>,
        takeOver: Boolean
    ): Action = when (lookup) {
        PqPrekeyLookup.Failed -> Action.Retry
        PqPrekeyLookup.None -> Action.Publish(nowSec.toInt())
        is PqPrekeyLookup.Found -> when {
            lookup.prekey.publicKey.contentEquals(ownKey) -> Action.Keep
            takeOver || keySha256(lookup.prekey.publicKey) in publishedKeys -> {
                val nextCreatedAt = publishTime(nowSec, lookup.prekey.createdAt)
                if (nextCreatedAt.toLong() <= lookup.prekey.createdAt) Action.Retry
                else Action.Publish(nextCreatedAt)
            }
            else -> Action.OwnedElsewhere
        }
    }

    fun publishTime(nowSec: Long, foundCreatedAt: Long): Int =
        minOf(maxOf(nowSec, foundCreatedAt + 1), nowSec + MAX_PUBLISH_AHEAD_SEC).toInt()

    fun remember(keys: List<String>, keyHash: String): List<String> {
        val clean = keys.filter { HEX64.matches(it) && it != keyHash }
        val added = if (HEX64.matches(keyHash)) clean + keyHash else clean
        return added.takeLast(MAX_REMEMBERED_KEYS)
    }
}
