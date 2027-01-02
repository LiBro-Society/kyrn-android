package app.kyrn.play.core

import com.google.gson.Strictness
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import com.google.gson.stream.JsonWriter
import java.io.StringReader
import java.io.StringWriter
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.util.TreeMap

object GameWireCodec {
    const val WIRE_VERSION = 1
    const val MAX_GAME_PAYLOAD_BYTES = 2_048
    const val MAX_JSON_DEPTH = 4
    const val MAX_PAYLOAD_ENTRIES = 16
    const val MAX_KEY_LENGTH = 32
    const val MAX_VALUE_LENGTH = 512

    const val GAME_TAG = "kyrn_game"
    const val GAME_TAG_VERSION = "1"

    internal val SESSION_ID_REGEX = Regex("^[0-9a-f]{32}$")
    private val PAYLOAD_KEY_REGEX = Regex("^[a-zA-Z0-9_.-]{1,32}$")
    private val CONTROL_OR_FORMAT_REGEX = Regex("[\\p{Cc}\\p{Cf}\\p{Zl}\\p{Zp}\\p{Cs}]")
    private val TOP_LEVEL_KEYS = setOf("v", "game", "sid", "seq", "op", "p")

    fun encode(envelope: GameEnvelope): String {
        require(envelope.version == WIRE_VERSION) { "Unsupported game wire version" }
        require(SESSION_ID_REGEX.matches(envelope.sessionId)) { "Invalid session id" }
        require(envelope.seq >= 0L) { "seq must be >= 0" }
        require(envelope.payload.size <= MAX_PAYLOAD_ENTRIES) { "Too many payload entries" }

        val sortedPayload = TreeMap<String, String>()
        for ((k, v) in envelope.payload) {
            require(isValidPayloadKey(k)) { "Invalid payload key" }
            require(isValidPayloadValue(v)) { "Invalid payload value" }
            sortedPayload[k] = v
        }

        val sw = StringWriter()
        JsonWriter(sw).use { writer ->
            writer.strictness = Strictness.STRICT
            writer.beginObject()
            writer.name("v").value(WIRE_VERSION.toLong())
            writer.name("game").value(envelope.game.wireId)
            writer.name("sid").value(envelope.sessionId)
            writer.name("seq").value(envelope.seq)
            writer.name("op").value(envelope.op.wireId)
            if (sortedPayload.isNotEmpty()) {
                writer.name("p")
                writer.beginObject()
                for ((k, v) in sortedPayload) {
                    writer.name(k).value(v)
                }
                writer.endObject()
            }
            writer.endObject()
        }

        val json = sw.toString()
        require(json.toByteArray(Charsets.UTF_8).size <= MAX_GAME_PAYLOAD_BYTES) {
            "Encoded game envelope exceeds $MAX_GAME_PAYLOAD_BYTES bytes"
        }
        return json
    }

    fun decodeStrict(bytes: ByteArray): GameEnvelope? {
        if (bytes.isEmpty() || bytes.size > MAX_GAME_PAYLOAD_BYTES) return null
        val text = decodeStrictUtf8(bytes) ?: return null
        return decodeStrict(text)
    }

    fun decodeStrict(raw: String): GameEnvelope? {
        if (raw.isEmpty() || raw.length > MAX_GAME_PAYLOAD_BYTES) return null
        val utf8Len = raw.toByteArray(Charsets.UTF_8).size
        if (utf8Len !in 1..MAX_GAME_PAYLOAD_BYTES) return null

        return try {
            val reader = JsonReader(StringReader(raw)).apply {
                strictness = Strictness.STRICT
            }
            var depth = 0
            if (reader.peek() != JsonToken.BEGIN_OBJECT) return null
            depth++
            if (depth > MAX_JSON_DEPTH) return null
            reader.beginObject()

            val seenTop = HashSet<String>(TOP_LEVEL_KEYS.size)
            var version: Int? = null
            var game: GameKind? = null
            var sid: String? = null
            var seq: Long? = null
            var op: GameOp? = null
            val payload = LinkedHashMap<String, String>()

            while (reader.hasNext()) {
                val key = reader.nextName()
                if (key !in TOP_LEVEL_KEYS) return null
                if (!seenTop.add(key)) return null

                when (key) {
                    "v" -> {
                        val parsed = readStrictLong(reader) ?: return null
                        if (parsed != WIRE_VERSION.toLong()) return null
                        version = parsed.toInt()
                    }
                    "game" -> {
                        if (reader.peek() != JsonToken.STRING) return null
                        val rawGame = reader.nextString()
                        game = GameKind.fromWireId(rawGame) ?: return null
                    }
                    "sid" -> {
                        if (reader.peek() != JsonToken.STRING) return null
                        val rawSid = reader.nextString()
                        if (!SESSION_ID_REGEX.matches(rawSid)) return null
                        sid = rawSid
                    }
                    "seq" -> {
                        val parsed = readStrictLong(reader) ?: return null
                        if (parsed < 0L) return null
                        seq = parsed
                    }
                    "op" -> {
                        if (reader.peek() != JsonToken.STRING) return null
                        val rawOp = reader.nextString()
                        op = GameOp.fromWireId(rawOp) ?: return null
                    }
                    "p" -> {
                        if (reader.peek() != JsonToken.BEGIN_OBJECT) return null
                        depth++
                        if (depth > MAX_JSON_DEPTH) return null
                        reader.beginObject()
                        while (reader.hasNext()) {
                            if (payload.size >= MAX_PAYLOAD_ENTRIES) return null
                            val pk = reader.nextName()
                            if (!isValidPayloadKey(pk)) return null
                            if (payload.containsKey(pk)) return null
                            if (reader.peek() != JsonToken.STRING) return null
                            val pv = reader.nextString()
                            if (!isValidPayloadValue(pv)) return null
                            payload[pk] = pv
                        }
                        reader.endObject()
                        depth--
                    }
                }
            }

            reader.endObject()
            depth--
            if (depth != 0) return null
            if (reader.peek() != JsonToken.END_DOCUMENT) return null

            val finalVersion = version ?: return null
            val finalGame = game ?: return null
            val finalSid = sid ?: return null
            val finalSeq = seq ?: return null
            val finalOp = op ?: return null

            GameEnvelope(
                version = finalVersion,
                game = finalGame,
                sessionId = finalSid,
                seq = finalSeq,
                op = finalOp,
                payload = payload
            )
        } catch (_: Exception) {
            null
        }
    }

    fun hasGameTag(tags: List<List<String>>): Boolean =
        tags.any { it.isNotEmpty() && it[0].equals(GAME_TAG, ignoreCase = true) }

    fun buildRumorTag(envelope: GameEnvelope): List<String> =
        listOf(GAME_TAG, GAME_TAG_VERSION, encode(envelope))

    fun parseRumorTags(tags: List<List<String>>): GameEnvelope? {
        var found: List<String>? = null
        for (tag in tags) {
            if (tag.isEmpty()) continue
            if (!tag[0].equals(GAME_TAG, ignoreCase = true)) continue
            if (found != null) return null
            found = tag
        }
        val tag = found ?: return null
        if (tag.size != 3) return null
        if (tag[1] != GAME_TAG_VERSION) return null
        return decodeStrict(tag[2])
    }

    fun fallbackRumorText(envelope: GameEnvelope): String {
        val name = envelope.game.displayName
        return when (envelope.op) {
            GameOp.LOBBY -> "Invited you to play $name"
            GameOp.JOIN -> "Joined $name"
            GameOp.START -> "Started $name"
            GameOp.COMMIT -> "Committed a random seed in $name"
            GameOp.REVEAL -> "Revealed a random seed in $name"
            GameOp.MOVE -> "Made a move in $name"
            GameOp.RESIGN -> "Left $name"
        }
    }

    fun sanitizeForLog(raw: String, maxLength: Int = 128): String {
        if (raw.isEmpty() || maxLength <= 0) return ""
        val sb = StringBuilder(minOf(raw.length, maxLength))
        for (i in 0 until raw.length) {
            if (sb.length >= maxLength) break
            val ch = raw[i]
            val isBad = Character.isSurrogate(ch) || CONTROL_OR_FORMAT_REGEX.containsMatchIn(ch.toString())
            sb.append(if (isBad) ' ' else ch)
        }
        return sb.toString()
    }

    fun sanitizeDisplayName(raw: String?, fallbackPubkey: String, maxLength: Int = 40): String {
        val fallback = fallbackPubkey.trim().lowercase().take(8)
        if (raw.isNullOrBlank() || maxLength <= 0) return fallback
        val sb = StringBuilder(minOf(raw.length, maxLength))
        var i = 0
        var lastWasSpace = true
        while (i < raw.length && sb.length < maxLength) {
            val ch = raw[i]
            if (Character.isHighSurrogate(ch)) {
                if (i + 1 < raw.length && Character.isLowSurrogate(raw[i + 1])) {
                    val cp = Character.toCodePoint(ch, raw[i + 1])
                    val type = Character.getType(cp)
                    val isBad = type == Character.CONTROL.toInt() ||
                        type == Character.FORMAT.toInt() ||
                        type == Character.LINE_SEPARATOR.toInt() ||
                        type == Character.PARAGRAPH_SEPARATOR.toInt() ||
                        type == Character.SURROGATE.toInt() ||
                        type == Character.PRIVATE_USE.toInt() ||
                        type == Character.UNASSIGNED.toInt()
                    if (!isBad && sb.length + 2 <= maxLength) {
                        sb.append(ch).append(raw[i + 1])
                        lastWasSpace = false
                    }
                    i += 2
                    continue
                }
                i++
                continue
            }
            if (Character.isLowSurrogate(ch)) {
                i++
                continue
            }
            if (CONTROL_OR_FORMAT_REGEX.containsMatchIn(ch.toString())) {
                if (!lastWasSpace && sb.length < maxLength) {
                    sb.append(' ')
                    lastWasSpace = true
                }
                i++
                continue
            }
            if (ch.isWhitespace()) {
                if (!lastWasSpace && sb.length < maxLength) {
                    sb.append(' ')
                    lastWasSpace = true
                }
                i++
                continue
            }
            sb.append(ch)
            lastWasSpace = false
            i++
        }
        val cleaned = sb.toString().trim()
        return cleaned.ifEmpty { fallback }
    }

    internal fun isValidPayloadKey(key: String): Boolean =
        key.length in 1..MAX_KEY_LENGTH &&
            PAYLOAD_KEY_REGEX.matches(key) &&
            !CONTROL_OR_FORMAT_REGEX.containsMatchIn(key)

    internal fun isValidPayloadValue(value: String): Boolean =
        value.length <= MAX_VALUE_LENGTH &&
            !CONTROL_OR_FORMAT_REGEX.containsMatchIn(value) &&
            !hasUnpairedSurrogate(value)

    private fun hasUnpairedSurrogate(value: String): Boolean {
        var i = 0
        while (i < value.length) {
            val ch = value[i]
            if (Character.isHighSurrogate(ch)) {
                if (i + 1 >= value.length || !Character.isLowSurrogate(value[i + 1])) return true
                i += 2
                continue
            }
            if (Character.isLowSurrogate(ch)) return true
            i++
        }
        return false
    }

    private fun readStrictLong(reader: JsonReader): Long? {
        if (reader.peek() != JsonToken.NUMBER) return null
        val raw = reader.nextString()
        if (raw.isEmpty()) return null
        if (raw != "0" && (raw.startsWith("0") || raw.startsWith("+") || !raw.all { it in '0'..'9' })) {
            return null
        }
        return raw.toLongOrNull()
    }

    private fun decodeStrictUtf8(bytes: ByteArray): String? = try {
        Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes))
            .toString()
    } catch (_: CharacterCodingException) {
        null
    }
}
