package app.kyrn.nostr

import com.google.crypto.tink.subtle.XChaCha20Poly1305
import com.google.gson.Gson
import java.security.MessageDigest
import java.util.Base64

object Nip17TestWraps {
    private val gson = Gson()

    enum class Cipher { LEGACY_V2, NIP44_V2 }

    fun legacyEncrypt(plaintext: String, recipientPublicKeyHex: String, senderPrivateKeyBytes: ByteArray): String {
        val sharedX = NostrKeyCrypto.nip44SharedX(senderPrivateKeyBytes, recipientPublicKeyHex.hexToByteArray())
        val key = MessageDigest.getInstance("SHA-256").digest(sharedX)
        sharedX.fill(0)
        val combined = XChaCha20Poly1305(key).encrypt(plaintext.toByteArray(Charsets.UTF_8), null)
        key.fill(0)
        return "v2:" + Base64.getUrlEncoder().withoutPadding().encodeToString(combined)
    }

    fun nip44Encrypt(plaintext: String, recipientPublicKeyHex: String, senderPrivateKeyBytes: ByteArray): String =
        Nip44V2.encrypt(plaintext, conversationKey(senderPrivateKeyBytes, recipientPublicKeyHex))

    fun nip44Decrypt(payload: String, senderPublicKeyHex: String, recipientPrivateKeyBytes: ByteArray): String =
        Nip44V2.decrypt(payload, conversationKey(recipientPrivateKeyBytes, senderPublicKeyHex))

    fun encrypt(cipher: Cipher, plaintext: String, recipientPublicKeyHex: String, senderPrivateKeyBytes: ByteArray): String =
        when (cipher) {
            Cipher.LEGACY_V2 -> legacyEncrypt(plaintext, recipientPublicKeyHex, senderPrivateKeyBytes)
            Cipher.NIP44_V2 -> nip44Encrypt(plaintext, recipientPublicKeyHex, senderPrivateKeyBytes)
        }

    private fun conversationKey(privateKeyBytes: ByteArray, peerPublicKeyHex: String): ByteArray =
        Nip44V2.conversationKey(NostrKeyCrypto.nip44SharedX(privateKeyBytes, peerPublicKeyHex.hexToByteArray()))

    fun rumor(
        senderPublicKeyHex: String,
        recipientPublicKeyHex: String,
        content: String,
        kind: Int = NostrKind.DIRECT_MESSAGE,
        tags: List<List<String>> = listOf(listOf("p", recipientPublicKeyHex)),
        createdAt: Int = (System.currentTimeMillis() / 1000).toInt()
    ): NostrEvent {
        val base = NostrEvent(
            pubkey = senderPublicKeyHex,
            createdAt = createdAt,
            kind = kind,
            tags = tags,
            content = content
        )
        return base.copy(id = base.computeEventIdHex())
    }

    fun sealWithContent(sealSigner: NostrIdentity, sealContent: String): NostrEvent =
        NostrEvent(
            pubkey = sealSigner.publicKeyHex,
            createdAt = NostrKeyCrypto.randomizeTimestampUpToPast(),
            kind = NostrKind.SEAL,
            tags = emptyList(),
            content = sealContent
        ).sign(sealSigner.privateKeyHex)

    fun wrapWithContent(recipientPublicKeyHex: String, wrapPrivateKeyHex: String, wrapContent: String): NostrEvent {
        val wrapPub = NostrIdentity.fromPrivateKey(wrapPrivateKeyHex).publicKeyHex
        return NostrEvent(
            pubkey = wrapPub,
            createdAt = NostrKeyCrypto.randomizeTimestampUpToPast(),
            kind = NostrKind.GIFT_WRAP,
            tags = listOf(listOf("p", recipientPublicKeyHex)),
            content = wrapContent
        ).sign(wrapPrivateKeyHex)
    }

    fun wrapSealJson(sealJson: String, recipientPublicKeyHex: String, cipher: Cipher = Cipher.NIP44_V2): NostrEvent {
        val (wrapPriv, _) = NostrKeyCrypto.generateKeyPair()
        val content = encrypt(cipher, sealJson, recipientPublicKeyHex, wrapPriv.hexToByteArray())
        return wrapWithContent(recipientPublicKeyHex, wrapPriv, content)
    }

    fun wrapRumorJson(
        rumorJson: String,
        sealSigner: NostrIdentity,
        recipientPublicKeyHex: String,
        sealCipher: Cipher = Cipher.NIP44_V2,
        wrapCipher: Cipher = Cipher.NIP44_V2
    ): NostrEvent {
        val sealContent = encrypt(sealCipher, rumorJson, recipientPublicKeyHex, sealSigner.privateKeyHex.hexToByteArray())
        val seal = sealWithContent(sealSigner, sealContent)
        return wrapSealJson(gson.toJson(seal), recipientPublicKeyHex, wrapCipher)
    }

    fun wrapRumor(
        rumor: NostrEvent,
        sealSigner: NostrIdentity,
        recipientPublicKeyHex: String,
        sealCipher: Cipher = Cipher.NIP44_V2,
        wrapCipher: Cipher = Cipher.NIP44_V2
    ): NostrEvent = wrapRumorJson(gson.toJson(rumor), sealSigner, recipientPublicKeyHex, sealCipher, wrapCipher)
}
