package app.kyrn.util

import android.content.Context
import java.util.UUID

/**
 * Clean-room application constants owned by Kyrn (pure MPL-2.0).
 * Keeps Kyrn's own BLE service/characteristic UUIDs and internal intent/permission identifiers.
 */
object KyrnConstants {
    object Ble {
        val SERVICE_UUID: UUID = UUID.fromString("FBFBF912-1154-4E7C-A54C-FB48B893A131")
        val CHARACTERISTIC_UUID: UUID = UUID.fromString("E0C97D0D-0141-4578-B25E-14228C3E9263")
        val DESCRIPTOR_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
    }

    object Intents {
        const val ACTION_FORCE_FINISH: String = "app.kyrn.ACTION_FORCE_FINISH"
        const val ACTION_MARK_READ: String = "app.kyrn.action.MARK_CONVERSATION_READ"
        const val ACTION_STOP_NEARBY: String = "app.kyrn.action.STOP_NEARBY"

        const val EXTRA_OPEN_PRIVATE_CHAT: String = "open_private_chat"
        const val EXTRA_PEER_ID: String = "peer_id"
        const val EXTRA_INTERNAL_TOKEN: String = "app.kyrn.internal.NOTIFICATION_TOKEN"

        const val MAX_PEER_ID_CHARS: Int = 128

        fun permissionForceFinish(context: Context): String =
            "${context.packageName}.permission.FORCE_FINISH"
    }

    object Media {
        const val MAX_MESH_IMAGE_BYTES: Int = 56 * 1024
        const val MAX_MESH_INPUT_BYTES: Long = 10L * 1024L * 1024L
        const val MAX_INPUT_DIMENSION: Int = 16_384
        const val MAX_INPUT_PIXELS: Long = 64_000_000L
    }

    object Limits {
        const val MAX_NICKNAME_LENGTH: Int = 15
        const val MAX_PREVIEW_CHARS: Int = 256
    }

    fun ByteArray.toHex(): String = buildString(size * 2) {
        for (b in this@toHex) {
            val v = b.toInt() and 0xFF
            append(HEX_CHARS[v ushr 4])
            append(HEX_CHARS[v and 0x0F])
        }
    }

    private const val HEX_CHARS = "0123456789abcdef"
}
