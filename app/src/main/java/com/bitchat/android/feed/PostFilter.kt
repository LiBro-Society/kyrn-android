package com.bitchat.android.feed

import com.google.gson.GsonBuilder
import com.google.gson.JsonElement
import com.google.gson.Strictness

/**
 * Small, pure rules that keep unreadable junk (long unbroken blocks of base64 or hex data, raw
 * machine JSON objects/arrays) and one account flooding the list off Home. Deliberately
 * conservative: normal posts in any language, including ones with long links or no spaces between
 * words, must pass.
 */
object PostFilter {
    private const val MIN_BLOB_TOKEN = 100
    private const val MIN_LONG_TEXT = 200
    private const val BLOB_RATIO = 0.97
    private const val LONG_TEXT_RATIO = 0.92
    private const val MAX_WHITESPACE_RATIO = 0.01

    private val strictGson = GsonBuilder().setStrictness(Strictness.STRICT).create()

    /** Prefixes of legitimate long tokens (links, invoices, nostr references). */
    private val EXEMPT_PREFIXES = listOf(
        "http://", "https://", "nostr:", "lnbc", "lnurl", "lntb", "cashu", "npub1", "nprofile1",
        "nevent1", "note1", "naddr1", "ws://", "wss://", "data:image"
    )

    /** True if [text] looks like readable text and may be shown. */
    fun isReadable(text: String): Boolean {
        val t = text.trim()
        if (t.isEmpty()) return false
        if (isRawJson(t)) return false

        val tokens = t.split(Regex("\\s+"))
        if (tokens.size == 1) {
            val tok = tokens[0]
            val lower = tok.lowercase()
            if (!EXEMPT_PREFIXES.any { lower.startsWith(it) } &&
                tok.length > 60 &&
                (tok.contains('.') || tok.contains('_')) &&
                tok.all {
                    it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' ||
                        it == '.' || it == '_' || it == '-' || it == '+' || it == '/' || it == '='
                }
            ) {
                return false
            }
        }
        if (isBotSelftestOrHexProbe(tokens)) return false
        if (t.length < MIN_BLOB_TOKEN) return true

        // A single very long token made almost only of base64/hex characters.
        val rest = ArrayList<String>()
        for (token in tokens) {
            val lower = token.lowercase()
            if (EXEMPT_PREFIXES.any { lower.startsWith(it) }) continue
            rest.add(token)
            if (token.length >= MIN_BLOB_TOKEN && blobRatio(token) >= BLOB_RATIO) return false
        }

        // A long text with almost no spaces that is overwhelmingly base64/hex characters
        // (links and invoices are left out of this count).
        val body = rest.joinToString(" ")
        if (body.length >= MIN_LONG_TEXT) {
            val spaces = body.count { it.isWhitespace() }
            if (spaces.toDouble() / body.length < MAX_WHITESPACE_RATIO && blobRatio(body) >= LONG_TEXT_RATIO) return false
        }
        return true
    }

    private fun isBotSelftestOrHexProbe(tokens: List<String>): Boolean {
        if (tokens.size !in 2..4) return false
        val last = tokens.last()
        val isHexToken = last.length >= 12 &&
            last.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' } &&
            (last.length >= 16 || last.any { it in 'a'..'f' || it in 'A'..'F' })
        if (!isHexToken) return false
        val label = tokens.dropLast(1)
        val labelLen = label.sumOf { it.length }
        val labelValid = label.all { w ->
            w.all { it.isLetterOrDigit() || it == '-' || it == '_' || it == ':' || it == '.' }
        }
        return labelLen in 1..40 && labelValid
    }

    private fun isRawJson(t: String): Boolean {
        val looksObject = t.startsWith("{") && t.endsWith("}")
        val looksArray = t.startsWith("[") && t.endsWith("]")
        if (!looksObject && !looksArray) return false
        return try {
            val el = strictGson.fromJson(t, JsonElement::class.java)
            el != null && ((looksObject && el.isJsonObject) || (looksArray && el.isJsonArray))
        } catch (_: Exception) {
            false
        }
    }

    /** Share of characters that are ASCII letters, digits or the base64 symbols + / = - _ . */
    private fun blobRatio(s: String): Double {
        if (s.isEmpty()) return 0.0
        val hits = s.count { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '+' || it == '/' || it == '=' || it == '-' || it == '_' }
        return hits.toDouble() / s.length
    }

    /** Keeps at most [max] posts per author, in the order given (newest first). */
    fun capPerAuthor(posts: List<FeedPost>, max: Int): List<FeedPost> {
        val counts = HashMap<String, Int>()
        return posts.filter { p ->
            val n = (counts[p.pubkey] ?: 0) + 1
            counts[p.pubkey] = n
            n <= max
        }
    }
}
