package app.kyrn.testhook

import android.content.Context
import android.content.Intent
import app.kyrn.service.LinkServiceHolder
import org.json.JSONObject

object TestHookDriver {
    suspend fun execute(context: Context, cmd: String, @Suppress("UNUSED_PARAMETER") intent: Intent): JSONObject =
        when (cmd) {
            "ping" -> JSONObject().put("status", "ok").put("cmd", "ping")
            "status" -> {
                val controller = LinkServiceHolder.tryGetLinkController()
                JSONObject()
                    .put("status", "ok")
                    .put("cmd", "status")
                    .put("radio_state", controller?.radioState?.value?.name ?: "STOPPED")
                    .put("verified_peers", controller?.peerRegistry?.activePeers()?.size ?: 0)
                    .put("queued_envelopes", controller?.envelopeQueue?.count() ?: 0)
            }
            "wipe" -> {
                LinkServiceHolder.tryGetLinkController()?.wipeAndRotate()
                JSONObject().put("status", "ok").put("cmd", "wipe")
            }
            else -> JSONObject()
                .put("status", "error")
                .put("cmd", cmd)
                .put("error", "unsupported_cmd_after_layer_b_migration")
        }
}
