package app.kyrn.feed.media

import android.content.Context
import app.kyrn.feed.FeedAccount
import app.kyrn.feed.FeedNetwork
import app.kyrn.feed.FeedPost
import app.kyrn.nostr.NostrEvent
import app.kyrn.nostr.NostrFilter
import app.kyrn.nostr.RelayPool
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

data class UploadedPicture(val url: String, val mime: String, val sha256: String)

object PhotoPostLogic {
    data class ReplyRef(val parentId: String, val parentPubkey: String, val rootId: String)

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

    fun replyTags(ref: ReplyRef): List<List<String>> =
        if (ref.parentId == ref.rootId) listOf(listOf("e", ref.rootId, "", "root"), listOf("p", ref.parentPubkey))
        else listOf(listOf("e", ref.rootId, "", "root"), listOf("e", ref.parentId, "", "reply"), listOf("p", ref.parentPubkey))

    fun parentStub(ref: ReplyRef): FeedPost =
        FeedPost(ref.parentId, ref.parentPubkey, 0, "", rootId = ref.rootId.takeIf { it != ref.parentId })

    fun imetaTag(p: UploadedPicture): List<String> =
        listOf("imeta", "url ${p.url}", "m ${p.mime}", "x ${p.sha256}")

    fun imetaTags(pictures: List<UploadedPicture>): List<List<String>> = pictures.map(::imetaTag)

    fun limit(count: Int): Int = count.coerceIn(0, NoteMediaExtractor.MAX_PICTURES)
}

object PhotoRetry {
    private val SCHEDULE_MS = longArrayOf(30_000L, 120_000L, 600_000L)
    const val STEADY_MS = 1_800_000L

    fun delayMs(attempt: Int): Long = if (attempt in SCHEDULE_MS.indices) SCHEDULE_MS[attempt] else STEADY_MS
}

data class PendingPhotoPost(
    @SerializedName("id") val id: String,
    @SerializedName("text") val text: String,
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

    fun file(context: Context, post: PendingPhotoPost, entry: PendingPhotoPost.Entry): File =
        File(File(root(context), post.id), entry.name)

    suspend fun flush(context: Context): Int = mutex.withLock {
        withContext(Dispatchers.IO) {
            val app = context.applicationContext
            val pub = FeedAccount.state.value.publicKeyHex ?: return@withContext 0
            val priv = FeedAccount.privateKeyHex(app) ?: return@withContext 0
            if (UserBlossomServers.cached().isEmpty()) UserBlossomServers.refresh(app, pub)
            val servers = BlossomServers.choose(UserBlossomServers.cached())
            var sent = 0
            for (post in readAll(app)) {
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
                val replyTo: FeedPost? = when (val r = PhotoPostLogic.replyOf(post)) {
                    PhotoPostLogic.ReplyOf.None -> null
                    is PhotoPostLogic.ReplyOf.Reply -> PhotoPostLogic.parentStub(r.ref)
                    is PhotoPostLogic.ReplyOf.ReplyIncomplete ->
                        FeedNetwork.findPostById(app, r.parentId) ?: continue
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

    suspend fun retryUntilEmpty(context: Context) {
        var attempt = 0
        while (true) {
            flush(context)
            if (_pending.value.isEmpty()) return
            kotlinx.coroutines.delay(PhotoRetry.delayMs(attempt))
            attempt++
        }
    }

    fun wipe(context: Context) {
        try { root(context).deleteRecursively() } catch (_: Exception) { }
        _pending.value = emptyList()
        UserBlossomServers.clear()
    }
}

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

    suspend fun refresh(context: Context, pubkey: String, timeoutMs: Long = 5_000) = withContext(Dispatchers.IO) {
        try {
            val m = RelayPool.getInstance(context)
            val relays = FeedNetwork.feedReadRelays(context)
            val best = java.util.concurrent.atomic.AtomicReference<NostrEvent?>(null)
            val eose = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
            val subId = m.subscribe(
                filter = NostrFilter(authors = listOf(pubkey), kinds = listOf(KIND), limit = 3),
                handler = { ev ->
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
