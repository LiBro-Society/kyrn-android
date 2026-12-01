package com.bitchat.android.model

import android.os.Parcelable
import com.bitchat.android.kaspa.core.KaspaAddress
import com.bitchat.android.kaspa.core.LocalKaspaAddress
import kotlinx.parcelize.Parcelize

/**
 * Identity announcement structure with TLV encoding
 * Compatible with iOS AnnouncementPacket TLV format
 */
@Parcelize
data class IdentityAnnouncement(
    val nickname: String,
    val noisePublicKey: ByteArray,    // Noise static public key (Curve25519.KeyAgreement)
    val signingPublicKey: ByteArray,  // Ed25519 public key for signing
    val capabilities: PeerCapabilities? = null,
    val unknownTLVs: List<UnknownAnnouncementTLV> = emptyList(),
    /** Optional Kaspa mainnet address (TLV 0xE1). Old clients skip it. Covered by the announce signature. */
    val kaspaAddress: String? = null,
    /** Optional bound Nostr x-only public key (TLV 0xE2, 32 bytes). */
    val nostrPubkey: ByteArray? = null,
    /** Optional BIP-340 Schnorr proof binding [nostrPubkey] to this peer's mesh keys (TLV 0xE3, 64 bytes). */
    val nostrBindingProof: ByteArray? = null
) : Parcelable {

    /**
     * TLV types matching iOS implementation
     */
    private enum class TLVType(val value: UByte) {
        NICKNAME(0x01u),
        NOISE_PUBLIC_KEY(0x02u),
        SIGNING_PUBLIC_KEY(0x03u),  // NEW: Ed25519 signing public key
        CAPABILITIES(0x05u),
        // Deliberately far from the 0x01..0x06 range used by upstream bitchat: iOS bitchat already
        // uses 0x06 for bridgeGeohash and Android uses 0x04 for gossip neighbors. Both clients
        // skip unknown TLV types, so an unused high value is safe.
        KASPA_ADDRESS(0xE1u),
        NOSTR_PUBKEY(0xE2u),
        NOSTR_BINDING_PROOF(0xE3u);
        
        companion object {
            fun fromValue(value: UByte): TLVType? {
                return values().find { it.value == value }
            }
        }
    }

    /**
     * Encode to TLV binary data matching iOS implementation
     */
    fun encode(): ByteArray? {
        val nicknameData = nickname.toByteArray(Charsets.UTF_8)
        
        // Check size limits
        if (nicknameData.size > 255 || noisePublicKey.size > 255 || signingPublicKey.size > 255 ||
            unknownTLVs.any { it.value.size > 255 }) {
            return null
        }
        
        val result = mutableListOf<Byte>()
        
        // TLV for nickname
        result.add(TLVType.NICKNAME.value.toByte())
        result.add(nicknameData.size.toByte())
        result.addAll(nicknameData.toList())
        
        // TLV for noise public key
        result.add(TLVType.NOISE_PUBLIC_KEY.value.toByte())
        result.add(noisePublicKey.size.toByte())
        result.addAll(noisePublicKey.toList())
        
        // TLV for signing public key
        result.add(TLVType.SIGNING_PUBLIC_KEY.value.toByte())
        result.add(signingPublicKey.size.toByte())
        result.addAll(signingPublicKey.toList())

        // Optional little-endian feature bitfield. Old clients skip this TLV.
        capabilities?.encoded()?.let { capabilityBytes ->
            result.add(TLVType.CAPABILITIES.value.toByte())
            result.add(capabilityBytes.size.toByte())
            result.addAll(capabilityBytes.toList())
        }

        // Optional Kaspa address; only a well-formed mainnet address is ever sent.
        kaspaAddress?.takeIf { KaspaAddress.isValid(it) }?.let { addr ->
            val addrBytes = addr.toByteArray(Charsets.US_ASCII)
            result.add(TLVType.KASPA_ADDRESS.value.toByte())
            result.add(addrBytes.size.toByte())
            result.addAll(addrBytes.toList())
        }

        // Optional Nostr account binding (32B x-only pubkey + 64B Schnorr proof).
        val boundPub = nostrPubkey
        val boundProof = nostrBindingProof
        if (boundPub != null && boundPub.size == 32 && boundProof != null && boundProof.size == 64) {
            result.add(TLVType.NOSTR_PUBKEY.value.toByte())
            result.add(boundPub.size.toByte())
            result.addAll(boundPub.toList())
            result.add(TLVType.NOSTR_BINDING_PROOF.value.toByte())
            result.add(boundProof.size.toByte())
            result.addAll(boundProof.toList())
        }

        // Preserve extensions this build does not understand. This includes
        // gossip TLV 0x04 when an announcement is decoded through this model.
        unknownTLVs.forEach { tlv ->
            result.add(tlv.type.toByte())
            result.add(tlv.value.size.toByte())
            result.addAll(tlv.value.toList())
        }
        
        return result.toByteArray()
    }
    
    companion object {
        /**
         * Decode from TLV binary data matching iOS implementation
         */
        fun decode(data: ByteArray): IdentityAnnouncement? {
            // Create defensive copy
            val dataCopy = data.copyOf()
            
            var offset = 0
            var nickname: String? = null
            var noisePublicKey: ByteArray? = null
            var signingPublicKey: ByteArray? = null
            var capabilities: PeerCapabilities? = null
            var kaspaAddress: String? = null
            var nostrPubkey: ByteArray? = null
            var nostrBindingProof: ByteArray? = null
            val unknownTLVs = mutableListOf<UnknownAnnouncementTLV>()
            
            while (offset + 2 <= dataCopy.size) {
                // Read TLV type
                val typeValue = dataCopy[offset].toUByte()
                val type = TLVType.fromValue(typeValue)
                offset += 1
                
                // Read TLV length
                val length = dataCopy[offset].toUByte().toInt()
                offset += 1
                
                // Check bounds
                if (offset + length > dataCopy.size) return null
                
                // Read TLV value
                val value = dataCopy.sliceArray(offset until offset + length)
                offset += length
                
                // Process known TLV types, skip unknown ones for forward compatibility
                when (type) {
                    TLVType.NICKNAME -> {
                        nickname = String(value, Charsets.UTF_8)
                    }
                    TLVType.NOISE_PUBLIC_KEY -> {
                        noisePublicKey = value
                    }
                    TLVType.SIGNING_PUBLIC_KEY -> {
                        signingPublicKey = value
                    }
                    TLVType.CAPABILITIES -> {
                        capabilities = PeerCapabilities.decode(value)
                    }
                    TLVType.KASPA_ADDRESS -> {
                        // Invalid or malformed values are ignored, never fatal.
                        kaspaAddress = String(value, Charsets.US_ASCII).takeIf { KaspaAddress.isValid(it) }
                    }
                    TLVType.NOSTR_PUBKEY -> {
                        nostrPubkey = value.takeIf { it.size == 32 }
                    }
                    TLVType.NOSTR_BINDING_PROOF -> {
                        nostrBindingProof = value.takeIf { it.size == 64 }
                    }
                    null -> {
                        // Retain unknown extensions so callers can forward or
                        // re-encode the announcement without erasing them.
                        unknownTLVs += UnknownAnnouncementTLV(typeValue.toInt(), value)
                    }
                }
            }
            
            // All three fields are required; bound Nostr TLVs are paired so both must be well-formed.
            val hasBinding = nostrPubkey != null && nostrBindingProof != null
            return if (nickname != null && noisePublicKey != null && signingPublicKey != null) {
                IdentityAnnouncement(
                    nickname = nickname,
                    noisePublicKey = noisePublicKey,
                    signingPublicKey = signingPublicKey,
                    capabilities = capabilities,
                    unknownTLVs = unknownTLVs,
                    kaspaAddress = kaspaAddress,
                    nostrPubkey = if (hasBinding) nostrPubkey else null,
                    nostrBindingProof = if (hasBinding) nostrBindingProof else null
                )
            } else {
                null
            }
        }

        /** Construct the announcement emitted by this Android build. */
        fun forLocalPeer(
            nickname: String,
            noisePublicKey: ByteArray,
            signingPublicKey: ByteArray
        ): IdentityAnnouncement {
            val clippedNick = nickname.take(com.bitchat.android.util.AppConstants.UI.MAX_NICKNAME_LENGTH)
            val binding = LocalAccountBinding.value
            val full = IdentityAnnouncement(
                nickname = clippedNick,
                noisePublicKey = noisePublicKey,
                signingPublicKey = signingPublicKey,
                capabilities = PeerCapabilities.currentLocal(),
                kaspaAddress = LocalKaspaAddress.value,
                nostrPubkey = binding?.nostrPubkeyBytes,
                nostrBindingProof = binding?.schnorrProofBytes
            )
            // Budget check: signed v1 ANNOUNCE header+sender+sig (86 B) + max 10-neighbor gossip TLV (82 B).
            val payloadSize = full.encode()?.size ?: Int.MAX_VALUE
            val worstCasePacketBytes = payloadSize + 82 + 86
            return if (full.kaspaAddress != null &&
                worstCasePacketBytes > com.bitchat.android.util.AppConstants.Fragmentation.FRAGMENT_SIZE_THRESHOLD
            ) {
                full.copy(kaspaAddress = null)
            } else {
                full
            }
        }
    }
    
    // Override equals and hashCode since we use ByteArray
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (javaClass != other?.javaClass) return false
        
        other as IdentityAnnouncement
        
        if (nickname != other.nickname) return false
        if (!noisePublicKey.contentEquals(other.noisePublicKey)) return false
        if (!signingPublicKey.contentEquals(other.signingPublicKey)) return false
        if (capabilities != other.capabilities) return false
        if (unknownTLVs != other.unknownTLVs) return false
        if (kaspaAddress != other.kaspaAddress) return false
        if (nostrPubkey != null) {
            if (other.nostrPubkey == null || !nostrPubkey.contentEquals(other.nostrPubkey)) return false
        } else if (other.nostrPubkey != null) return false
        if (nostrBindingProof != null) {
            if (other.nostrBindingProof == null || !nostrBindingProof.contentEquals(other.nostrBindingProof)) return false
        } else if (other.nostrBindingProof != null) return false
        
        return true
    }
    
    override fun hashCode(): Int {
        var result = nickname.hashCode()
        result = 31 * result + noisePublicKey.contentHashCode()
        result = 31 * result + signingPublicKey.contentHashCode()
        result = 31 * result + (capabilities?.hashCode() ?: 0)
        result = 31 * result + unknownTLVs.hashCode()
        result = 31 * result + (kaspaAddress?.hashCode() ?: 0)
        result = 31 * result + (nostrPubkey?.contentHashCode() ?: 0)
        result = 31 * result + (nostrBindingProof?.contentHashCode() ?: 0)
        return result
    }
    
    override fun toString(): String {
        return "IdentityAnnouncement(nickname='$nickname', noisePublicKey=${noisePublicKey.joinToString("") { "%02x".format(it) }.take(16)}..., signingPublicKey=${signingPublicKey.joinToString("") { "%02x".format(it) }.take(16)}..., capabilities=${capabilities?.rawValue})"
    }
}
