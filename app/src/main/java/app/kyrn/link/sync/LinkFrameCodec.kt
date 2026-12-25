package app.kyrn.link.sync

import app.kyrn.link.crypto.LinkCryptoConstants
import app.kyrn.link.crypto.LinkCryptoException
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction

class LinkFrameException(message: String, cause: Throwable? = null) : LinkCryptoException(message, cause)

sealed class ControlPayload {
    class FeedPullRequest(
        val sinceSec: Long,
        val limit: Int,
        authorPubkeys: List<ByteArray>
    ) : ControlPayload() {
        private val _authorPubkeys: List<ByteArray>

        init {
            require(sinceSec >= 0L) { "sinceSec must be >= 0" }
            require(limit in 1..LinkFrameCodec.MAX_FEED_PULL_LIMIT) {
                "limit must be in 1..${LinkFrameCodec.MAX_FEED_PULL_LIMIT}"
            }
            require(authorPubkeys.size in 1..LinkFrameCodec.MAX_FEED_PULL_AUTHORS) {
                "authorPubkeys count must be in 1..${LinkFrameCodec.MAX_FEED_PULL_AUTHORS}"
            }
            _authorPubkeys = authorPubkeys.map { key ->
                require(key.size == LinkFrameCodec.ID_BYTES) { "author pubkey must be 32 bytes" }
                key.copyOf()
            }
        }

        val authorPubkeys: List<ByteArray>
            get() = _authorPubkeys.map { it.copyOf() }

        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is FeedPullRequest) return false
            if (sinceSec != other.sinceSec || limit != other.limit) return false
            if (_authorPubkeys.size != other._authorPubkeys.size) return false
            for (i in _authorPubkeys.indices) {
                if (!_authorPubkeys[i].contentEquals(other._authorPubkeys[i])) return false
            }
            return true
        }

        override fun hashCode(): Int {
            var h = sinceSec.hashCode()
            h = 31 * h + limit
            for (k in _authorPubkeys) h = 31 * h + k.contentHashCode()
            return h
        }

        override fun toString(): String =
            "FeedPullRequest(sinceSec=$sinceSec, limit=$limit, authors=${_authorPubkeys.size})"
    }

    data object DmDownlinkRequest : ControlPayload()

    class GatewayUplinkAck(
        eventId: ByteArray,
        val accepted: Boolean,
        val detail: String
    ) : ControlPayload() {
        private val _eventId: ByteArray

        init {
            require(eventId.size == LinkFrameCodec.ID_BYTES) { "eventId must be 32 bytes" }
            val detailBytes = detail.toByteArray(Charsets.UTF_8)
            require(detailBytes.size <= LinkFrameCodec.MAX_ACK_DETAIL_BYTES) {
                "detail exceeds ${LinkFrameCodec.MAX_ACK_DETAIL_BYTES} UTF-8 bytes"
            }
            require(!LinkFrameCodec.containsForbiddenControlChar(detail)) {
                "detail contains forbidden control character"
            }
            _eventId = eventId.copyOf()
        }

        val eventId: ByteArray
            get() = _eventId.copyOf()

        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is GatewayUplinkAck) return false
            return accepted == other.accepted &&
                detail == other.detail &&
                _eventId.contentEquals(other._eventId)
        }

        override fun hashCode(): Int {
            var h = _eventId.contentHashCode()
            h = 31 * h + accepted.hashCode()
            h = 31 * h + detail.hashCode()
            return h
        }

        override fun toString(): String = "GatewayUplinkAck(accepted=$accepted)"
    }

    class KaspaWaitGrace(txId: ByteArray) : ControlPayload() {
        private val _txId: ByteArray

        init {
            require(txId.size == LinkFrameCodec.ID_BYTES) { "txId must be 32 bytes" }
            _txId = txId.copyOf()
        }

        val txId: ByteArray
            get() = _txId.copyOf()

        override fun equals(other: Any?): Boolean =
            this === other || (other is KaspaWaitGrace && _txId.contentEquals(other._txId))

        override fun hashCode(): Int = _txId.contentHashCode()

        override fun toString(): String = "KaspaWaitGrace(bytes=32)"
    }

    data class Unknown(val subType: UByte, val payloadSize: Int) : ControlPayload()
}

sealed class LinkFrame {
    class Hello(payloadBytes: ByteArray) : LinkFrame() {
        private val _payloadBytes: ByteArray = payloadBytes.copyOf()

        val payloadBytes: ByteArray
            get() = _payloadBytes.copyOf()

        override fun equals(other: Any?): Boolean =
            this === other || (other is Hello && _payloadBytes.contentEquals(other._payloadBytes))

        override fun hashCode(): Int = _payloadBytes.contentHashCode()

        override fun toString(): String = "Hello(bytes=${_payloadBytes.size})"
    }

    class Have(ids: List<ByteArray>) : LinkFrame() {
        private val _ids: List<ByteArray> = LinkFrameCodec.copyAndValidateUniqueIds(ids)

        val ids: List<ByteArray>
            get() = _ids.map { it.copyOf() }

        override fun equals(other: Any?): Boolean =
            this === other || (other is Have && LinkFrameCodec.idListsEqual(_ids, other._ids))

        override fun hashCode(): Int = LinkFrameCodec.idListHash(_ids)

        override fun toString(): String = "Have(count=${_ids.size})"
    }

    class Want(ids: List<ByteArray>) : LinkFrame() {
        private val _ids: List<ByteArray> = LinkFrameCodec.copyAndValidateUniqueIds(ids)

        val ids: List<ByteArray>
            get() = _ids.map { it.copyOf() }

        override fun equals(other: Any?): Boolean =
            this === other || (other is Want && LinkFrameCodec.idListsEqual(_ids, other._ids))

        override fun hashCode(): Int = LinkFrameCodec.idListHash(_ids)

        override fun toString(): String = "Want(count=${_ids.size})"
    }

    class Envelope(
        val envType: UByte,
        envId: ByteArray,
        val createdAtSec: Long,
        body: ByteArray
    ) : LinkFrame() {
        private val _envId: ByteArray
        private val _body: ByteArray

        init {
            require(envId.size == LinkFrameCodec.ID_BYTES) { "envId must be 32 bytes" }
            require(body.size in LinkFrameCodec.MIN_ENVELOPE_BODY_BYTES..LinkFrameCodec.MAX_ENVELOPE_BODY_BYTES) {
                "envelope body size out of range"
            }
            _envId = envId.copyOf()
            _body = body.copyOf()
        }

        val envId: ByteArray
            get() = _envId.copyOf()

        val body: ByteArray
            get() = _body.copyOf()

        val bodySize: Int
            get() = _body.size

        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is Envelope) return false
            return envType == other.envType &&
                createdAtSec == other.createdAtSec &&
                _envId.contentEquals(other._envId) &&
                _body.contentEquals(other._body)
        }

        override fun hashCode(): Int {
            var h = envType.hashCode()
            h = 31 * h + createdAtSec.hashCode()
            h = 31 * h + _envId.contentHashCode()
            h = 31 * h + _body.contentHashCode()
            return h
        }

        override fun toString(): String = "Envelope(type=$envType, bytes=${_body.size})"
    }

    data class Control(val payload: ControlPayload) : LinkFrame()

    data object Done : LinkFrame()

    data class Unknown(val frameType: UByte, val payloadLength: Int) : LinkFrame()
}

object LinkFrameCodec {
    const val FRAME_HEADER_BYTES = LinkCryptoConstants.FRAME_HEADER_BYTES
    const val FRAME_VERSION: UByte = LinkCryptoConstants.FRAME_VERSION

    const val FRAME_TYPE_HELLO: UByte = 0x01u
    const val FRAME_TYPE_HAVE: UByte = 0x02u
    const val FRAME_TYPE_WANT: UByte = 0x03u
    const val FRAME_TYPE_ENVELOPE: UByte = 0x04u
    const val FRAME_TYPE_CONTROL: UByte = 0x05u
    const val FRAME_TYPE_DONE: UByte = 0x06u

    const val MAX_FRAME_PAYLOAD_BYTES = LinkCryptoConstants.MAX_FRAME_PAYLOAD_BYTES
    const val MAX_FRAME_TOTAL_BYTES = FRAME_HEADER_BYTES + MAX_FRAME_PAYLOAD_BYTES

    const val ID_BYTES = 32
    const val MAX_ID_COUNT = 64
    const val MAX_HAVE_WANT_PAYLOAD_BYTES = 2 + (MAX_ID_COUNT * ID_BYTES)

    const val ENVELOPE_HEADER_BYTES = 1 + ID_BYTES + 8 + 4
    const val MIN_ENVELOPE_BODY_BYTES = 1
    const val MAX_ENVELOPE_BODY_BYTES = 32_768

    const val MAX_CONTROL_PAYLOAD_BYTES = 4_096
    const val CONTROL_FEED_PULL_REQUEST: UByte = 0x01u
    const val CONTROL_DM_DOWNLINK_REQUEST: UByte = 0x02u
    const val CONTROL_GATEWAY_UPLINK_ACK: UByte = 0x03u
    const val CONTROL_KASPA_WAIT_GRACE: UByte = 0x04u

    const val MAX_FEED_PULL_LIMIT = 50
    const val MAX_FEED_PULL_AUTHORS = 64
    const val MAX_ACK_DETAIL_BYTES = 128

    fun encode(frame: LinkFrame): ByteArray = when (frame) {
        is LinkFrame.Hello -> {
            val payload = frame.payloadBytes
            if (payload.size > MAX_FRAME_PAYLOAD_BYTES) {
                throw LinkFrameException("HELLO frame payload exceeds ceiling")
            }
            wrap(FRAME_TYPE_HELLO, payload)
        }
        is LinkFrame.Have -> wrap(FRAME_TYPE_HAVE, encodeIdList(frame.ids))
        is LinkFrame.Want -> wrap(FRAME_TYPE_WANT, encodeIdList(frame.ids))
        is LinkFrame.Envelope -> {
            val envId = frame.envId
            val body = frame.body
            if (frame.envType == 0x00u.toUByte()) {
                throw LinkFrameException("Envelope type 0x00 is reserved/invalid")
            }
            if (body.size !in MIN_ENVELOPE_BODY_BYTES..MAX_ENVELOPE_BODY_BYTES) {
                throw LinkFrameException("Envelope body size out of range")
            }
            val payload = ByteArray(ENVELOPE_HEADER_BYTES + body.size)
            payload[0] = frame.envType.toByte()
            System.arraycopy(envId, 0, payload, 1, ID_BYTES)
            LinkCryptoConstants.putLongBE(payload, 33, frame.createdAtSec)
            LinkCryptoConstants.putIntBE(payload, 41, body.size)
            System.arraycopy(body, 0, payload, ENVELOPE_HEADER_BYTES, body.size)
            wrap(FRAME_TYPE_ENVELOPE, payload)
        }
        is LinkFrame.Control -> wrap(FRAME_TYPE_CONTROL, encodeControl(frame.payload))
        LinkFrame.Done -> wrap(FRAME_TYPE_DONE, ByteArray(0))
        is LinkFrame.Unknown -> throw LinkFrameException("Cannot encode Unknown frame type")
    }

    fun decode(frameBytes: ByteArray): LinkFrame {
        if (frameBytes.size < FRAME_HEADER_BYTES) {
            throw LinkFrameException("Truncated frame header")
        }
        if (frameBytes[0].toUByte() != FRAME_VERSION) {
            throw LinkFrameException("Unsupported frame version")
        }
        val frameType = frameBytes[1].toUByte()
        if (frameType == 0x00u.toUByte()) {
            throw LinkFrameException("Invalid frame type 0x00")
        }
        val payloadLenUnsigned = LinkCryptoConstants.getIntBE(frameBytes, 2).toLong() and 0xFFFF_FFFFL
        if (payloadLenUnsigned > MAX_FRAME_PAYLOAD_BYTES.toLong()) {
            throw LinkFrameException("Frame payload length exceeds ceiling")
        }
        val payloadLen = payloadLenUnsigned.toInt()
        if (payloadLen != frameBytes.size - FRAME_HEADER_BYTES) {
            throw LinkFrameException("Frame payload length mismatch")
        }

        return when (frameType) {
            FRAME_TYPE_HELLO -> LinkFrame.Hello(frameBytes.copyOfRange(FRAME_HEADER_BYTES, frameBytes.size))
            FRAME_TYPE_HAVE -> LinkFrame.Have(decodeIdList(frameBytes, FRAME_HEADER_BYTES, payloadLen))
            FRAME_TYPE_WANT -> LinkFrame.Want(decodeIdList(frameBytes, FRAME_HEADER_BYTES, payloadLen))
            FRAME_TYPE_ENVELOPE -> decodeEnvelope(frameBytes, FRAME_HEADER_BYTES, payloadLen)
            FRAME_TYPE_CONTROL -> LinkFrame.Control(decodeControl(frameBytes, FRAME_HEADER_BYTES, payloadLen))
            FRAME_TYPE_DONE -> {
                if (payloadLen != 0) throw LinkFrameException("DONE frame must have empty payload")
                LinkFrame.Done
            }
            else -> LinkFrame.Unknown(frameType, payloadLen)
        }
    }

    private fun wrap(frameType: UByte, payload: ByteArray): ByteArray {
        if (payload.size > MAX_FRAME_PAYLOAD_BYTES) {
            throw LinkFrameException("Frame payload exceeds maximum size")
        }
        val out = ByteArray(FRAME_HEADER_BYTES + payload.size)
        out[0] = FRAME_VERSION.toByte()
        out[1] = frameType.toByte()
        LinkCryptoConstants.putIntBE(out, 2, payload.size)
        if (payload.isNotEmpty()) {
            System.arraycopy(payload, 0, out, FRAME_HEADER_BYTES, payload.size)
        }
        return out
    }

    private fun encodeIdList(ids: List<ByteArray>): ByteArray {
        if (ids.size > MAX_ID_COUNT) {
            throw LinkFrameException("ID list count exceeds $MAX_ID_COUNT")
        }
        val out = ByteArray(2 + ids.size * ID_BYTES)
        LinkCryptoConstants.putUShortBE(out, 0, ids.size)
        var offset = 2
        for (id in ids) {
            if (id.size != ID_BYTES) throw LinkFrameException("ID must be 32 bytes")
            System.arraycopy(id, 0, out, offset, ID_BYTES)
            offset += ID_BYTES
        }
        return out
    }

    private fun decodeIdList(src: ByteArray, offset: Int, payloadLen: Int): List<ByteArray> {
        if (payloadLen < 2 || payloadLen > MAX_HAVE_WANT_PAYLOAD_BYTES) {
            throw LinkFrameException("HAVE/WANT payload length out of range")
        }
        val count = LinkCryptoConstants.getUShortBE(src, offset)
        if (count > MAX_ID_COUNT) {
            throw LinkFrameException("HAVE/WANT count exceeds $MAX_ID_COUNT")
        }
        val expectedLen = 2 + count * ID_BYTES
        if (payloadLen != expectedLen) {
            throw LinkFrameException("HAVE/WANT payload length mismatch")
        }
        if (count == 0) return emptyList()

        val seen = HashSet<ByteKey>(count * 2)
        val out = ArrayList<ByteArray>(count)
        var pos = offset + 2
        for (i in 0 until count) {
            val id = src.copyOfRange(pos, pos + ID_BYTES)
            pos += ID_BYTES
            if (!seen.add(ByteKey(id))) {
                throw LinkFrameException("Duplicate ID in HAVE/WANT frame")
            }
            out.add(id)
        }
        return out
    }

    private fun decodeEnvelope(src: ByteArray, offset: Int, payloadLen: Int): LinkFrame.Envelope {
        if (payloadLen < ENVELOPE_HEADER_BYTES + MIN_ENVELOPE_BODY_BYTES) {
            throw LinkFrameException("Truncated ENVELOPE frame")
        }
        val envType = src[offset].toUByte()
        if (envType == 0x00u.toUByte()) {
            throw LinkFrameException("Envelope type 0x00 is reserved/invalid")
        }
        val envId = src.copyOfRange(offset + 1, offset + 1 + ID_BYTES)
        val createdAtSec = LinkCryptoConstants.getLongBE(src, offset + 33)
        val bodyLenUnsigned = LinkCryptoConstants.getIntBE(src, offset + 41).toLong() and 0xFFFF_FFFFL
        if (bodyLenUnsigned < MIN_ENVELOPE_BODY_BYTES.toLong() ||
            bodyLenUnsigned > MAX_ENVELOPE_BODY_BYTES.toLong()
        ) {
            throw LinkFrameException("ENVELOPE body length out of range")
        }
        val bodyLen = bodyLenUnsigned.toInt()
        if (payloadLen != ENVELOPE_HEADER_BYTES + bodyLen) {
            throw LinkFrameException("ENVELOPE payload length mismatch")
        }
        val body = src.copyOfRange(offset + ENVELOPE_HEADER_BYTES, offset + payloadLen)
        return LinkFrame.Envelope(envType = envType, envId = envId, createdAtSec = createdAtSec, body = body)
    }

    private fun encodeControl(payload: ControlPayload): ByteArray = when (payload) {
        is ControlPayload.FeedPullRequest -> {
            val authors = payload.authorPubkeys
            val out = ByteArray(1 + 8 + 1 + 1 + authors.size * ID_BYTES)
            out[0] = CONTROL_FEED_PULL_REQUEST.toByte()
            LinkCryptoConstants.putLongBE(out, 1, payload.sinceSec)
            out[9] = payload.limit.toByte()
            out[10] = authors.size.toByte()
            var pos = 11
            for (author in authors) {
                System.arraycopy(author, 0, out, pos, ID_BYTES)
                pos += ID_BYTES
            }
            out
        }
        ControlPayload.DmDownlinkRequest -> byteArrayOf(CONTROL_DM_DOWNLINK_REQUEST.toByte())
        is ControlPayload.GatewayUplinkAck -> {
            val detailBytes = payload.detail.toByteArray(Charsets.UTF_8)
            val out = ByteArray(1 + ID_BYTES + 1 + 2 + detailBytes.size)
            out[0] = CONTROL_GATEWAY_UPLINK_ACK.toByte()
            System.arraycopy(payload.eventId, 0, out, 1, ID_BYTES)
            out[33] = if (payload.accepted) 1 else 0
            LinkCryptoConstants.putUShortBE(out, 34, detailBytes.size)
            if (detailBytes.isNotEmpty()) {
                System.arraycopy(detailBytes, 0, out, 36, detailBytes.size)
            }
            out
        }
        is ControlPayload.KaspaWaitGrace -> {
            val out = ByteArray(1 + ID_BYTES)
            out[0] = CONTROL_KASPA_WAIT_GRACE.toByte()
            System.arraycopy(payload.txId, 0, out, 1, ID_BYTES)
            out
        }
        is ControlPayload.Unknown -> throw LinkFrameException("Cannot encode Unknown control sub-type")
    }

    private fun decodeControl(src: ByteArray, offset: Int, payloadLen: Int): ControlPayload {
        if (payloadLen < 1 || payloadLen > MAX_CONTROL_PAYLOAD_BYTES) {
            throw LinkFrameException("CONTROL payload length out of range")
        }
        val subType = src[offset].toUByte()
        return when (subType) {
            CONTROL_FEED_PULL_REQUEST -> {
                if (payloadLen < 11) throw LinkFrameException("Truncated FEED_PULL_REQUEST")
                val sinceSec = LinkCryptoConstants.getLongBE(src, offset + 1)
                if (sinceSec < 0L) throw LinkFrameException("Negative since_sec in FEED_PULL_REQUEST")
                val limit = src[offset + 9].toInt() and 0xFF
                if (limit !in 1..MAX_FEED_PULL_LIMIT) {
                    throw LinkFrameException("FEED_PULL_REQUEST limit out of range")
                }
                val count = src[offset + 10].toInt() and 0xFF
                if (count !in 1..MAX_FEED_PULL_AUTHORS) {
                    throw LinkFrameException("FEED_PULL_REQUEST author count out of range")
                }
                val expectedLen = 11 + count * ID_BYTES
                if (payloadLen != expectedLen) {
                    throw LinkFrameException("FEED_PULL_REQUEST length mismatch")
                }
                val authors = ArrayList<ByteArray>(count)
                var pos = offset + 11
                for (i in 0 until count) {
                    authors.add(src.copyOfRange(pos, pos + ID_BYTES))
                    pos += ID_BYTES
                }
                ControlPayload.FeedPullRequest(sinceSec = sinceSec, limit = limit, authorPubkeys = authors)
            }
            CONTROL_DM_DOWNLINK_REQUEST -> {
                if (payloadLen != 1) throw LinkFrameException("DM_DOWNLINK_REQUEST must be empty")
                ControlPayload.DmDownlinkRequest
            }
            CONTROL_GATEWAY_UPLINK_ACK -> {
                if (payloadLen < 36) throw LinkFrameException("Truncated GATEWAY_UPLINK_ACK")
                val eventId = src.copyOfRange(offset + 1, offset + 1 + ID_BYTES)
                val accepted = when (src[offset + 33].toInt() and 0xFF) {
                    0 -> false
                    1 -> true
                    else -> throw LinkFrameException("Invalid accepted flag in GATEWAY_UPLINK_ACK")
                }
                val detailLen = LinkCryptoConstants.getUShortBE(src, offset + 34)
                if (detailLen > MAX_ACK_DETAIL_BYTES) {
                    throw LinkFrameException("GATEWAY_UPLINK_ACK detail exceeds maximum length")
                }
                if (payloadLen != 36 + detailLen) {
                    throw LinkFrameException("GATEWAY_UPLINK_ACK length mismatch")
                }
                val detail = decodeStrictUtf8NoControls(src, offset + 36, detailLen)
                ControlPayload.GatewayUplinkAck(eventId = eventId, accepted = accepted, detail = detail)
            }
            CONTROL_KASPA_WAIT_GRACE -> {
                if (payloadLen != 33) throw LinkFrameException("KASPA_WAIT_GRACE must be 33 bytes")
                ControlPayload.KaspaWaitGrace(src.copyOfRange(offset + 1, offset + 33))
            }
            else -> ControlPayload.Unknown(subType = subType, payloadSize = payloadLen - 1)
        }
    }

    internal fun decodeStrictUtf8NoControls(src: ByteArray, offset: Int, length: Int): String {
        if (length == 0) return ""
        val decoded = try {
            Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(src, offset, length))
                .toString()
        } catch (_: CharacterCodingException) {
            throw LinkFrameException("Invalid UTF-8 in CONTROL detail")
        }
        if (containsForbiddenControlChar(decoded)) {
            throw LinkFrameException("Control character in CONTROL detail")
        }
        return decoded
    }

    internal fun containsForbiddenControlChar(text: String): Boolean {
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            if (Character.isISOControl(cp) ||
                cp == 0x061C ||
                cp == 0x200E ||
                cp == 0x200F ||
                cp == 0x2028 ||
                cp == 0x2029 ||
                cp in 0x202A..0x202E ||
                cp in 0x2066..0x2069
            ) {
                return true
            }
            i += Character.charCount(cp)
        }
        return false
    }

    internal fun copyAndValidateUniqueIds(ids: List<ByteArray>): List<ByteArray> {
        require(ids.size <= MAX_ID_COUNT) { "ID list count exceeds $MAX_ID_COUNT" }
        val seen = HashSet<ByteKey>(ids.size * 2 + 1)
        val out = ArrayList<ByteArray>(ids.size)
        for (id in ids) {
            require(id.size == ID_BYTES) { "ID must be 32 bytes" }
            val copy = id.copyOf()
            require(seen.add(ByteKey(copy))) { "Duplicate ID not allowed" }
            out.add(copy)
        }
        return out
    }

    internal fun idListsEqual(a: List<ByteArray>, b: List<ByteArray>): Boolean {
        if (a.size != b.size) return false
        for (i in a.indices) {
            if (!a[i].contentEquals(b[i])) return false
        }
        return true
    }

    internal fun idListHash(ids: List<ByteArray>): Int {
        var h = 1
        for (id in ids) h = 31 * h + id.contentHashCode()
        return h
    }

    internal class ByteKey(val bytes: ByteArray) {
        private val hash: Int = bytes.contentHashCode()

        override fun equals(other: Any?): Boolean =
            this === other || (other is ByteKey && bytes.contentEquals(other.bytes))

        override fun hashCode(): Int = hash
    }
}
