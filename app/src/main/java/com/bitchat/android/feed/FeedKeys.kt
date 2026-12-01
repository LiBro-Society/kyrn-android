package com.bitchat.android.feed

import com.bitchat.android.nostr.Bech32
import com.bitchat.android.nostr.NostrCrypto
import com.bitchat.android.nostr.hexToByteArray

/**
 * Parsing and formatting of Nostr keys for the public account.
 * Pure Kotlin: no Android classes, no logging (nothing here may ever write a key to a log).
 */
object FeedKeys {

    enum class Problem { EMPTY, NOT_A_KEY, PUBLIC_KEY_GIVEN, SECRET_KEY_GIVEN, ENCRYPTED_KEY, INVALID_KEY }

    const val SECRET_KEY_WARNING =
        "That was your secret key. Never paste it outside the import screen. It was not sent anywhere."

    sealed class ParseResult {
        data class Ok(val privateKeyHex: String, val publicKeyHex: String) : ParseResult() {
            override fun toString(): String = "Ok(publicKeyHex=$publicKeyHex)"
        }
        data class Error(val problem: Problem) : ParseResult()
    }

    sealed class PublicParseResult {
        data class Ok(val publicKeyHex: String) : PublicParseResult()
        data class Error(val problem: Problem) : PublicParseResult()
    }

    private val HEX64 = Regex("^[0-9a-fA-F]{64}$")

    /** Accepts `nsec1...` (optionally with a `nostr:` prefix) or 64 hex characters. */
    fun parsePrivateKey(input: String): ParseResult {
        val t = cleaned(input)
        if (t.isEmpty()) return ParseResult.Error(Problem.EMPTY)

        val hex: String = when {
            HEX64.matches(t) -> t.lowercase()
            t.startsWith("nsec1", ignoreCase = true) -> {
                val bytes = decodeBech32(t, "nsec") ?: return ParseResult.Error(Problem.NOT_A_KEY)
                bytes.toHex()
            }
            t.startsWith("npub1", ignoreCase = true) -> return ParseResult.Error(Problem.PUBLIC_KEY_GIVEN)
            t.startsWith("ncryptsec1", ignoreCase = true) -> return ParseResult.Error(Problem.ENCRYPTED_KEY)
            else -> return ParseResult.Error(Problem.NOT_A_KEY)
        }
        if (!NostrCrypto.isValidPrivateKey(hex)) return ParseResult.Error(Problem.INVALID_KEY)
        val pub = try {
            NostrCrypto.derivePublicKey(hex)
        } catch (e: Exception) {
            return ParseResult.Error(Problem.INVALID_KEY)
        }
        return ParseResult.Ok(hex, pub)
    }

    fun isSecretKeyInput(input: String, ownPublicKeyHex: String? = null): Boolean {
        val normOwn = ownPublicKeyHex?.trim()?.lowercase()?.takeIf { HEX64.matches(it) }
        val candidates = buildList {
            val whole = cleaned(input)
            if (whole.isNotEmpty()) add(whole)
            input.trim().split(Regex("\\s+")).forEach { part ->
                val tok = cleaned(part)
                if (tok.isNotEmpty()) add(tok)
            }
        }
        return candidates.any { tok ->
            if (tok.startsWith("nsec1", ignoreCase = true) || tok.startsWith("ncryptsec1", ignoreCase = true)) {
                return@any true
            }
            if (normOwn != null && HEX64.matches(tok)) {
                val lower = tok.lowercase()
                if (NostrCrypto.isValidPrivateKey(lower)) {
                    val derived = try { NostrCrypto.derivePublicKey(lower) } catch (_: Exception) { null }
                    if (derived != null && derived.equals(normOwn, ignoreCase = true)) {
                        return@any true
                    }
                }
            }
            false
        }
    }

    /** If [input] is an `nsec1…` or the active account's 64-hex secret key, returns `""` plus warning text. */
    fun guardPublicInput(input: String, ownPublicKeyHex: String? = null): Pair<String, String?> =
        if (isSecretKeyInput(input, ownPublicKeyHex)) "" to SECRET_KEY_WARNING else input to null

    /** Accepts `npub1...` (optionally with a `nostr:` prefix) or 64 hex characters (excluding own secret key). */
    fun parsePublicKey(input: String, ownPublicKeyHex: String? = null): PublicParseResult {
        val t = cleaned(input)
        if (t.isEmpty()) return PublicParseResult.Error(Problem.EMPTY)
        if (isSecretKeyInput(t, ownPublicKeyHex)) return PublicParseResult.Error(Problem.SECRET_KEY_GIVEN)
        val hex: String = when {
            HEX64.matches(t) -> t.lowercase()
            t.startsWith("npub1", ignoreCase = true) -> {
                val bytes = decodeBech32(t, "npub") ?: return PublicParseResult.Error(Problem.NOT_A_KEY)
                bytes.toHex()
            }
            else -> return PublicParseResult.Error(Problem.NOT_A_KEY)
        }
        if (!NostrCrypto.isValidPublicKey(hex)) return PublicParseResult.Error(Problem.INVALID_KEY)
        return PublicParseResult.Ok(hex)
    }

    fun nsecOf(privateKeyHex: String): String = Bech32.encode("nsec", privateKeyHex.hexToByteArray())

    fun npubOf(publicKeyHex: String): String = Bech32.encode("npub", publicKeyHex.hexToByteArray())

    /** NIP-19 `note1…` form of a 64-hex event id. */
    fun noteIdOf(eventIdHex: String): String = Bech32.encode("note", eventIdHex.hexToByteArray())

    /** "npub1abcdef…uvwxyz" for display. */
    fun shortNpub(publicKeyHex: String): String {
        val n = npubOf(publicKeyHex)
        return if (n.length <= 20) n else n.take(11) + "…" + n.takeLast(6)
    }

    private fun cleaned(input: String): String = input.trim().removePrefix("nostr:").removePrefix("NOSTR:").trim()

    /** Bech32 text must be all lower or all upper case (a QR code may be upper case). */
    private fun decodeBech32(text: String, expectedHrp: String): ByteArray? {
        if (text != text.lowercase() && text != text.uppercase()) return null
        return try {
            val (hrp, data) = Bech32.decode(text.lowercase())
            if (hrp != expectedHrp || data.size != 32) null else data
        } catch (e: Exception) {
            null
        }
    }

    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }
}
