package app.kyrn.nostr

import android.content.Context
import app.kyrn.feed.FeedAccount
import java.io.Closeable

interface NostrEventSigner : Closeable {
    val pubkeyHex: String

    fun sign(event: NostrEvent): NostrEvent

    fun nip44ConversationKey(peerXOnlyHex: String): ByteArray

    override fun close() {}
}

abstract class KeyScopedEventSigner : NostrEventSigner {
    protected abstract fun <T : Any> withKey(block: (ByteArray) -> T): T

    override fun sign(event: NostrEvent): NostrEvent {
        require(event.pubkey == pubkeyHex) { "Event pubkey does not match the signer" }
        return withKey { key -> event.signWithKeyBytes(key) }
    }

    override fun nip44ConversationKey(peerXOnlyHex: String): ByteArray {
        val peer = parseXOnly(peerXOnlyHex) ?: throw Nip44V2.Nip44Exception("invalid public key")
        return withKey { key ->
            val sharedX = try {
                NostrKeyCrypto.nip44SharedX(key, peer)
            } catch (_: IllegalArgumentException) {
                throw Nip44V2.Nip44Exception("invalid public key")
            }
            try {
                Nip44V2.conversationKey(sharedX)
            } finally {
                sharedX.fill(0)
            }
        }
    }

    private fun parseXOnly(hex: String): ByteArray? {
        if (hex.length != 64 || !hex.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) return null
        return hex.hexToByteArray()
    }
}

class AccountEventSigner private constructor(
    private val appContext: Context,
    override val pubkeyHex: String
) : KeyScopedEventSigner() {
    override fun <T : Any> withKey(block: (ByteArray) -> T): T =
        FeedAccount.useAccountPrivateKeyBytes(appContext) { key ->
            check(NostrKeyCrypto.derivePublicKeyBytes(key).toHexString() == pubkeyHex) { "Account key changed" }
            block(key)
        } ?: throw IllegalStateException("Account key unavailable")

    companion object {
        fun create(context: Context): AccountEventSigner? {
            val app = context.applicationContext
            val pub = FeedAccount.useAccountPrivateKeyBytes(app) { key ->
                NostrKeyCrypto.derivePublicKeyBytes(key).toHexString()
            } ?: return null
            return AccountEventSigner(app, pub)
        }
    }
}

class EphemeralEventSigner private constructor(private val key: ByteArray) : KeyScopedEventSigner() {
    override val pubkeyHex: String = NostrKeyCrypto.derivePublicKeyBytes(key).toHexString()

    private val lock = Any()
    private var closed = false

    override fun <T : Any> withKey(block: (ByteArray) -> T): T = synchronized(lock) {
        check(!closed) { "Signer closed" }
        block(key)
    }

    override fun close() {
        synchronized(lock) {
            closed = true
            key.fill(0)
        }
    }

    companion object {
        fun generate(): EphemeralEventSigner = EphemeralEventSigner(NostrKeyCrypto.generatePrivateKeyBytes())

        fun fromKeyBytes(privateKeyBytes: ByteArray): EphemeralEventSigner {
            require(NostrKeyCrypto.isValidPrivateKeyBytes(privateKeyBytes)) { "Invalid private key" }
            return EphemeralEventSigner(privateKeyBytes.copyOf())
        }
    }
}

fun NostrIdentity.eventSigner(): EphemeralEventSigner {
    val bytes = privateKeyHex.hexToByteArray()
    return try {
        EphemeralEventSigner.fromKeyBytes(bytes)
    } finally {
        bytes.fill(0)
    }
}
