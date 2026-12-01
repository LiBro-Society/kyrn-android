package com.bitchat.android.kaspa.core

import java.io.File
import java.io.InputStream
import java.security.MessageDigest
import java.text.Normalizer
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Pure Kotlin BIP-39 implementation (English 2048-word list, 12..24 words, NFKD PBKDF2-HMAC-SHA512).
 * Zero Android dependencies so both `:app` and `:wear` and headless JVM tests run identically.
 */
object Bip39 {
    const val EXPECTED_WORDLIST_SHA256 =
        "2f5eed53a4727b4bf8880d8f3f199efc90e58503646d9ff8eff3a2ed3b24dbda"
    private const val PBKDF2_ROUNDS = 2048

    private data class WordListCache(
        val words: List<String>,
        val indexByWord: Map<String, Int>
    )

    @Volatile
    private var cache: WordListCache? = null

    @Volatile
    internal var disableFileFallbackForTests: Boolean = false

    internal fun clearCacheForTests() {
        cache = null
    }

    fun loadWordList(stream: InputStream): List<String> {
        val raw = stream.bufferedReader(Charsets.UTF_8).readText().replace("\r\n", "\n")
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(raw.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        require(digest == EXPECTED_WORDLIST_SHA256) { "BIP-39 English wordlist digest mismatch" }
        val words = raw.split('\n').map { it.trim() }.filter { it.isNotEmpty() }
        require(words.size == 2048) { "Expected 2048 BIP-39 words, got ${words.size}" }
        cache = WordListCache(words, words.withIndex().associate { (idx, w) -> w to idx })
        return words
    }

    fun words(): List<String> {
        cache?.let { return it.words }
        synchronized(this) {
            cache?.let { return it.words }
            if (disableFileFallbackForTests) {
                throw IllegalStateException("BIP-39 wordlist unavailable (disabled for tests)")
            }
            val fallbackStream =
                Bip39::class.java.classLoader?.getResourceAsStream("bip39-wordlist-english.txt")
                    ?: File("src/main/assets/bip39-wordlist-english.txt").takeIf { it.exists() }?.inputStream()
                    ?: File("app/src/main/assets/bip39-wordlist-english.txt").takeIf { it.exists() }?.inputStream()
                    ?: throw IllegalStateException("BIP-39 wordlist not loaded; call Bip39.loadWordList(context.assets.open(...)) first")
            return fallbackStream.use { loadWordList(it) }
        }
    }

    private fun indexMap(): Map<String, Int> {
        words()
        return cache!!.indexByWord
    }

    fun entropyToMnemonic(entropy: ByteArray): List<String> {
        require(entropy.size in intArrayOf(16, 20, 24, 28, 32)) {
            "Invalid BIP-39 entropy length: ${entropy.size}"
        }
        val wordList = words()
        val hash = MessageDigest.getInstance("SHA-256").digest(entropy)
        val entBits = entropy.size * 8
        val checksumBits = entBits / 32
        val combined = entropy + hash

        val wordCount = (entBits + checksumBits) / 11
        return List(wordCount) { wIdx ->
            var idx = 0
            for (bitOffset in 0 until 11) {
                val globalBit = wIdx * 11 + bitOffset
                val byteVal = combined[globalBit ushr 3].toInt() and 0xff
                val bit = (byteVal ushr (7 - (globalBit and 7))) and 1
                idx = (idx shl 1) or bit
            }
            wordList[idx]
        }
    }

    fun mnemonicToEntropy(words: List<String>): ByteArray {
        require(words.size in intArrayOf(12, 15, 18, 21, 24)) {
            "Invalid mnemonic word count: ${words.size}"
        }
        val map = indexMap()
        val indices = IntArray(words.size) { i ->
            val clean = words[i].trim().lowercase()
            map[clean] ?: throw IllegalArgumentException("Unknown BIP-39 word at index $i")
        }
        val totalBits = words.size * 11
        val checksumBits = totalBits / 33
        val entBytes = (totalBits - checksumBits) / 8

        val packed = ByteArray((totalBits + 7) / 8)
        var bitPos = 0
        for (idx in indices) {
            for (shift in 10 downTo 0) {
                if (((idx ushr shift) and 1) != 0) {
                    val byteIdx = bitPos ushr 3
                    val bitMask = 1 shl (7 - (bitPos and 7))
                    packed[byteIdx] = (packed[byteIdx].toInt() or bitMask).toByte()
                }
                bitPos++
            }
        }

        val entropy = packed.copyOfRange(0, entBytes)
        val expectedHash = MessageDigest.getInstance("SHA-256").digest(entropy)
        val expectedChecksumMask = (0xff shl (8 - checksumBits)) and 0xff
        val actualChecksumBits = packed[entBytes].toInt() and expectedChecksumMask
        val expectedChecksumBits = expectedHash[0].toInt() and expectedChecksumMask
        require(actualChecksumBits == expectedChecksumBits) { "Invalid BIP-39 checksum" }
        return entropy
    }

    fun isValidMnemonic(words: List<String>): Boolean = try {
        mnemonicToEntropy(words)
        true
    } catch (_: Exception) {
        false
    }

    fun isValidMnemonic(phrase: String): Boolean =
        isValidMnemonic(phrase.trim().split(Regex("\\s+")).filter { it.isNotEmpty() })

    /**
     * BIP-39 seed via PBKDF2-HMAC-SHA512 (2048 rounds), NFKD-normalizing both mnemonic and passphrase
     * directly over UTF-8 bytes so behavior is identical on every JVM and Android API level.
     */
    fun mnemonicToSeed(words: List<String>, passphrase: String = ""): ByteArray =
        mnemonicToSeed(words.joinToString(" "), passphrase)

    fun mnemonicToSeed(phrase: String, passphrase: String = ""): ByteArray {
        val normMnemonic = Normalizer.normalize(phrase.trim().replace(Regex("\\s+"), " "), Normalizer.Form.NFKD)
        val normPass = Normalizer.normalize(passphrase, Normalizer.Form.NFKD)
        val mac = Mac.getInstance("HmacSHA512")
        mac.init(SecretKeySpec(normMnemonic.toByteArray(Charsets.UTF_8), "HmacSHA512"))
        val salt = ("mnemonic$normPass").toByteArray(Charsets.UTF_8)
        // BIP-39 seeds are 64 bytes = 1 HMAC-SHA512 PBKDF2 block (INT_32_BE(1)).
        var u = mac.doFinal(salt + byteArrayOf(0, 0, 0, 1))
        val out = u.copyOf()
        repeat(PBKDF2_ROUNDS - 1) {
            u = mac.doFinal(u)
            for (i in out.indices) {
                out[i] = (out[i].toInt() xor u[i].toInt()).toByte()
            }
        }
        return out
    }
}
