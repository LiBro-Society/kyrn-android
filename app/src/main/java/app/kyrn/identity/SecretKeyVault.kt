package app.kyrn.identity

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Log
import app.kyrn.BuildConfig
import com.google.crypto.tink.subtle.XChaCha20Poly1305
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.GeneralSecurityException
import java.security.KeyStore
import java.security.ProviderException
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

internal sealed class VaultReadResult {
    data class Present(val bytes: ByteArray) : VaultReadResult() {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is Present) return false
            return bytes.contentEquals(other.bytes)
        }

        override fun hashCode(): Int = bytes.contentHashCode()
        override fun toString(): String = "Present(len=${bytes.size})"
    }

    data object Absent : VaultReadResult()
    data object Unreadable : VaultReadResult()
}

internal sealed class RawVaultSnapshot {
    data class Bytes(val data: ByteArray) : RawVaultSnapshot() {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is Bytes) return false
            return data.contentEquals(other.data)
        }

        override fun hashCode(): Int = data.contentHashCode()
        override fun toString(): String = "Bytes(len=${data.size})"
    }

    data object OversizedCorrupt : RawVaultSnapshot()
}

internal interface SecretVault {
    val name: String
    fun existsOnDisk(): Boolean
    fun read(validator: (ByteArray) -> Boolean): VaultReadResult
    fun write(
        secret: ByteArray,
        overwriteUnreadable: Boolean = false,
        destroySupersededKekOnCommit: Boolean = true
    ): Boolean
    fun snapshotRaw(): RawVaultSnapshot?
    fun restoreRaw(snapshot: RawVaultSnapshot): Boolean
    fun commitDeferredCleanup()
    fun delete(): Boolean
    fun cleanupAsideFiles(): Boolean
}

internal interface VaultKekProvider {
    fun wrapDek(alias: String, dek: ByteArray, aad: ByteArray): ByteArray

    fun unwrapDek(alias: String, wrappedDek: ByteArray, aad: ByteArray): ByteArray

    fun destroyKey(alias: String): Boolean
}

internal class AndroidKeystoreKekProvider(
    private val context: Context
) : VaultKekProvider {
    companion object {
        private const val TAG = "VaultKekProvider"
        private const val KEYSTORE_PROVIDER = "AndroidKeyStore"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val ENVELOPE_VERSION: Byte = 1
        private const val GCM_TAG_BITS = 128
        private const val IV_BYTES = 12
        private val keystoreLock = Any()
    }

    override fun wrapDek(alias: String, dek: ByteArray, aad: ByteArray): ByteArray {
        val key = getOrCreateKey(alias)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key)
        cipher.updateAAD(aad)
        val ciphertext = cipher.doFinal(dek)
        val iv = cipher.iv
        check(iv != null && iv.size == IV_BYTES) { "Unexpected AES-GCM IV length" }
        val out = ByteArray(1 + IV_BYTES + ciphertext.size)
        out[0] = ENVELOPE_VERSION
        System.arraycopy(iv, 0, out, 1, IV_BYTES)
        System.arraycopy(ciphertext, 0, out, 1 + IV_BYTES, ciphertext.size)
        return out
    }

    override fun unwrapDek(alias: String, wrappedDek: ByteArray, aad: ByteArray): ByteArray {
        require(wrappedDek.size > 1 + IV_BYTES + 16) { "Wrapped DEK envelope truncated" }
        require(wrappedDek[0] == ENVELOPE_VERSION) { "Unsupported wrapped DEK version" }
        val key = loadExistingKey(alias)
            ?: throw GeneralSecurityException("Keystore alias missing for $alias")
        val iv = wrappedDek.copyOfRange(1, 1 + IV_BYTES)
        val ciphertext = wrappedDek.copyOfRange(1 + IV_BYTES, wrappedDek.size)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
        cipher.updateAAD(aad)
        return cipher.doFinal(ciphertext)
    }

    override fun destroyKey(alias: String): Boolean = synchronized(keystoreLock) {
        try {
            val ks = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
            if (ks.containsAlias(alias)) {
                ks.deleteEntry(alias)
            }
            !ks.containsAlias(alias)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to destroy vault KEK: ${e.javaClass.simpleName}")
            false
        }
    }

    private fun loadExistingKey(alias: String): SecretKey? = synchronized(keystoreLock) {
        val ks = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
        if (!ks.containsAlias(alias)) return@synchronized null
        ks.getKey(alias, null) as? SecretKey
    }

    private fun getOrCreateKey(alias: String): SecretKey = synchronized(keystoreLock) {
        val ks = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
        (ks.getKey(alias, null) as? SecretKey)?.let { return@synchronized it }
        generateKey(alias)
    }

    private fun generateKey(alias: String): SecretKey {
        val hasStrongBox = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && try {
            context.applicationContext.packageManager?.hasSystemFeature(
                PackageManager.FEATURE_STRONGBOX_KEYSTORE
            ) == true
        } catch (_: Exception) {
            false
        }
        if (hasStrongBox) {
            try {
                return generateKeyWithSpec(alias, strongBox = true)
            } catch (e: Exception) {
                if (e is ProviderException || e is GeneralSecurityException) {
                    Log.w(TAG, "StrongBox unavailable for $alias; falling back to TEE")
                } else {
                    throw e
                }
            }
        }
        return generateKeyWithSpec(alias, strongBox = false)
    }

    private fun generateKeyWithSpec(alias: String, strongBox: Boolean): SecretKey {
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE_PROVIDER)
        val builder = KeyGenParameterSpec.Builder(
            alias,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .setRandomizedEncryptionRequired(true)
        if (strongBox && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            builder.setIsStrongBoxBacked(true)
        }
        generator.init(builder.build())
        return generator.generateKey()
    }
}

internal class InMemoryTestKekProvider(
    private val namespace: String,
    testOnly: Boolean
) : VaultKekProvider {
    init {
        check(BuildConfig.DEBUG) { "InMemoryTestKekProvider is debug/test-only" }
        require(testOnly) { "InMemoryTestKekProvider is test-only" }
    }

    companion object {
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val ENVELOPE_VERSION: Byte = 1
        private const val GCM_TAG_BITS = 128
        private const val IV_BYTES = 12
        private val random = SecureRandom()
        private val keysByScope = ConcurrentHashMap<String, SecretKey>()

        fun clearAllForTests() {
            keysByScope.clear()
        }
    }

    private fun scoped(alias: String): String = "$namespace::$alias"

    override fun wrapDek(alias: String, dek: ByteArray, aad: ByteArray): ByteArray {
        val key = keysByScope.computeIfAbsent(scoped(alias)) {
            val gen = KeyGenerator.getInstance("AES")
            gen.init(256, random)
            gen.generateKey()
        }
        val iv = ByteArray(IV_BYTES).also { random.nextBytes(it) }
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
        cipher.updateAAD(aad)
        val ciphertext = cipher.doFinal(dek)
        val out = ByteArray(1 + IV_BYTES + ciphertext.size)
        out[0] = ENVELOPE_VERSION
        System.arraycopy(iv, 0, out, 1, IV_BYTES)
        System.arraycopy(ciphertext, 0, out, 1 + IV_BYTES, ciphertext.size)
        return out
    }

    override fun unwrapDek(alias: String, wrappedDek: ByteArray, aad: ByteArray): ByteArray {
        require(wrappedDek.size > 1 + IV_BYTES + 16) { "Wrapped DEK envelope truncated" }
        require(wrappedDek[0] == ENVELOPE_VERSION) { "Unsupported wrapped DEK version" }
        val key = keysByScope[scoped(alias)]
            ?: throw GeneralSecurityException("Test KEK alias missing for $alias")
        val iv = wrappedDek.copyOfRange(1, 1 + IV_BYTES)
        val ciphertext = wrappedDek.copyOfRange(1 + IV_BYTES, wrappedDek.size)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
        cipher.updateAAD(aad)
        return cipher.doFinal(ciphertext)
    }

    override fun destroyKey(alias: String): Boolean {
        keysByScope.remove(scoped(alias))
        return true
    }
}

internal class TinkFileSecretVault(
    override val name: String,
    private val vaultDir: File,
    private val kekAlias: String,
    private val kekProvider: VaultKekProvider,
    private val maxSecretBytes: Int = DEFAULT_MAX_SECRET_BYTES,
    private val maxVaultFileBytes: Int = MAX_VAULT_FILE_BYTES
) : SecretVault {
    init {
        require(maxSecretBytes in 1..HARD_MAX_SECRET_BYTES) { "Invalid maxSecretBytes" }
        require(
            maxVaultFileBytes >= maxSecretBytes + MIN_ENVELOPE_OVERHEAD_BYTES &&
                maxVaultFileBytes <= HARD_MAX_VAULT_FILE_BYTES
        ) { "Invalid maxVaultFileBytes" }
    }

    companion object {
        const val ACCOUNT_VAULT_NAME = "account_vault"
        const val WALLET_VAULT_NAME = "wallet_vault"
        const val ACCOUNT_KEK_ALIAS = "kyrn_account_vault_kek_v1"
        const val WALLET_KEK_ALIAS = "kyrn_wallet_vault_kek_v1"

        private val MAGIC_V1 = byteArrayOf('K'.code.toByte(), 'Y'.code.toByte(), 'V'.code.toByte(), '1'.code.toByte())
        private val MAGIC_V2 = byteArrayOf('K'.code.toByte(), 'Y'.code.toByte(), 'V'.code.toByte(), '2'.code.toByte())
        private const val HEADER_V1_BYTES = 6
        private const val HEADER_V2_BYTES = 10
        private const val DEK_BYTES = 32
        private const val DEFAULT_MAX_SECRET_BYTES = 1024
        private const val MAX_VAULT_FILE_BYTES = 4096
        private const val HARD_MAX_SECRET_BYTES = 256 * 1024
        private const val HARD_MAX_VAULT_FILE_BYTES = HARD_MAX_SECRET_BYTES + 4096
        private const val MIN_ENVELOPE_OVERHEAD_BYTES = 128
        private val random = SecureRandom()
        private val locksByPath = ConcurrentHashMap<String, Any>()

        private fun lockKey(vaultDir: File, name: String): String {
            val canonicalDir = try {
                vaultDir.canonicalPath
            } catch (_: Exception) {
                vaultDir.absolutePath
            }
            return "$canonicalDir${File.separator}$name"
        }

        fun defaultVaultDir(context: Context): File {
            val base = checkNotNull(context.applicationContext.noBackupFilesDir) {
                "noBackupFilesDir unavailable"
            }
            return File(base, "vaults")
        }

        fun accountVault(
            context: Context,
            kekProvider: VaultKekProvider = AndroidKeystoreKekProvider(context.applicationContext)
        ): TinkFileSecretVault = TinkFileSecretVault(
            name = ACCOUNT_VAULT_NAME,
            vaultDir = defaultVaultDir(context),
            kekAlias = ACCOUNT_KEK_ALIAS,
            kekProvider = kekProvider
        )

        fun walletVault(
            context: Context,
            kekProvider: VaultKekProvider = AndroidKeystoreKekProvider(context.applicationContext)
        ): TinkFileSecretVault = TinkFileSecretVault(
            name = WALLET_VAULT_NAME,
            vaultDir = defaultVaultDir(context),
            kekAlias = WALLET_KEK_ALIAS,
            kekProvider = kekProvider
        )
    }

    private val lock: Any = locksByPath.computeIfAbsent(lockKey(vaultDir, name)) { Any() }
    private var pendingRotation: Pair<Int, Int>? = null

    internal val vaultFile: File get() = File(vaultDir, name)

    private fun kekAliasFor(gen: Int): String = if (gen <= 1) kekAlias else "${kekAlias}_g$gen"

    private fun dekAadFor(gen: Int, v1: Boolean): ByteArray =
        (if (v1) "kyrn:$name:dek:v1" else "kyrn:$name:dek:v2:$gen").toByteArray(Charsets.UTF_8)

    private fun secretAadFor(gen: Int, v1: Boolean): ByteArray =
        (if (v1) "kyrn:$name:secret:v1" else "kyrn:$name:secret:v2:$gen").toByteArray(Charsets.UTF_8)

    private fun hasMagic(blob: ByteArray, magic: ByteArray): Boolean {
        if (blob.size < magic.size) return false
        for (i in magic.indices) {
            if (blob[i] != magic[i]) return false
        }
        return true
    }

    private fun readGenerationHintLocked(file: File): Int {
        if (!file.exists()) return 1
        return try {
            val len = file.length()
            if (len < HEADER_V2_BYTES || len > maxVaultFileBytes) return 1
            val header = ByteArray(HEADER_V2_BYTES)
            file.inputStream().use { ins ->
                var read = 0
                while (read < HEADER_V2_BYTES) {
                    val n = ins.read(header, read, HEADER_V2_BYTES - read)
                    if (n <= 0) return 1
                    read += n
                }
            }
            if (!hasMagic(header, MAGIC_V2)) return 1
            val gen = ((header[4].toInt() and 0xFF) shl 24) or
                ((header[5].toInt() and 0xFF) shl 16) or
                ((header[6].toInt() and 0xFF) shl 8) or
                (header[7].toInt() and 0xFF)
            if (gen >= 1) gen else 1
        } catch (_: Exception) {
            1
        }
    }

    override fun existsOnDisk(): Boolean = synchronized(lock) { vaultFile.exists() }

    private fun readBoundedBytes(file: File, maxBytes: Int): ByteArray? {
        FileInputStream(file).use { ins ->
            val out = ByteArrayOutputStream(minOf(maxBytes, 4096))
            val chunk = ByteArray(minOf(maxBytes + 1, 8192))
            var total = 0
            while (true) {
                val toRead = minOf(chunk.size, maxBytes - total + 1)
                val n = ins.read(chunk, 0, toRead)
                if (n < 0) break
                if (n == 0) continue
                total += n
                if (total > maxBytes) return null
                out.write(chunk, 0, n)
            }
            return out.toByteArray()
        }
    }

    override fun snapshotRaw(): RawVaultSnapshot? = synchronized(lock) {
        val file = vaultFile
        if (!file.exists()) return@synchronized null
        try {
            val len = file.length()
            if (len < 0L) return@synchronized null
            if (len > maxVaultFileBytes) return@synchronized RawVaultSnapshot.OversizedCorrupt
            val bytes = readBoundedBytes(file, maxVaultFileBytes)
                ?: return@synchronized RawVaultSnapshot.OversizedCorrupt
            RawVaultSnapshot.Bytes(bytes)
        } catch (_: Exception) {
            null
        }
    }

    override fun restoreRaw(snapshot: RawVaultSnapshot): Boolean = synchronized(lock) {
        val raw = when (snapshot) {
            is RawVaultSnapshot.Bytes -> {
                if (snapshot.data.size > maxVaultFileBytes) return@synchronized false
                snapshot.data
            }
            RawVaultSnapshot.OversizedCorrupt -> ByteArray(0)
        }
        if (!vaultDir.exists() && !vaultDir.mkdirs() && !vaultDir.exists()) {
            return@synchronized false
        }
        val restored = writeAtomicLocked(vaultFile, raw)
        if (restored) {
            val onDiskGen = readGenerationHintLocked(vaultFile)
            pendingRotation?.let { (_, abortedNewGen) ->
                if (abortedNewGen != onDiskGen) {
                    runCatching { kekProvider.destroyKey(kekAliasFor(abortedNewGen)) }
                }
            }
            pendingRotation = null
        }
        restored
    }

    override fun commitDeferredCleanup() {
        synchronized(lock) {
            val onDiskGen = readGenerationHintLocked(vaultFile)
            pendingRotation?.let { (supersededOldGen, _) ->
                if (supersededOldGen != onDiskGen) {
                    runCatching { kekProvider.destroyKey(kekAliasFor(supersededOldGen)) }
                }
            }
            pendingRotation = null
        }
    }

    override fun read(validator: (ByteArray) -> Boolean): VaultReadResult = synchronized(lock) {
        val file = vaultFile
        if (!file.exists()) return@synchronized VaultReadResult.Absent
        readFileLocked(file, validator)
    }

    private fun readFileLocked(file: File, validator: (ByteArray) -> Boolean): VaultReadResult {
        val blob = try {
            val len = file.length()
            if (len <= HEADER_V1_BYTES || len > maxVaultFileBytes) {
                return VaultReadResult.Unreadable
            }
            val data = readBoundedBytes(file, maxVaultFileBytes)
                ?: return VaultReadResult.Unreadable
            if (data.size <= HEADER_V1_BYTES || data.size > maxVaultFileBytes) {
                return VaultReadResult.Unreadable
            }
            data
        } catch (_: Exception) {
            return VaultReadResult.Unreadable
        }
        var dek: ByteArray? = null
        var plaintext: ByteArray? = null
        return try {
            val isV2 = hasMagic(blob, MAGIC_V2)
            val isV1 = !isV2 && hasMagic(blob, MAGIC_V1)
            if (!isV1 && !isV2) return VaultReadResult.Unreadable

            val headerSize: Int
            val gen: Int
            val wrappedDekLen: Int
            if (isV2) {
                if (blob.size <= HEADER_V2_BYTES) return VaultReadResult.Unreadable
                headerSize = HEADER_V2_BYTES
                gen = ((blob[4].toInt() and 0xFF) shl 24) or
                    ((blob[5].toInt() and 0xFF) shl 16) or
                    ((blob[6].toInt() and 0xFF) shl 8) or
                    (blob[7].toInt() and 0xFF)
                if (gen < 1) return VaultReadResult.Unreadable
                wrappedDekLen = ((blob[8].toInt() and 0xFF) shl 8) or (blob[9].toInt() and 0xFF)
            } else {
                if (blob.size <= HEADER_V1_BYTES) return VaultReadResult.Unreadable
                headerSize = HEADER_V1_BYTES
                gen = 1
                wrappedDekLen = ((blob[4].toInt() and 0xFF) shl 8) or (blob[5].toInt() and 0xFF)
            }
            if (wrappedDekLen <= 0 || headerSize + wrappedDekLen >= blob.size) {
                return VaultReadResult.Unreadable
            }
            val wrappedDek = blob.copyOfRange(headerSize, headerSize + wrappedDekLen)
            val ciphertext = blob.copyOfRange(headerSize + wrappedDekLen, blob.size)
            dek = kekProvider.unwrapDek(kekAliasFor(gen), wrappedDek, dekAadFor(gen, v1 = isV1))
            if (dek.size != DEK_BYTES) return VaultReadResult.Unreadable
            val aead = XChaCha20Poly1305(dek)
            plaintext = aead.decrypt(ciphertext, secretAadFor(gen, v1 = isV1))
            if (plaintext.isEmpty() || plaintext.size > maxSecretBytes || !validator(plaintext)) {
                return VaultReadResult.Unreadable
            }
            VaultReadResult.Present(plaintext.copyOf())
        } catch (_: Exception) {
            VaultReadResult.Unreadable
        } finally {
            plaintext?.fill(0)
            dek?.fill(0)
        }
    }

    override fun write(
        secret: ByteArray,
        overwriteUnreadable: Boolean,
        destroySupersededKekOnCommit: Boolean
    ): Boolean = synchronized(lock) {
        if (secret.isEmpty() || secret.size > maxSecretBytes) return@synchronized false
        if (!vaultDir.exists() && !vaultDir.mkdirs() && !vaultDir.exists()) {
            return@synchronized false
        }
        val target = vaultFile
        val existedBefore = target.exists()
        val existingGen = readGenerationHintLocked(target)
        var targetGen = existingGen
        var previousBlob: ByteArray? = null
        var aside: File? = null
        var committed = false
        try {
            if (existedBefore) {
                if (overwriteUnreadable) {
                    val keepFile = File(vaultDir, "$name.unreadable-${System.currentTimeMillis()}.keep")
                    val asideBytes = try {
                        readBoundedBytes(target, maxVaultFileBytes)
                    } catch (_: Exception) {
                        return@synchronized false
                    }
                    if (asideBytes != null) {
                        keepFile.writeBytes(asideBytes)
                        if (keepFile.length() != asideBytes.size.toLong()) {
                            keepFile.delete()
                            return@synchronized false
                        }
                    } else {
                        keepFile.writeBytes(ByteArray(0))
                    }
                    aside = keepFile
                } else {
                    val existingRead = readFileLocked(target) { true }
                    try {
                        if (existingRead !is VaultReadResult.Present) {
                            return@synchronized false
                        }
                    } finally {
                        if (existingRead is VaultReadResult.Present) {
                            existingRead.bytes.fill(0)
                        }
                    }
                    previousBlob = try {
                        readBoundedBytes(target, maxVaultFileBytes) ?: return@synchronized false
                    } catch (_: Exception) {
                        return@synchronized false
                    }
                }
            }
            val blob = try {
                encryptBlobV2(secret, existingGen)
            } catch (firstErr: Exception) {
                if (!overwriteUnreadable || existingGen == Int.MAX_VALUE) throw firstErr
                val rotatedGen = existingGen + 1
                targetGen = rotatedGen
                encryptBlobV2(secret, rotatedGen)
            }
            if (!writeAtomicLocked(target, blob)) {
                return@synchronized false
            }
            val verified = when (val readBack = readFileLocked(target) { it.contentEquals(secret) }) {
                is VaultReadResult.Present -> {
                    val eq = readBack.bytes.contentEquals(secret)
                    readBack.bytes.fill(0)
                    eq
                }
                else -> false
            }
            if (!verified) {
                return@synchronized false
            }
            committed = true
            true
        } catch (_: Exception) {
            false
        } finally {
            if (!committed) {
                if (aside != null) {
                    restoreAsideLocked(aside, target)
                } else if (previousBlob != null) {
                    runCatching { writeAtomicLocked(target, previousBlob) }
                } else if (!existedBefore) {
                    runCatching { target.delete() }
                }
                if (targetGen != existingGen) {
                    runCatching { kekProvider.destroyKey(kekAliasFor(targetGen)) }
                }
            } else {
                if (aside != null) {
                    runCatching { aside.delete() }
                }
                if (targetGen != existingGen) {
                    if (destroySupersededKekOnCommit) {
                        runCatching { kekProvider.destroyKey(kekAliasFor(existingGen)) }
                        pendingRotation = null
                    } else {
                        pendingRotation = existingGen to targetGen
                    }
                } else if (pendingRotation != null) {
                    val (staleOldGen, _) = pendingRotation!!
                    if (staleOldGen != targetGen) {
                        runCatching { kekProvider.destroyKey(kekAliasFor(staleOldGen)) }
                    }
                    pendingRotation = null
                }
            }
        }
    }

    private fun encryptBlobV2(secret: ByteArray, gen: Int): ByteArray {
        val dek = ByteArray(DEK_BYTES)
        try {
            random.nextBytes(dek)
            val wrappedDek = kekProvider.wrapDek(kekAliasFor(gen), dek, dekAadFor(gen, v1 = false))
            check(wrappedDek.size in 1..65535) { "Invalid wrapped DEK length" }
            val aead = XChaCha20Poly1305(dek)
            val ciphertext = aead.encrypt(secret, secretAadFor(gen, v1 = false))
            val out = ByteArray(HEADER_V2_BYTES + wrappedDek.size + ciphertext.size)
            System.arraycopy(MAGIC_V2, 0, out, 0, MAGIC_V2.size)
            out[4] = ((gen ushr 24) and 0xFF).toByte()
            out[5] = ((gen ushr 16) and 0xFF).toByte()
            out[6] = ((gen ushr 8) and 0xFF).toByte()
            out[7] = (gen and 0xFF).toByte()
            out[8] = ((wrappedDek.size ushr 8) and 0xFF).toByte()
            out[9] = (wrappedDek.size and 0xFF).toByte()
            System.arraycopy(wrappedDek, 0, out, HEADER_V2_BYTES, wrappedDek.size)
            System.arraycopy(ciphertext, 0, out, HEADER_V2_BYTES + wrappedDek.size, ciphertext.size)
            return out
        } finally {
            dek.fill(0)
        }
    }

    private fun writeAtomicLocked(target: File, data: ByteArray): Boolean {
        val suffix = ByteArray(8).also { random.nextBytes(it) }.joinToString("") { "%02x".format(it) }
        val tmp = File(vaultDir, "$name.tmp.$suffix")
        return try {
            FileOutputStream(tmp).use { fos ->
                fos.write(data)
                fos.flush()
                fos.fd.sync()
            }
            runCatching {
                tmp.setReadable(false, false)
                tmp.setReadable(true, true)
                tmp.setWritable(false, false)
                tmp.setWritable(true, true)
            }
            try {
                Files.move(
                    tmp.toPath(),
                    target.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE
                )
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(
                    tmp.toPath(),
                    target.toPath(),
                    StandardCopyOption.REPLACE_EXISTING
                )
            }
            true
        } catch (_: Exception) {
            runCatching { tmp.delete() }
            false
        }
    }

    private fun restoreAsideLocked(aside: File, target: File) {
        try {
            try {
                Files.move(
                    aside.toPath(),
                    target.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE
                )
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(
                    aside.toPath(),
                    target.toPath(),
                    StandardCopyOption.REPLACE_EXISTING
                )
            }
        } catch (_: Exception) { }
    }

    override fun delete(): Boolean = synchronized(lock) {
        var ok = true
        val target = vaultFile
        val existingGen = readGenerationHintLocked(target)
        val rotated = pendingRotation
        pendingRotation = null
        if (target.exists() && !target.delete() && target.exists()) {
            ok = false
        }
        if (!cleanupAsideFilesLocked()) ok = false
        if (!kekProvider.destroyKey(kekAliasFor(existingGen))) ok = false
        if (existingGen != 1 && !kekProvider.destroyKey(kekAlias)) ok = false
        if (rotated != null) {
            val (oldGen, newGen) = rotated
            if (oldGen != existingGen && oldGen != 1) {
                if (!kekProvider.destroyKey(kekAliasFor(oldGen))) ok = false
            }
            if (newGen != existingGen && newGen != 1) {
                if (!kekProvider.destroyKey(kekAliasFor(newGen))) ok = false
            }
        }
        ok && !target.exists()
    }

    override fun cleanupAsideFiles(): Boolean = synchronized(lock) {
        cleanupAsideFilesLocked()
    }

    private fun cleanupAsideFilesLocked(): Boolean {
        var ok = true
        val extras = vaultDir.listFiles { f ->
            f.name.startsWith("$name.tmp.") ||
                (f.name.startsWith("$name.unreadable-") && f.name.endsWith(".keep"))
        }.orEmpty()
        for (f in extras) {
            val gone = try { f.delete() || !f.exists() } catch (_: Exception) { false }
            if (!gone) ok = false
        }
        return ok
    }
}
