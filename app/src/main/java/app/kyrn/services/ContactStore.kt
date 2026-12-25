package app.kyrn.services

import android.content.Context
import android.net.Uri
import app.kyrn.identity.KeyStoreVault
import app.kyrn.link.ble.LinkController
import app.kyrn.model.ChatMessage
import app.kyrn.nostr.AccountAliasRegistry
import app.kyrn.nostr.Bech32Codec
import org.bouncycastle.crypto.params.Ed25519PublicKeyParameters
import org.bouncycastle.crypto.signers.Ed25519Signer
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.KeyStore
import java.security.MessageDigest
import java.security.SecureRandom
import kotlin.math.abs

object ContactStore {
    private const val META_VAULT_NAME = "kyrn_contact_meta"
    private const val KEY_LOCAL_NICKNAME = "local_nickname"
    private const val CONTACT_PREFIX = "contact_"
    private const val NOSTR_PREFIX = "nostr_"
    private val HEX16 = Regex("^[0-9a-fA-F]{16}$")
    private val HEX64 = Regex("^[0-9a-fA-F]{64}$")

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var linkProvider: (() -> LinkController?)? = null

    private val metaLock = Any()
    @Volatile
    private var metaVault: KeyStoreVault? = null

    data class ContactResolution(
        val conversationID: String,
        val meshPeerID: String?,
        val noisePublicKey: ByteArray?,
        val nostrPubkey: String?,
        val displayName: String?,
        val isMutualFavorite: Boolean
    ) {
        val noiseKeyHex: String? get() = noisePublicKey?.let(::noiseKeyHex)
    }

    fun initialize(context: Context, linkProvider: () -> LinkController? = { null }) {
        appContext = context.applicationContext
        this.linkProvider = linkProvider
    }

    fun isMeshPeerId(value: String): Boolean = HEX16.matches(value.trim())

    fun isNoiseKeyHex(value: String): Boolean = HEX64.matches(value.trim())

    fun isNostrAlias(value: String): Boolean {
        val v = value.trim().lowercase()
        return v.startsWith(NOSTR_PREFIX) || v.startsWith("nostr:")
    }

    fun isContactConversationId(value: String): Boolean =
        fingerprintFromContactConversationId(value) != null

    fun isContactConversationID(value: String): Boolean = isContactConversationId(value)

    fun noiseKeyHex(noisePublicKey: ByteArray): String =
        noisePublicKey.joinToString("") { "%02x".format(it) }

    fun fingerprintHex(noisePublicKey: ByteArray): String =
        MessageDigest.getInstance("SHA-256")
            .digest(noisePublicKey)
            .joinToString("") { "%02x".format(it) }

    fun peerIdForNoiseKey(noisePublicKey: ByteArray): String =
        fingerprintHex(noisePublicKey).take(16)

    fun peerIdForNoiseKeyHex(noiseKeyHex: String): String? =
        bytesFromHex(noiseKeyHex)?.let(::peerIdForNoiseKey)

    fun contactConversationIdForNoiseKey(noisePublicKey: ByteArray): String =
        "$CONTACT_PREFIX${fingerprintHex(noisePublicKey)}"

    fun fingerprintFromContactConversationId(value: String): String? {
        val v = value.trim().lowercase()
        if (!v.startsWith(CONTACT_PREFIX)) return null
        val fp = v.removePrefix(CONTACT_PREFIX)
        return fp.takeIf { HEX64.matches(it) }
    }

    fun nostrAliasForPubkey(pubkeyHexOrNpub: String): String? {
        val hex = nostrPubkeyHex(pubkeyHexOrNpub) ?: return null
        return "$NOSTR_PREFIX${hex.take(16)}"
    }

    fun nostrPubkeyHex(value: String): String? {
        val trimmed = value.trim()
        if (HEX64.matches(trimmed)) return trimmed.lowercase()
        if (trimmed.lowercase().startsWith("npub1")) {
            return runCatching {
                val (hrp, bytes) = Bech32Codec.decode(trimmed)
                if (hrp == "npub" && bytes.size == 32) {
                    bytes.joinToString("") { "%02x".format(it) }
                } else {
                    null
                }
            }.getOrNull()
        }
        return null
    }

    fun npubFromHex(pubkeyHex: String): String? {
        val norm = pubkeyHex.trim().lowercase()
        if (!HEX64.matches(norm)) return null
        val bytes = bytesFromHex(norm) ?: return null
        return runCatching { Bech32Codec.encode("npub", bytes) }.getOrNull()
    }

    fun bytesFromHex(hex: String): ByteArray? {
        val clean = hex.trim()
        if (clean.isEmpty() || clean.length % 2 != 0) return null
        return try {
            ByteArray(clean.length / 2) { i ->
                clean.substring(i * 2, i * 2 + 2).toInt(16).toByte()
            }
        } catch (_: NumberFormatException) {
            null
        }
    }

    fun canonicalConversationId(peerOrConversationID: String): String {
        val value = peerOrConversationID.trim()
        if (value.isEmpty()) return value
        if (isContactConversationId(value)) return value.lowercase()
        if (isNostrAlias(value)) {
            return value.lowercase()
        }
        if (isNoiseKeyHex(value)) {
            val bytes = bytesFromHex(value)
            if (bytes != null) return contactConversationIdForNoiseKey(bytes)
        }
        if (isMeshPeerId(value)) {
            val linkPeer = runCatching { linkProvider?.invoke()?.peerRegistry?.getByPeerId(value.lowercase()) }.getOrNull()
            if (linkPeer != null) {
                nostrAliasForPubkey(linkPeer.accountPubkeyHex)?.let { return it }
            }
        }
        return value
    }

    fun resolve(peerOrConversationID: String): ContactResolution {
        val conversationID = canonicalConversationId(peerOrConversationID)
        val fp = fingerprintFromContactConversationId(conversationID)
        val noiseKey = if (isNoiseKeyHex(peerOrConversationID)) bytesFromHex(peerOrConversationID) else null
        val liveMeshPeerID = peerOrConversationID.trim().takeIf { isMeshPeerId(it) }
            ?: noiseKey?.let { findLiveMeshPeerId(it) }
        val resolvedNoiseKey = noiseKey
        val resolvedFp = resolvedNoiseKey?.let(::fingerprintHex) ?: fp
        val verifiedNostr = resolvedFp?.let { fingerprint ->
            appContext?.let { ctx ->
                runCatching { VerifiedAccountBindings.accountForFingerprint(ctx, fingerprint) }.getOrNull()
            }
        }
        val liveLinkPeer = liveMeshPeerID?.let {
            runCatching { linkProvider?.invoke()?.peerRegistry?.getByPeerId(it.lowercase()) }.getOrNull()
        }
        val nostrPubkey = verifiedNostr
            ?: liveLinkPeer?.accountPubkeyHex
            ?: if (isNostrAlias(peerOrConversationID)) AccountAliasRegistry.get(peerOrConversationID) else null
        val displayName = liveLinkPeer?.nickname?.takeIf { it.isNotBlank() }
        return ContactResolution(
            conversationID = conversationID,
            meshPeerID = liveMeshPeerID,
            noisePublicKey = resolvedNoiseKey,
            nostrPubkey = nostrPubkey,
            displayName = displayName,
            isMutualFavorite = false
        )
    }

    fun canonicalizePrivateChats(
        chats: Map<String, List<ChatMessage>>
    ): Map<String, List<ChatMessage>> {
        val merged = LinkedHashMap<String, MutableList<ChatMessage>>()
        chats.forEach { (key, list) ->
            val canonical = canonicalConversationId(key)
            val dest = merged.getOrPut(canonical) { ArrayList() }
            val existingIds = dest.mapTo(HashSet()) { it.id }
            list.forEach { msg ->
                if (existingIds.add(msg.id)) dest.add(msg)
            }
        }
        return merged.mapValues { (_, list) -> MessageArrivalOrder.order(list) }
    }

    fun aliasesForConversation(peerOrConversationID: String): Set<String> {
        val res = resolve(peerOrConversationID)
        val aliases = LinkedHashSet<String>()
        aliases.add(peerOrConversationID.trim())
        aliases.add(res.conversationID)
        res.meshPeerID?.let(aliases::add)
        res.noiseKeyHex?.let(aliases::add)
        res.noisePublicKey?.let {
            aliases.add(peerIdForNoiseKey(it))
            aliases.add(contactConversationIdForNoiseKey(it))
        }
        res.nostrPubkey?.let { pub ->
            nostrAliasForPubkey(pub)?.let(aliases::add)
        }
        return aliases.filter { it.isNotBlank() }.toSet()
    }

    fun getNickname(context: Context, fallbackPeerID: String? = null): String {
        val app = context.applicationContext
        val stored = synchronized(metaLock) {
            ensureMetaVaultLocked(app).get(KEY_LOCAL_NICKNAME)
        }
        if (!stored.isNullOrBlank()) return stored
        val live = ChatStateHub.nickname.value
        if (live.isNotBlank()) return live
        val fallback = fallbackPeerID?.trim()?.takeIf { it.isNotEmpty() }
        return if (fallback != null) "anon${fallback.take(4)}" else "anon"
    }

    fun setNickname(context: Context, nickname: String) {
        val app = context.applicationContext
        val clean = nickname.trim().take(32)
        synchronized(metaLock) {
            ensureMetaVaultLocked(app).put(KEY_LOCAL_NICKNAME, clean)
        }
        ChatStateHub.setNickname(clean)
    }

    fun clearAll(context: Context? = null): Boolean {
        ContactVerification.clearCache()
        val ctx = (context ?: appContext)?.applicationContext
        return synchronized(metaLock) {
            val v = metaVault ?: ctx?.let { KeyStoreVault(it, META_VAULT_NAME) }
            metaVault = null
            if (v == null) return@synchronized (ctx == null)
            if (v.wipe()) return@synchronized true
            val hasKeyStore = runCatching { KeyStore.getInstance("AndroidKeyStore"); true }.getOrDefault(false)
            if (!hasKeyStore && ctx != null) {
                val f = File(app.kyrn.identity.TinkFileSecretVault.defaultVaultDir(ctx), KeyStoreVault.backingVaultName(META_VAULT_NAME))
                return@synchronized !f.exists()
            }
            false
        }
    }

    private fun ensureMetaVaultLocked(app: Context): KeyStoreVault {
        metaVault?.let { return it }
        return KeyStoreVault(app, META_VAULT_NAME).also { metaVault = it }
    }

    private fun findLiveMeshPeerId(noisePublicKey: ByteArray): String? {
        val targetPeerId = peerIdForNoiseKey(noisePublicKey)
        return runCatching {
            linkProvider?.invoke()?.peerRegistry?.getByPeerId(targetPeerId)?.peerId
        }.getOrNull()
    }
}

object ContactVerification {
    private const val QR_SCHEME = "kyrn"
    private const val QR_HOST = "verify"
    private const val MAX_QR_AGE_SEC = 3_600L
    private const val CACHE_TTL_MS = 60_000L
    private const val TAG_NOISE_KEY = 0x01
    private const val TAG_NONCE = 0x02
    private const val TAG_SIGNATURE = 0x03
    private const val MAX_TLV_FIELD = 256
    private const val EXPECTED_NONCE_BYTES = 16

    private val secureRandom = SecureRandom()
    private val cacheLock = Any()

    data class VerificationQR(
        val v: Int,
        val noiseKeyHex: String,
        val signKeyHex: String,
        val npub: String?,
        val nickname: String,
        val ts: Long,
        val nonceB64: String,
        val sigHex: String
    ) {
        fun hasValidFieldLengths(): Boolean {
            if (v != 1) return false
            if (!ContactStore.isNoiseKeyHex(noiseKeyHex) || !ContactStore.isNoiseKeyHex(signKeyHex)) return false
            if (sigHex.length != 128 || ContactStore.bytesFromHex(sigHex)?.size != 64) return false
            if (nickname.toByteArray(Charsets.UTF_8).size > 255) return false
            if (npub != null && npub.toByteArray(Charsets.UTF_8).size > 255) return false
            if (nonceB64.isEmpty() || nonceB64.length > 64) return false
            return true
        }

        fun canonicalBytes(): ByteArray {
            require(hasValidFieldLengths()) { "Invalid VerificationQR field lengths" }
            return canonicalQrSigningBytes(v, noiseKeyHex, signKeyHex, npub, nickname, ts, nonceB64)
        }

        fun toUrlString(): String {
            val b = Uri.Builder()
                .scheme(QR_SCHEME)
                .authority(QR_HOST)
                .appendQueryParameter("v", v.toString())
                .appendQueryParameter("noise", noiseKeyHex)
                .appendQueryParameter("sign", signKeyHex)
                .appendQueryParameter("nick", nickname)
                .appendQueryParameter("ts", ts.toString())
                .appendQueryParameter("nonce", nonceB64)
                .appendQueryParameter("sig", sigHex)
            if (!npub.isNullOrBlank()) b.appendQueryParameter("npub", npub)
            return b.build().toString()
        }

        companion object {
            fun fromUrlString(qrString: String): VerificationQR? {
                if (qrString.isBlank() || qrString.length > 2_048) return null
                val uri = runCatching { Uri.parse(qrString.trim()) }.getOrNull() ?: return null
                val scheme = uri.scheme?.lowercase()
                if (scheme != QR_SCHEME) return null
                if (uri.host?.lowercase() != QR_HOST) return null
                if (!uri.path.isNullOrEmpty()) return null
                if (!uri.userInfo.isNullOrEmpty()) return null
                if (uri.port != -1) return null
                if (!uri.fragment.isNullOrEmpty()) return null
                val paramNames = uri.queryParameterNames
                for (name in paramNames) {
                    if (uri.getQueryParameters(name).size != 1) return null
                }
                val v = uri.getQueryParameter("v")?.toIntOrNull() ?: return null
                val noiseHex = uri.getQueryParameter("noise")?.trim()?.lowercase() ?: return null
                val signHex = uri.getQueryParameter("sign")?.trim()?.lowercase() ?: return null
                val nick = uri.getQueryParameter("nick") ?: return null
                val ts = uri.getQueryParameter("ts")?.toLongOrNull() ?: return null
                val nonce = uri.getQueryParameter("nonce") ?: return null
                val sigHex = uri.getQueryParameter("sig")?.trim()?.lowercase() ?: return null
                val npub = uri.getQueryParameter("npub")?.takeIf { it.isNotBlank() }
                val qr = VerificationQR(v, noiseHex, signHex, npub, nick, ts, nonce, sigHex)
                return if (qr.hasValidFieldLengths()) qr else null
            }
        }
    }

    data class VerifyResponse(
        val noiseKeyHex: String,
        val nonceA: ByteArray,
        val signature: ByteArray
    ) {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is VerifyResponse) return false
            return noiseKeyHex == other.noiseKeyHex &&
                nonceA.contentEquals(other.nonceA) &&
                signature.contentEquals(other.signature)
        }

        override fun hashCode(): Int {
            var r = noiseKeyHex.hashCode()
            r = 31 * r + nonceA.contentHashCode()
            r = 31 * r + signature.contentHashCode()
            return r
        }
    }

    private data class CacheEntry(
        val nickname: String,
        val npub: String?,
        val builtAtMs: Long,
        val value: String
    )

    private var cachedQr: CacheEntry? = null

    fun clearCache() = synchronized(cacheLock) {
        cachedQr = null
    }

    fun buildMyQRString(nickname: String, npub: String?): String? = null

    fun verifyScannedQR(
        qrString: String,
        nowSeconds: Long = System.currentTimeMillis() / 1000L
    ): VerificationQR? {
        val qr = VerificationQR.fromUrlString(qrString) ?: return null
        if (abs(nowSeconds - qr.ts) > MAX_QR_AGE_SEC) return null

        val sigBytes = ContactStore.bytesFromHex(qr.sigHex) ?: return null
        val signKeyBytes = ContactStore.bytesFromHex(qr.signKeyHex) ?: return null
        val payload = qr.canonicalBytes()
        if (!verifyEd25519(sigBytes, payload, signKeyBytes)) return null

        return qr
    }

    fun buildVerifyChallenge(noiseKeyHex: String, nonceA: ByteArray): ByteArray {
        val noiseBytes = noiseKeyHex.toByteArray(Charsets.UTF_8)
        val out = ByteArrayOutputStream()
        writeTlv(out, TAG_NOISE_KEY, noiseBytes)
        writeTlv(out, TAG_NONCE, nonceA)
        return out.toByteArray()
    }

    fun buildVerifyResponse(noiseKeyHex: String, nonceA: ByteArray): ByteArray? = null

    fun parseVerifyChallenge(data: ByteArray): Pair<String, ByteArray>? {
        var idx = 0
        fun take(n: Int): ByteArray? {
            if (n < 0 || n > MAX_TLV_FIELD || idx + n > data.size) return null
            val slice = data.copyOfRange(idx, idx + n)
            idx += n
            return slice
        }
        val t1 = take(1)?.get(0)?.toInt()?.and(0xFF) ?: return null
        if (t1 != TAG_NOISE_KEY) return null
        val l1 = take(1)?.get(0)?.toInt()?.and(0xFF) ?: return null
        val noise = take(l1)?.toString(Charsets.UTF_8) ?: return null
        if (!ContactStore.isNoiseKeyHex(noise)) return null

        val t2 = take(1)?.get(0)?.toInt()?.and(0xFF) ?: return null
        if (t2 != TAG_NONCE) return null
        val l2 = take(1)?.get(0)?.toInt()?.and(0xFF) ?: return null
        if (l2 !in EXPECTED_NONCE_BYTES..32) return null
        val nonce = take(l2) ?: return null
        if (idx != data.size) return null
        return noise to nonce
    }

    fun parseVerifyResponse(data: ByteArray): VerifyResponse? {
        var idx = 0
        fun take(n: Int): ByteArray? {
            if (n < 0 || n > MAX_TLV_FIELD || idx + n > data.size) return null
            val slice = data.copyOfRange(idx, idx + n)
            idx += n
            return slice
        }
        val t1 = take(1)?.get(0)?.toInt()?.and(0xFF) ?: return null
        if (t1 != TAG_NOISE_KEY) return null
        val l1 = take(1)?.get(0)?.toInt()?.and(0xFF) ?: return null
        val noise = take(l1)?.toString(Charsets.UTF_8) ?: return null
        if (!ContactStore.isNoiseKeyHex(noise)) return null

        val t2 = take(1)?.get(0)?.toInt()?.and(0xFF) ?: return null
        if (t2 != TAG_NONCE) return null
        val l2 = take(1)?.get(0)?.toInt()?.and(0xFF) ?: return null
        if (l2 !in EXPECTED_NONCE_BYTES..32) return null
        val nonce = take(l2) ?: return null

        val t3 = take(1)?.get(0)?.toInt()?.and(0xFF) ?: return null
        if (t3 != TAG_SIGNATURE) return null
        val l3 = take(1)?.get(0)?.toInt()?.and(0xFF) ?: return null
        if (l3 != 64) return null
        val sig = take(l3) ?: return null
        if (idx != data.size) return null
        return VerifyResponse(noise, nonce, sig)
    }

    fun verifyResponseSignature(
        noiseKeyHex: String,
        nonceA: ByteArray,
        signature: ByteArray,
        signerPublicKeyHex: String
    ): Boolean {
        val signerKey = ContactStore.bytesFromHex(signerPublicKeyHex) ?: return false
        val msg = canonicalChallengeBytes(noiseKeyHex, nonceA)
        return verifyEd25519(signature, msg, signerKey)
    }

    private fun verifyEd25519(signature: ByteArray, message: ByteArray, publicKey: ByteArray): Boolean {
        if (signature.size != 64 || publicKey.size != 32) return false
        return try {
            val signer = Ed25519Signer()
            signer.init(false, Ed25519PublicKeyParameters(publicKey, 0))
            signer.update(message, 0, message.size)
            signer.verifySignature(signature)
        } catch (_: Exception) {
            false
        }
    }

    private fun writeTlv(out: ByteArrayOutputStream, tag: Int, value: ByteArray) {
        require(value.size in 0..255) { "TLV field exceeds 255 bytes" }
        out.write(tag)
        out.write(value.size)
        out.write(value)
    }

    private fun canonicalChallengeBytes(noiseKeyHex: String, nonceA: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        val noiseBytes = noiseKeyHex.toByteArray(Charsets.UTF_8)
        require(noiseBytes.size in 0..255) { "noiseKeyHex exceeds 255 bytes" }
        require(nonceA.size in 0..255) { "nonceA exceeds 255 bytes" }
        out.write("kyrn-verify-v1".toByteArray(Charsets.UTF_8))
        out.write(noiseBytes.size)
        out.write(noiseBytes)
        out.write(nonceA.size)
        out.write(nonceA)
        return out.toByteArray()
    }

    private fun canonicalQrSigningBytes(
        v: Int,
        noiseHex: String,
        signHex: String,
        npub: String?,
        nick: String,
        ts: Long,
        nonce: String
    ): ByteArray {
        val parts = listOf(v.toString(), noiseHex, signHex, npub.orEmpty(), nick, ts.toString(), nonce)
        val out = ByteArrayOutputStream()
        out.write("kyrn-qr-v1".toByteArray(Charsets.UTF_8))
        parts.forEach { part ->
            val b = part.toByteArray(Charsets.UTF_8)
            out.write((b.size ushr 8) and 0xFF)
            out.write(b.size and 0xFF)
            out.write(b)
        }
        return out.toByteArray()
    }
}
