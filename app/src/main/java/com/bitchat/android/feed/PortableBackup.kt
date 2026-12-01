package com.bitchat.android.feed

import android.util.Base64
import com.bitchat.android.nostr.NostrCrypto
import com.google.gson.Gson
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import org.bouncycastle.crypto.InvalidCipherTextException
import org.bouncycastle.crypto.generators.Argon2BytesGenerator
import org.bouncycastle.crypto.modes.ChaCha20Poly1305
import org.bouncycastle.crypto.params.AEADParameters
import org.bouncycastle.crypto.params.Argon2Parameters
import org.bouncycastle.crypto.params.KeyParameter
import java.security.SecureRandom

/**
 * Password-encrypted portable backup containing both the Nostr account key and the separate
 * Kaspa wallet seed. Uses Argon2id KDF + ChaCha20-Poly1305 AEAD (both via BouncyCastle).
 */
object PortableBackup {
    const val FORMAT_VERSION = 1
    const val DEFAULT_MEMORY_POW_OF_TWO = 16 // 64 MiB
    const val DEFAULT_ITERATIONS = 3
    const val DEFAULT_PARALLELISM = 1
    const val MIN_PASSWORD_LENGTH = 10
    const val MAX_BACKUP_BYTES = 65_536
    const val PASSWORD_WARNING =
        "Use a long password. Anyone with this file and your password can take your money and your account."

    fun isPasswordStrongEnough(password: String): Boolean =
        password.isNotBlank() && password.length >= MIN_PASSWORD_LENGTH

    private const val SALT_BYTES = 16
    private const val NONCE_BYTES = 12
    private const val KEY_BYTES = 32
    private const val MAC_BITS = 128

    private val random = SecureRandom()
    private val gson = Gson()

    sealed class RestoreResult {
        data class Ok(
            val accountPrivateKeyHex: String,
            val walletSeedHex: String,
            val createdAt: Long
        ) : RestoreResult() {
            override fun toString(): String = "RestoreResult.Ok(createdAt=$createdAt)"
        }

        object WrongPassword : RestoreResult()
        object InvalidFile : RestoreResult()
    }

    fun encrypt(
        accountPrivateKeyHex: String,
        walletSeedHex: String,
        password: String,
        createdAtSec: Long = System.currentTimeMillis() / 1000L
    ): String = encrypt(
        accountPrivateKeyHex = accountPrivateKeyHex,
        walletSeedHex = walletSeedHex,
        password = password,
        createdAtSec = createdAtSec,
        memoryPowOfTwo = DEFAULT_MEMORY_POW_OF_TWO,
        iterations = DEFAULT_ITERATIONS,
        parallelism = DEFAULT_PARALLELISM
    )

    internal fun encrypt(
        accountPrivateKeyHex: String,
        walletSeedHex: String,
        password: String,
        createdAtSec: Long = System.currentTimeMillis() / 1000L,
        memoryPowOfTwo: Int,
        iterations: Int = DEFAULT_ITERATIONS,
        parallelism: Int = DEFAULT_PARALLELISM
    ): String {
        val normPriv = accountPrivateKeyHex.trim().lowercase()
        val normSeed = walletSeedHex.trim().lowercase()
        require(NostrCrypto.isValidPrivateKey(normPriv)) { "Invalid account key" }
        require(AccountBinding.isValidWalletSeedHex(normSeed)) { "Invalid wallet seed" }
        require(isPasswordStrongEnough(password)) {
            "Password must be at least $MIN_PASSWORD_LENGTH characters and not blank"
        }
        require(memoryPowOfTwo in 8..DEFAULT_MEMORY_POW_OF_TWO) { "Invalid Argon2 memory cost" }
        require(iterations in 1..DEFAULT_ITERATIONS) { "Invalid Argon2 iterations" }
        require(parallelism in 1..DEFAULT_PARALLELISM) { "Invalid Argon2 parallelism" }

        val salt = ByteArray(SALT_BYTES).also { random.nextBytes(it) }
        val nonce = ByteArray(NONCE_BYTES).also { random.nextBytes(it) }
        val saltB64 = Base64.encodeToString(salt, Base64.NO_WRAP)
        val nonceB64 = Base64.encodeToString(nonce, Base64.NO_WRAP)

        val key = try {
            deriveKey(password, salt, memoryPowOfTwo, iterations, parallelism)
        } catch (e: OutOfMemoryError) {
            throw IllegalStateException("Not enough memory to encrypt backup", e)
        }
        val aad = headerAad(FORMAT_VERSION, memoryPowOfTwo, iterations, parallelism, saltB64)

        val inner = JsonObject().apply {
            addProperty("v", FORMAT_VERSION)
            addProperty("account_privkey", normPriv)
            addProperty("wallet_seed", normSeed)
            addProperty("created_at", createdAtSec)
        }
        val plaintext = gson.toJson(inner).toByteArray(Charsets.UTF_8)

        val out = try {
            val cipher = ChaCha20Poly1305()
            cipher.init(true, AEADParameters(KeyParameter(key), MAC_BITS, nonce, aad))
            val encrypted = ByteArray(cipher.getOutputSize(plaintext.size))
            val written = cipher.processBytes(plaintext, 0, plaintext.size, encrypted, 0)
            cipher.doFinal(encrypted, written)
            encrypted
        } finally {
            key.fill(0)
            plaintext.fill(0)
        }

        val envelope = JsonObject().apply {
            addProperty("v", FORMAT_VERSION)
            addProperty("kdf", "argon2id")
            addProperty("m", memoryPowOfTwo)
            addProperty("t", iterations)
            addProperty("p", parallelism)
            addProperty("salt", saltB64)
            addProperty("nonce", nonceB64)
            addProperty("ct", Base64.encodeToString(out, Base64.NO_WRAP))
        }
        return gson.toJson(envelope)
    }

    fun decrypt(backupText: String, password: String): RestoreResult {
        if (backupText.length > MAX_BACKUP_BYTES) return RestoreResult.InvalidFile
        if (password.isEmpty()) return RestoreResult.WrongPassword

        val version: Int
        val kdf: String
        val m: Int
        val t: Int
        val p: Int
        val saltB64: String
        val nonceB64: String
        val ctB64: String
        try {
            val parsed = JsonParser.parseString(backupText.trim())
            if (!parsed.isJsonObject) return RestoreResult.InvalidFile
            val obj = parsed.asJsonObject
            version = obj.exactIntOrNull("v") ?: return RestoreResult.InvalidFile
            kdf = obj.exactStringOrNull("kdf") ?: return RestoreResult.InvalidFile
            if (version != FORMAT_VERSION || kdf != "argon2id") return RestoreResult.InvalidFile

            m = obj.exactIntOrNull("m") ?: return RestoreResult.InvalidFile
            t = obj.exactIntOrNull("t") ?: return RestoreResult.InvalidFile
            p = obj.exactIntOrNull("p") ?: return RestoreResult.InvalidFile
            if (m !in 8..DEFAULT_MEMORY_POW_OF_TWO || t !in 1..DEFAULT_ITERATIONS || p !in 1..DEFAULT_PARALLELISM) {
                return RestoreResult.InvalidFile
            }

            saltB64 = obj.exactStringOrNull("salt") ?: return RestoreResult.InvalidFile
            nonceB64 = obj.exactStringOrNull("nonce") ?: return RestoreResult.InvalidFile
            ctB64 = obj.exactStringOrNull("ct") ?: return RestoreResult.InvalidFile
        } catch (_: Exception) {
            return RestoreResult.InvalidFile
        }

        val salt = try { Base64.decode(saltB64, Base64.DEFAULT) } catch (_: Exception) { return RestoreResult.InvalidFile }
        val nonce = try { Base64.decode(nonceB64, Base64.DEFAULT) } catch (_: Exception) { return RestoreResult.InvalidFile }
        val ciphertext = try { Base64.decode(ctB64, Base64.DEFAULT) } catch (_: Exception) { return RestoreResult.InvalidFile }
        if (salt.size != SALT_BYTES || nonce.size != NONCE_BYTES || ciphertext.size < MAC_BITS / 8) {
            return RestoreResult.InvalidFile
        }

        val key = try {
            deriveKey(password, salt, m, t, p)
        } catch (_: OutOfMemoryError) {
            return RestoreResult.InvalidFile
        } catch (_: Exception) {
            return RestoreResult.InvalidFile
        }
        val aad = headerAad(version, m, t, p, saltB64)

        val cipher = ChaCha20Poly1305()
        val plain = try {
            cipher.init(false, AEADParameters(KeyParameter(key), MAC_BITS, nonce, aad))
            ByteArray(cipher.getOutputSize(ciphertext.size))
        } catch (_: Exception) {
            key.fill(0)
            return RestoreResult.InvalidFile
        }

        return try {
            val len = try {
                val processed = cipher.processBytes(ciphertext, 0, ciphertext.size, plain, 0)
                processed + cipher.doFinal(plain, processed)
            } catch (_: InvalidCipherTextException) {
                return RestoreResult.WrongPassword
            } catch (_: Exception) {
                return RestoreResult.InvalidFile
            }
            val parsedPayload = JsonParser.parseString(String(plain, 0, len, Charsets.UTF_8))
            if (!parsedPayload.isJsonObject) return RestoreResult.InvalidFile
            val payload = parsedPayload.asJsonObject
            val priv = payload.exactStringOrNull("account_privkey")?.trim()?.lowercase()
                ?: return RestoreResult.InvalidFile
            val seed = payload.exactStringOrNull("wallet_seed")?.trim()?.lowercase()
                ?: return RestoreResult.InvalidFile
            val createdAt = if (payload.has("created_at")) {
                payload.exactLongOrNull("created_at") ?: return RestoreResult.InvalidFile
            } else {
                0L
            }
            if (!NostrCrypto.isValidPrivateKey(priv) || !AccountBinding.isValidWalletSeedHex(seed)) {
                return RestoreResult.InvalidFile
            }
            RestoreResult.Ok(priv, seed, createdAt)
        } catch (_: Exception) {
            RestoreResult.InvalidFile
        } finally {
            key.fill(0)
            plain.fill(0)
        }
    }

    private fun JsonObject.exactIntOrNull(name: String): Int? {
        val el = get(name) ?: return null
        if (!el.isJsonPrimitive) return null
        val prim = el.asJsonPrimitive
        if (!prim.isNumber) return null
        val raw = prim.asString
        if ('.' in raw || 'e' in raw || 'E' in raw) return null
        return raw.toIntOrNull()
    }

    private fun JsonObject.exactLongOrNull(name: String): Long? {
        val el = get(name) ?: return null
        if (!el.isJsonPrimitive) return null
        val prim = el.asJsonPrimitive
        if (!prim.isNumber) return null
        val raw = prim.asString
        if ('.' in raw || 'e' in raw || 'E' in raw) return null
        return raw.toLongOrNull()
    }

    private fun JsonObject.exactStringOrNull(name: String): String? {
        val el = get(name) ?: return null
        if (!el.isJsonPrimitive) return null
        val prim = el.asJsonPrimitive
        if (!prim.isString) return null
        return prim.asString
    }

    private fun deriveKey(password: String, salt: ByteArray, m: Int, t: Int, p: Int): ByteArray {
        val params = Argon2Parameters.Builder(Argon2Parameters.ARGON2_id)
            .withVersion(Argon2Parameters.ARGON2_VERSION_13)
            .withSalt(salt)
            .withMemoryPowOfTwo(m)
            .withIterations(t)
            .withParallelism(p)
            .build()
        val gen = Argon2BytesGenerator()
        gen.init(params)
        val pwBytes = password.toByteArray(Charsets.UTF_8)
        val out = ByteArray(KEY_BYTES)
        try {
            gen.generateBytes(pwBytes, out)
            return out
        } finally {
            pwBytes.fill(0)
        }
    }

    private fun headerAad(version: Int, m: Int, t: Int, p: Int, saltB64: String): ByteArray =
        "pb-v$version:$m:$t:$p:$saltB64".toByteArray(Charsets.UTF_8)
}
