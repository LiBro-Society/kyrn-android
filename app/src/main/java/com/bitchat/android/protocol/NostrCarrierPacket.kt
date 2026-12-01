// Portions ported from bitchat (iOS), released under the Unlicense; distributed here under GPL-3.0.

package com.bitchat.android.protocol

import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction

/**
 * Wire payload for [MessageType.NOSTR_CARRIER] (`0x28`).
 *
 * Uses TLV framing with 1-byte type and 2-byte big-endian length. Unknown TLV types are skipped for
 * forward compatibility, while invalid lengths, malformed UTF-8, or out-of-range fields fail
 * closed (`decode` returns `null`).
 *
 * Directions `0x01`–`0x04` match main bitchat (iOS `NostrCarrierPacket.swift`) byte-for-byte.
 * Directions `>= 0x10` are Kyrn-specific gateway extensions that older/iOS bitchat gateways
 * drop cleanly because `Direction(rawValue:)` returns `nil`.
 */
data class NostrCarrierPacket(
    val direction: Direction,
    val geohash: String? = null,
    val eventJson: ByteArray? = null,
    val ackEventId: String? = null,
    val ackAccepted: Boolean? = null,
    val ackDetail: String? = null,
    val feedRequest: FeedPullRequest? = null
) {
    enum class Direction(val rawValue: UByte) {
        /** Directed uplink of a signed geohash event (bitchat compat). */
        TO_GATEWAY(0x01u),
        /** Broadcast downlink of a signed geohash event (bitchat compat). */
        FROM_GATEWAY(0x02u),
        /** Directed mesh-bridge rendezvous uplink (bitchat compat). */
        TO_BRIDGE(0x03u),
        /** Broadcast mesh-bridge rendezvous downlink (bitchat compat). */
        FROM_BRIDGE(0x04u),

        /** Directed uplink of an account-bound or NIP-17 Nostr event from a mesh-only phone. */
        ACCOUNT_UPLINK(0x10u),
        /** Directed acknowledgement from gateway back to depositor with relay result. */
        ACCOUNT_UPLINK_ACK(0x11u),
        /** Directed downlink of a kind-1059 gift-wrapped DM to a verified nearby peer. */
        ACCOUNT_DOWNLINK_DM(0x12u),
        /** Directed request from an offline peer asking a gateway for recent followed notes/profiles. */
        FEED_PULL_REQUEST(0x13u),
        /** Directed downlink delivering a verified feed note or profile event in response to a pull. */
        FEED_PULL_RESPONSE(0x14u),
        /** Directed request from an offline peer asking a gateway to forward its inbound kind-1059 DMs. */
        DM_DOWNLINK_REQUEST(0x15u);

        val isLegacyBitchat: Boolean
            get() = rawValue < 0x10u

        companion object {
            fun fromValue(raw: UByte): Direction? = entries.firstOrNull { it.rawValue == raw }
        }
    }

    /** Bounded feed-refresh request carried by [Direction.FEED_PULL_REQUEST]. */
    data class FeedPullRequest(
        val authors: List<String>,
        val sinceSeconds: Long,
        val limit: Int
    ) {
        init {
            require(authors.isNotEmpty() && authors.size <= MAX_FEED_REQUEST_AUTHORS) {
                "Feed request requires 1..$MAX_FEED_REQUEST_AUTHORS authors"
            }
            require(authors.all { HEX64.matches(it) } && authors.distinct().size == authors.size) {
                "Authors must be unique 64-char lowercase hex pubkeys"
            }
            require(sinceSeconds >= 0L) { "sinceSeconds must be non-negative" }
            require(limit in 1..MAX_FEED_REQUEST_LIMIT) { "limit must be in 1..$MAX_FEED_REQUEST_LIMIT" }
        }

        fun encode(): ByteArray {
            val out = ByteArray(10 + authors.size * 32)
            val buf = ByteBuffer.wrap(out)
            buf.putLong(sinceSeconds)
            buf.put(limit.toByte())
            buf.put(authors.size.toByte())
            for (author in authors) {
                buf.put(hexToBytes(author))
            }
            return out
        }

        companion object {
            fun decode(bytes: ByteArray): FeedPullRequest? {
                if (bytes.size < 10) return null
                val buf = ByteBuffer.wrap(bytes)
                val sinceSeconds = buf.long
                val limit = buf.get().toInt() and 0xFF
                val count = buf.get().toInt() and 0xFF
                if (sinceSeconds < 0L ||
                    limit !in 1..MAX_FEED_REQUEST_LIMIT ||
                    count !in 1..MAX_FEED_REQUEST_AUTHORS
                ) {
                    return null
                }
                if (bytes.size != 10 + count * 32) return null
                val authors = ArrayList<String>(count)
                val pub = ByteArray(32)
                repeat(count) {
                    buf.get(pub)
                    authors += bytesToHex(pub)
                }
                if (authors.distinct().size != authors.size) return null
                return FeedPullRequest(authors = authors, sinceSeconds = sinceSeconds, limit = limit)
            }
        }
    }

    private enum class TLVType(val rawValue: UByte) {
        DIRECTION(0x01u),
        GEOHASH(0x02u),
        EVENT_JSON(0x03u),
        ACK_EVENT_ID(0x04u),
        ACK_ACCEPTED(0x05u),
        ACK_DETAIL(0x06u),
        FEED_REQUEST(0x07u);

        companion object {
            fun fromValue(raw: UByte): TLVType? = entries.firstOrNull { it.rawValue == raw }
        }
    }

    fun isValid(): Boolean = validate(
        direction = direction,
        geohash = geohash,
        eventJson = eventJson,
        ackEventId = ackEventId,
        ackAccepted = ackAccepted,
        ackDetail = ackDetail,
        feedRequest = feedRequest
    )

    fun encode(): ByteArray? {
        if (!isValid()) return null
        val chunks = ArrayList<Pair<TLVType, ByteArray>>(4)
        chunks += TLVType.DIRECTION to byteArrayOf(direction.rawValue.toByte())
        geohash?.let { gh ->
            chunks += TLVType.GEOHASH to gh.toByteArray(Charsets.UTF_8)
        }
        eventJson?.let { json ->
            chunks += TLVType.EVENT_JSON to json
        }
        ackEventId?.let { idHex ->
            chunks += TLVType.ACK_EVENT_ID to hexToBytes(idHex)
        }
        ackAccepted?.let { accepted ->
            chunks += TLVType.ACK_ACCEPTED to byteArrayOf(if (accepted) 1 else 0)
        }
        ackDetail?.let { detail ->
            chunks += TLVType.ACK_DETAIL to detail.toByteArray(Charsets.UTF_8)
        }
        feedRequest?.let { req ->
            chunks += TLVType.FEED_REQUEST to req.encode()
        }

        val totalBytes = chunks.sumOf { 3 + it.second.size }
        val out = ByteArray(totalBytes)
        var offset = 0
        for ((type, value) in chunks) {
            if (value.size > 0xFFFF) return null
            out[offset] = type.rawValue.toByte()
            out[offset + 1] = ((value.size ushr 8) and 0xFF).toByte()
            out[offset + 2] = (value.size and 0xFF).toByte()
            System.arraycopy(value, 0, out, offset + 3, value.size)
            offset += 3 + value.size
        }
        return out
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is NostrCarrierPacket) return false
        if (direction != other.direction) return false
        if (geohash != other.geohash) return false
        if (eventJson != null) {
            if (other.eventJson == null || !eventJson.contentEquals(other.eventJson)) return false
        } else if (other.eventJson != null) return false
        if (ackEventId != other.ackEventId) return false
        if (ackAccepted != other.ackAccepted) return false
        if (ackDetail != other.ackDetail) return false
        if (feedRequest != other.feedRequest) return false
        return true
    }

    override fun hashCode(): Int {
        var result = direction.hashCode()
        result = 31 * result + (geohash?.hashCode() ?: 0)
        result = 31 * result + (eventJson?.contentHashCode() ?: 0)
        result = 31 * result + (ackEventId?.hashCode() ?: 0)
        result = 31 * result + (ackAccepted?.hashCode() ?: 0)
        result = 31 * result + (ackDetail?.hashCode() ?: 0)
        result = 31 * result + (feedRequest?.hashCode() ?: 0)
        return result
    }

    companion object {
        const val MAX_EVENT_JSON_BYTES = 16 * 1024
        const val MAX_GEOHASH_LENGTH = 12
        const val MAX_ACK_DETAIL_BYTES = 256
        const val MAX_FEED_REQUEST_AUTHORS = 50
        const val MAX_FEED_REQUEST_LIMIT = 50

        private val HEX64 = Regex("^[0-9a-f]{64}$")

        /** Legacy bitchat format constructor (`0x01`–`0x04`). Requires non-empty geohash and eventJSON. */
        fun forLegacyChannel(
            direction: Direction,
            geohash: String,
            eventJson: ByteArray
        ): NostrCarrierPacket? {
            if (!direction.isLegacyBitchat) return null
            val pkt = NostrCarrierPacket(
                direction = direction,
                geohash = geohash,
                eventJson = eventJson.copyOf()
            )
            return pkt.takeIf { it.isValid() }
        }

        fun forEvent(
            direction: Direction,
            eventJson: ByteArray,
            geohash: String? = null
        ): NostrCarrierPacket? {
            if (direction != Direction.ACCOUNT_UPLINK &&
                direction != Direction.ACCOUNT_DOWNLINK_DM &&
                direction != Direction.FEED_PULL_RESPONSE &&
                !direction.isLegacyBitchat
            ) {
                return null
            }
            val pkt = NostrCarrierPacket(
                direction = direction,
                geohash = geohash,
                eventJson = eventJson.copyOf()
            )
            return pkt.takeIf { it.isValid() }
        }

        fun forUplinkAck(
            eventIdHex: String,
            accepted: Boolean,
            detail: String? = null
        ): NostrCarrierPacket? {
            val normId = eventIdHex.trim().lowercase()
            val cleanDetail = detail?.takeIf { it.isNotEmpty() }
            val pkt = NostrCarrierPacket(
                direction = Direction.ACCOUNT_UPLINK_ACK,
                ackEventId = normId,
                ackAccepted = accepted,
                ackDetail = cleanDetail
            )
            return pkt.takeIf { it.isValid() }
        }

        fun forFeedPullRequest(
            authors: List<String>,
            sinceSeconds: Long,
            limit: Int
        ): NostrCarrierPacket? {
            val cleanAuthors = authors.map { it.trim().lowercase() }.distinct()
            if (cleanAuthors.isEmpty() || cleanAuthors.size > MAX_FEED_REQUEST_AUTHORS) return null
            if (cleanAuthors.any { !HEX64.matches(it) }) return null
            if (sinceSeconds < 0L || limit !in 1..MAX_FEED_REQUEST_LIMIT) return null
            val req = FeedPullRequest(cleanAuthors, sinceSeconds, limit)
            return NostrCarrierPacket(direction = Direction.FEED_PULL_REQUEST, feedRequest = req)
        }

        fun forDmDownlinkRequest(): NostrCarrierPacket =
            NostrCarrierPacket(direction = Direction.DM_DOWNLINK_REQUEST)

        fun decode(data: ByteArray): NostrCarrierPacket? {
            var offset = 0
            var direction: Direction? = null
            var geohash: String? = null
            var eventJson: ByteArray? = null
            var ackEventId: String? = null
            var ackAccepted: Boolean? = null
            var ackDetail: String? = null
            var feedRequest: FeedPullRequest? = null

            while (offset + 3 <= data.size) {
                val typeRaw = data[offset].toUByte()
                val length = ((data[offset + 1].toInt() and 0xFF) shl 8) or (data[offset + 2].toInt() and 0xFF)
                offset += 3
                if (offset + length > data.size) return null
                val value = data.copyOfRange(offset, offset + length)
                offset += length

                when (TLVType.fromValue(typeRaw)) {
                    TLVType.DIRECTION -> {
                        if (value.size != 1) return null
                        direction = Direction.fromValue(value[0].toUByte()) ?: return null
                    }
                    TLVType.GEOHASH -> {
                        val decoded = decodeStrictUtf8(value) ?: return null
                        geohash = decoded
                    }
                    TLVType.EVENT_JSON -> {
                        if (value.isEmpty() || value.size > MAX_EVENT_JSON_BYTES) return null
                        if (decodeStrictUtf8(value) == null) return null
                        eventJson = value
                    }
                    TLVType.ACK_EVENT_ID -> {
                        if (value.size != 32) return null
                        ackEventId = bytesToHex(value)
                    }
                    TLVType.ACK_ACCEPTED -> {
                        if (value.size != 1) return null
                        ackAccepted = when (value[0].toInt() and 0xFF) {
                            0 -> false
                            1 -> true
                            else -> return null
                        }
                    }
                    TLVType.ACK_DETAIL -> {
                        if (value.size > MAX_ACK_DETAIL_BYTES) return null
                        ackDetail = decodeStrictUtf8(value) ?: return null
                    }
                    TLVType.FEED_REQUEST -> {
                        feedRequest = FeedPullRequest.decode(value) ?: return null
                    }
                    null -> {
                        // Skip unknown TLV types for forward compatibility.
                    }
                }
            }

            if (offset != data.size) return null
            val dir = direction ?: return null
            val candidate = NostrCarrierPacket(
                direction = dir,
                geohash = geohash,
                eventJson = eventJson,
                ackEventId = ackEventId,
                ackAccepted = ackAccepted,
                ackDetail = ackDetail,
                feedRequest = feedRequest
            )
            return candidate.takeIf { it.isValid() }
        }

        private fun validate(
            direction: Direction,
            geohash: String?,
            eventJson: ByteArray?,
            ackEventId: String?,
            ackAccepted: Boolean?,
            ackDetail: String?,
            feedRequest: FeedPullRequest?
        ): Boolean {
            if (geohash != null) {
                val ghBytes = geohash.toByteArray(Charsets.UTF_8)
                if (ghBytes.isEmpty() || ghBytes.size > MAX_GEOHASH_LENGTH) return false
            }
            if (eventJson != null) {
                if (eventJson.isEmpty() || eventJson.size > MAX_EVENT_JSON_BYTES) return false
                if (decodeStrictUtf8(eventJson) == null) return false
            }
            if (ackDetail != null && ackDetail.toByteArray(Charsets.UTF_8).size > MAX_ACK_DETAIL_BYTES) {
                return false
            }

            return when (direction) {
                Direction.TO_GATEWAY,
                Direction.FROM_GATEWAY,
                Direction.TO_BRIDGE,
                Direction.FROM_BRIDGE -> {
                    !geohash.isNullOrEmpty() &&
                        eventJson != null &&
                        ackEventId == null &&
                        ackAccepted == null &&
                        ackDetail == null &&
                        feedRequest == null
                }
                Direction.ACCOUNT_UPLINK,
                Direction.ACCOUNT_DOWNLINK_DM,
                Direction.FEED_PULL_RESPONSE -> {
                    eventJson != null &&
                        ackEventId == null &&
                        ackAccepted == null &&
                        ackDetail == null &&
                        feedRequest == null
                }
                Direction.ACCOUNT_UPLINK_ACK -> {
                    ackEventId != null &&
                        HEX64.matches(ackEventId) &&
                        ackAccepted != null &&
                        geohash == null &&
                        eventJson == null &&
                        feedRequest == null
                }
                Direction.FEED_PULL_REQUEST -> {
                    feedRequest != null &&
                        geohash == null &&
                        eventJson == null &&
                        ackEventId == null &&
                        ackAccepted == null &&
                        ackDetail == null
                }
                Direction.DM_DOWNLINK_REQUEST -> {
                    geohash == null &&
                        eventJson == null &&
                        ackEventId == null &&
                        ackAccepted == null &&
                        ackDetail == null &&
                        feedRequest == null
                }
            }
        }

        private fun decodeStrictUtf8(bytes: ByteArray): String? = try {
            Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes))
                .toString()
        } catch (_: Exception) {
            null
        }

        private fun hexToBytes(hex: String): ByteArray {
            val out = ByteArray(hex.length / 2)
            for (i in out.indices) {
                out[i] = ((Character.digit(hex[i * 2], 16) shl 4) or Character.digit(hex[i * 2 + 1], 16)).toByte()
            }
            return out
        }

        private fun bytesToHex(bytes: ByteArray): String {
            val chars = CharArray(bytes.size * 2)
            val hex = "0123456789abcdef"
            for (i in bytes.indices) {
                val b = bytes[i].toInt() and 0xFF
                chars[i * 2] = hex[b ushr 4]
                chars[i * 2 + 1] = hex[b and 0x0F]
            }
            return String(chars)
        }
    }
}
