package app.kyrn.feed

import android.content.Context
import app.kyrn.nostr.NostrKind
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

data class OwnProfileLoad(
    val status: Status,
    val profile: ProfileData?,
    val createdAt: Int,
    val fromServer: Boolean,
    val note: String?
) {
    enum class Status {
        READY,
        NOT_FOUND,
        FAILED
    }
}

object OwnProfile {
    suspend fun load(context: Context, pubkeyHex: String, createdHere: Boolean): OwnProfileLoad =
        withContext(Dispatchers.IO) {
            val db = try { FeedDatabase.getInstance(context) } catch (_: Exception) { null }
            val dbEvent = try {
                db?.getProfileEvent(pubkeyHex)?.takeIf { ProfileVerifier.isAcceptable(it, pubkeyHex) }
            } catch (_: Exception) {
                null
            }
            val prefJson = FeedAccount.ownProfileJson.value
            val prefParsed = prefJson?.let { ProfileMetadata.parse(it) }
            val prefAt = FeedAccount.ownProfileCreatedAt(context)
            val dbParsed = dbEvent?.let { ProfileMetadata.parse(it) }

            val (localParsed, localAt) = when {
                dbEvent != null && dbParsed != null && (prefParsed == null || dbEvent.createdAt > prefAt) -> {
                    FeedAccount.saveOwnProfile(context, dbEvent.content, dbEvent.createdAt)
                    dbParsed to dbEvent.createdAt
                }
                else -> prefParsed to prefAt
            }

            val fetch = FeedNetwork.fetchLatestProfile(context, pubkeyHex)
            val pendingProfile = try {
                db?.getPendingPublishes(pubkeyHex)?.firstOrNull { it.event.kind == NostrKind.METADATA }
            } catch (_: Exception) {
                null
            }
            val ev = fetch.event
            if (ev != null) {
                val parsed = ProfileMetadata.parse(ev)
                    ?: return@withContext OwnProfileLoad(
                        OwnProfileLoad.Status.FAILED, null, ev.createdAt, true,
                        "The newest profile on the servers could not be read, so it is not safe to change it."
                    )
                if (ev.createdAt >= localAt || localParsed == null) {
                    FeedAccount.saveOwnProfile(context, ev.content, ev.createdAt)
                    return@withContext OwnProfileLoad(OwnProfileLoad.Status.READY, parsed, ev.createdAt, true, null)
                }
                return@withContext OwnProfileLoad(
                    OwnProfileLoad.Status.READY, localParsed, localAt, false,
                    "The copy saved on this phone is newer than what the servers returned."
                )
            }

            if (fetch.failed) {
                if (localParsed != null) {
                    val offlineNote = if (pendingProfile?.sentViaGateway == true) {
                        "Sent via a nearby phone (waiting for internet to confirm)."
                    } else {
                        "Offline: your changes will be sent when the servers can be reached."
                    }
                    return@withContext OwnProfileLoad(
                        OwnProfileLoad.Status.READY, localParsed, localAt, false,
                        offlineNote
                    )
                }
                if (createdHere) {
                    return@withContext OwnProfileLoad(
                        OwnProfileLoad.Status.READY, null, 0, false,
                        "Could not reach the servers yet. You can still set up your profile now."
                    )
                }
                return@withContext OwnProfileLoad(
                    OwnProfileLoad.Status.FAILED, null, 0, false,
                    "Could not read your current profile from the servers, so nothing can be saved yet. " +
                        "Saving now could erase details set by other apps."
                )
            }

            val hasPendingProfile = pendingProfile != null
            if (localParsed != null && (createdHere || hasPendingProfile)) {
                val note = when {
                    pendingProfile?.sentViaGateway == true -> "Sent via a nearby phone (waiting for internet to confirm)."
                    hasPendingProfile -> "Waiting to finish syncing your saved profile to relays."
                    else -> null
                }
                return@withContext OwnProfileLoad(
                    OwnProfileLoad.Status.READY, localParsed, localAt, false,
                    note
                )
            }
            if (createdHere) return@withContext OwnProfileLoad(OwnProfileLoad.Status.READY, localParsed, localAt, false, null)
            OwnProfileLoad(OwnProfileLoad.Status.NOT_FOUND, null, 0, false, null)
        }
}
