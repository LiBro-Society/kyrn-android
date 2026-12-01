package com.bitchat.android.feed.media

import android.content.Context
import com.bitchat.android.feed.FeedAccount
import com.bitchat.android.feed.FeedNetwork
import com.bitchat.android.feed.FeedPost
import com.bitchat.android.nostr.NostrEvent
import com.bitchat.android.nostr.NostrFilter
import com.bitchat.android.nostr.NostrRelayManager
import com.google.gson.Gson
import com.google.gson.annotations.SerializedName
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID

/** One uploaded picture: its public address and the description that goes into the note's `imeta` tag. */
data class UploadedPicture(val url: String, val mime: String, val sha256: String)

/** Pure rules for turning uploaded pictures into a note. */
object PhotoPostLogic {
    /** What a reply is answering, as stored with the queued post. */
    data class ReplyRef(val parentId: String, val parentPubkey: String, val rootId: String)

    /** A queued post is a top-level note, a reply with everything stored, or a reply that lacks data and must wait. */
    sealed class ReplyOf {
        object None : ReplyOf()
        class Reply(val ref: ReplyRef) : ReplyOf()
        class ReplyIncomplete(val parentId: String) : ReplyOf()
    }

    fun replyOf(post: PendingPhotoPost): ReplyOf {
        val parent = post.replyToId ?: return ReplyOf.None
        val author = post.replyToPubkey ?: return ReplyOf.ReplyIncomplete(parent)
        return ReplyOf.Reply(ReplyRef(parent, author, post.rootId ?: parent))
    }

    /** NIP-10 tags for a reply, the same as NostrEvent.createReply builds them. */
    fun replyTags(ref: ReplyRef): List<List<String>> =
        if (ref.parentId == ref.rootId) listOf(listOf("e", ref.rootId, "", "root"), listOf("p", ref.parentPubkey))
        else listOf(listOf("e", ref.rootId, "", "root"), listOf("e", ref.parentId, "", "reply"), listOf("p", ref.parentPubkey))

    /** The stand-in parent post handed to the publish call: only id, author and root matter for the tags. */
    fun parentStub(ref: ReplyRef): FeedPost =
        FeedPost(ref.parentId, ref.parentPubkey, 0, "", rootId = ref.rootId.takeIf { it != ref.parentId })

    /** NIP-92 `imeta` tag for one uploaded picture. */
    fun imetaTag(p: UploadedPicture): List<String> =
        listOf("imeta", "url ${p.url}", "m ${p.mime}", "x ${p.sha256}")

    fun imetaTags(pictures: List<UploadedPicture>): List<List<String>> = pictures.map(::imetaTag)

    /** At most [NoteMediaExtractor.MAX_PICTURES] pictures go into one post. */
    fun limit(count: Int): Int = count.coerceIn(0, NoteMediaExtractor.MAX_PICTURES)
}

/** Backoff between upload retries while online: 30 s, 2 min, 10 min, then every 30 min. */
object PhotoRetry {
    private val SCHEDULE_MS = longArrayOf(30_000L, 120_000L, 600_000L)
    const val STEADY_MS = 1_800_000L

    /** Wait before retry number attempt (0 is the first retry). */
    fun delayMs(attempt: Int): Long = if (attempt in SCHEDULE_MS.indices) SCHEDULE_MS[attempt] else STEADY_MS
}

/** A post that is waiting for its pictures to be uploaded. The whole post waits: nothing is sent until every picture is up. */
data class PendingPhotoPost(
    @SerializedName("id") val id: String,
    @SerializedName("text") val text: String,
    /** Parent event id when this is a reply. With [replyToPubkey] and [rootId] it is everything the reply tags need. */
    @SerializedName("replyToId") val replyToId: String?,
    @SerializedName("files") val files: List<Entry>,
    @SerializedName("createdAtMs") val createdAtMs: Long,
    @SerializedName("replyToPubkey") val replyToPubkey: String? = null,
    @SerializedName("rootId") val rootId: String? = null,
    @SerializedName("authorPubkey") val authorPubkey: String? = null
) {
    data class Entry(
        @SerializedName("name") val name: String,
        @SerializedName("mime") val mime: String,
        @SerializedName("sha256") val sha256: String
    )
}

/**
 * Durable queue for posts with photos. [enqueue] stores the prepared pictures (EXIF already stripped)
 * in the app's private storage; [flush] uploads them when there is a connection and then publishes
 * the post. Text-only posts never go through here. Offline, a post with a photo waits whole and the
 * screens show "Waiting to upload photo".
 */
object PhotoPostQueue {
    private const val DIR = "photo_posts"
    private val gson = Gson()
    private val mutex = Mutex()

    private val _pending = MutableStateFlow<List<PendingPhotoPost>>(emptyList())
    val pending: StateFlow<List<PendingPhotoPost>> = _pending

    private fun root(context: Context) = File(context.applicationContext.filesDir, DIR)

    fun load(context: Context) {
        _pending.value = readAll(context)
    }

    private fun readAll(context: Context): List<PendingPhotoPost> =
        (root(context).listFiles() ?: emptyArray())
            .filter { it.isDirectory }
            .mapNotNull { dir ->
                try {
                    File(dir, "meta.json").takeIf { it.exists() }?.readText()?.let { gson.fromJson(it, PendingPhotoPost::class.java) }
                } catch (_: Exception) {
                    null
                }
            }
            .sortedBy { it.createdAtMs }

    suspend fun enqueue(
        context: Context,
        text: String,
        reply: PhotoPostLogic.ReplyRef?,
        images: List<PreparedImage>
    ): PendingPhotoPost =
        withContext(Dispatchers.IO) {
            val id = UUID.randomUUID().toString()
            val dir = File(root(context), id).apply { mkdirs() }
            val entries = images.take(PhotoPostLogic.limit(images.size)).mapIndexed { i, img ->
                val name = "$i.bin"
                File(dir, name).writeBytes(img.bytes)
                PendingPhotoPost.Entry(name, img.mime, img.sha256)
            }
            val post = PendingPhotoPost(
                id, text, reply?.parentId, entries, System.currentTimeMillis(),
                replyToPubkey = reply?.parentPubkey,
                rootId = reply?.rootId,
                authorPubkey = FeedAccount.state.value.publicKeyHex?.trim()?.lowercase()
            )
            File(dir, "meta.json").writeText(gson.toJson(post))
            _pending.value = readAll(context)
            post
        }

    /** Local file for a queued picture (shown as a preview while it waits). */
    fun file(context: Context, post: PendingPhotoPost, entry: PendingPhotoPost.Entry): File =
        File(File(root(context), post.id), entry.name)

    /** Uploads and publishes every queued post it can. Safe to call often; one run at a time. Returns how many were sent. */
    suspend fun flush(context: Context): Int = mutex.withLock {
        withContext(Dispatchers.IO) {
            val app = context.applicationContext
            val pub = FeedAccount.state.value.publicKeyHex ?: return@withContext 0
            val priv = FeedAccount.privateKeyHex(app) ?: return@withContext 0
            if (UserBlossomServers.cached().isEmpty()) UserBlossomServers.refresh(app, pub)
            val servers = BlossomServers.choose(UserBlossomServers.cached())
            var sent = 0
            for (post in readAll(app)) {
                // Never sign or publish a queued photo post under a different account key.
                val postAuthor = post.authorPubkey?.trim()?.lowercase()
                if (!postAuthor.isNullOrEmpty() && !postAuthor.equals(pub, ignoreCase = true)) {
                    continue
                }
                val uploaded = ArrayList<UploadedPicture>()
                var ok = true
                for (e in post.files) {
                    val bytes = try { file(app, post, e).readBytes() } catch (_: Exception) { ok = false; break }
                    when (val r = BlossomUploader.upload(app, PreparedImage(bytes, e.mime, e.sha256), servers, pub, priv)) {
                        is UploadResult.Ok -> uploaded += UploadedPicture(r.url, e.mime, e.sha256)
                        is UploadResult.Failed -> { ok = false; break }
                    }
                }
                if (!ok) continue
                // A reply is rebuilt from what was stored; it never falls back to a top-level note.
                val replyTo: FeedPost? = when (val r = PhotoPostLogic.replyOf(post)) {
                    PhotoPostLogic.ReplyOf.None -> null
                    is PhotoPostLogic.ReplyOf.Reply -> PhotoPostLogic.parentStub(r.ref)
                    is PhotoPostLogic.ReplyOf.ReplyIncomplete ->
                        FeedNetwork.findPostById(app, r.parentId) ?: continue // older entry, parent unknown: keep waiting
                }
                val published = FeedNetwork.publishNote(
                    app, post.text, replyTo,
                    mediaUrls = uploaded.map { it.url },
                    imetaTags = PhotoPostLogic.imetaTags(uploaded)
                )
                if (published) {
                    File(root(app), post.id).deleteRecursively()
                    sent++
                }
            }
            _pending.value = readAll(app)
            sent
        }
    }

    /**
     * While online and the queue is not empty: flush, and after a round that left posts behind try again later
     * (see PhotoRetry). Returns when the queue is empty. Cancel it when the phone goes offline.
     */
    suspend fun retryUntilEmpty(context: Context) {
        var attempt = 0
        while (true) {
            flush(context)
            if (_pending.value.isEmpty()) return
            kotlinx.coroutines.delay(PhotoRetry.delayMs(attempt))
            attempt++
        }
    }

    /** Panic wipe / account change: forget every waiting post, its pictures, and cached Blossom servers. */
    fun wipe(context: Context) {
        try { root(context).deleteRecursively() } catch (_: Exception) { }
        _pending.value = emptyList()
        UserBlossomServers.clear()
    }
}

/** The user's own Blossom server list (kind 10063), kept in memory once fetched. */
object UserBlossomServers {
    private const val KIND = 10063
    private const val OWNER = "blossom-list"

    @Volatile
    private var servers: List<String> = emptyList()

    fun cached(): List<String> = servers

    fun set(list: List<String>) {
        servers = list
    }

    fun clear() {
        servers = emptyList()
        BlossomUploader.clearUploadedUrlCache()
    }

    /** Looks up the account's newest kind 10063 on the feed relays and keeps its server list. */
    suspend fun refresh(context: Context, pubkey: String, timeoutMs: Long = 5_000) = withContext(Dispatchers.IO) {
        try {
            val m = NostrRelayManager.getInstance(context)
            val relays = FeedNetwork.feedReadRelays(context)
            val best = java.util.concurrent.atomic.AtomicReference<NostrEvent?>(null)
            val eose = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
            val subId = m.subscribe(
                filter = NostrFilter(authors = listOf(pubkey), kinds = listOf(KIND), limit = 3),
                handler = { ev ->
                    // Verify signature before comparing timestamps so forged high-createdAt events cannot DoS.
                    if (ev.kind == KIND && ev.pubkey.equals(pubkey, ignoreCase = true) &&
                        ev.sig != null && ev.isValidSignature()
                    ) {
                        best.updateAndGet { cur -> if (cur == null || ev.createdAt > cur.createdAt) ev else cur }
                    }
                },
                targetRelayUrls = relays,
                owner = OWNER,
                observeOnly = true,
                onEose = { r -> eose.add(r) }
            )
            try {
                var waited = 0L
                while (waited < timeoutMs) {
                    kotlinx.coroutines.delay(250)
                    waited += 250
                    if (best.get() != null && (eose.isNotEmpty() || waited >= 2_000L)) break
                    if (eose.size >= relays.size && relays.isNotEmpty()) break
                }
            } finally {
                try { m.unsubscribe(subId) } catch (_: Exception) { }
            }
            val ev = best.get()
            if (ev != null && ev.sig != null && ev.isValidSignature()) {
                servers = BlossomServers.fromServerListTags(ev.tags)
            }
        } catch (_: Exception) {
        }
    }
}
