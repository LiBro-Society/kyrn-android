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
import java.util.concurrent.atomic.AtomicLong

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
    @SerializedName("authorPubkey") val authorPubkey: String? = null,
    @SerializedName("video") val video: VideoEntry? = null
) {
    data class Entry(
        @SerializedName("name") val name: String,
        @SerializedName("mime") val mime: String,
        @SerializedName("sha256") val sha256: String
    )

    data class VideoEntry(
        @SerializedName("name") val name: String,
        @SerializedName("mime") val mime: String,
        @SerializedName("sha256") val sha256: String,
        @SerializedName("sizeBytes") val sizeBytes: Long,
        @SerializedName("durationSeconds") val durationSeconds: Int? = null,
        @SerializedName("width") val width: Int? = null,
        @SerializedName("height") val height: Int? = null,
        @SerializedName("posterName") val posterName: String? = null,
        @SerializedName("posterMime") val posterMime: String? = null,
        @SerializedName("posterSha256") val posterSha256: String? = null
    )

    val hasVideo: Boolean get() = video != null
}

object PhotoPostQueue {
    private const val DIR = "photo_posts"
    internal const val MAX_QUEUE_TOTAL_BYTES: Long = 100L * 1024 * 1024
    private const val MAX_POSTER_BYTES: Long = 2L * 1024 * 1024
    private val gson = Gson()
    private val mutex = Mutex()
    private val wipeEpoch = AtomicLong(0L)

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
        images: List<PreparedImage>,
        expectedAuthorPubkey: String? = FeedAccount.state.value.publicKeyHex
    ): PendingPhotoPost? = mutex.withLock {
        withContext(Dispatchers.IO) {
            val epoch = wipeEpoch.get()
            val author = expectedAuthorPubkey?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
            if (author == null || FeedAccount.state.value.wiping ||
                !FeedAccount.state.value.publicKeyHex.equals(author, ignoreCase = true)
            ) {
                return@withContext null
            }
            val id = UUID.randomUUID().toString()
            val dir = File(root(context), id).apply { mkdirs() }
            try {
                val entries = images.take(PhotoPostLogic.limit(images.size)).mapIndexed { i, img ->
                    val name = "$i.bin"
                    File(dir, name).writeBytes(img.bytes)
                    PendingPhotoPost.Entry(name, img.mime, img.sha256)
                }
                val post = PendingPhotoPost(
                    id, text, reply?.parentId, entries, System.currentTimeMillis(),
                    replyToPubkey = reply?.parentPubkey,
                    rootId = reply?.rootId,
                    authorPubkey = author
                )
                File(dir, "meta.json").writeText(gson.toJson(post))
                if (wipeEpoch.get() != epoch || FeedAccount.state.value.wiping ||
                    !FeedAccount.state.value.publicKeyHex.equals(author, ignoreCase = true)
                ) {
                    runCatching { dir.deleteRecursively() }
                    return@withContext null
                }
                _pending.value = readAll(context)
                post
            } catch (_: Exception) {
                runCatching { dir.deleteRecursively() }
                null
            }
        }
    }

    suspend fun remove(context: Context, postId: String): Boolean = mutex.withLock {
        withContext(Dispatchers.IO) {
            val clean = postId.trim()
            if (clean.isEmpty() || clean.contains('/') || clean.contains('\\') || clean.contains("..")) {
                return@withContext false
            }
            val dir = File(root(context), clean)
            val removed = if (dir.exists()) runCatching { dir.deleteRecursively() }.getOrDefault(false) else false
            _pending.value = readAll(context)
            removed
        }
    }

    fun file(context: Context, post: PendingPhotoPost, entry: PendingPhotoPost.Entry): File =
        File(File(root(context), post.id), entry.name)

    fun videoFile(context: Context, post: PendingPhotoPost, video: PendingPhotoPost.VideoEntry): File =
        File(File(root(context), post.id), video.name)

    fun videoPosterFile(context: Context, post: PendingPhotoPost): File? {
        val posterName = post.video?.posterName?.takeIf { it.isNotBlank() } ?: return null
        return File(File(root(context), post.id), posterName).takeIf { it.isFile && it.length() > 0L }
    }

    private fun currentQueueBytes(context: Context): Long =
        root(context).walkTopDown().filter { it.isFile }.sumOf { it.length() }

    suspend fun enqueueVideo(
        context: Context,
        text: String,
        reply: PhotoPostLogic.ReplyRef?,
        media: PreparedMediaFile,
        expectedAuthorPubkey: String? = FeedAccount.state.value.publicKeyHex
    ): PendingPhotoPost? = mutex.withLock {
        withContext(Dispatchers.IO) {
            val epoch = wipeEpoch.get()
            val author = expectedAuthorPubkey?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
            if (author == null || FeedAccount.state.value.wiping ||
                !FeedAccount.state.value.publicKeyHex.equals(author, ignoreCase = true)
            ) {
                return@withContext null
            }
            if (!media.file.isFile || media.file.length() <= 0L) return@withContext null
            val addedBytes = media.file.length() + (media.posterJpeg?.bytes?.size?.toLong() ?: 0L)
            if (currentQueueBytes(context) + addedBytes > MAX_QUEUE_TOTAL_BYTES) {
                return@withContext null
            }
            val id = UUID.randomUUID().toString()
            val dir = File(root(context), id).apply { mkdirs() }
            val videoName = "video.mp4"
            val destVideo = File(dir, videoName)
            try {
                if (!media.file.renameTo(destVideo)) {
                    media.file.copyTo(destVideo, overwrite = true)
                    runCatching { media.file.delete() }
                }
                var posterName: String? = null
                var posterMime: String? = null
                var posterSha256: String? = null
                media.posterJpeg?.let { poster ->
                    val pName = "poster.jpg"
                    File(dir, pName).writeBytes(poster.bytes)
                    posterName = pName
                    posterMime = poster.mime
                    posterSha256 = poster.sha256
                }
                val entry = PendingPhotoPost.VideoEntry(
                    name = videoName,
                    mime = media.mime,
                    sha256 = media.sha256,
                    sizeBytes = destVideo.length(),
                    durationSeconds = media.durationSeconds,
                    width = media.width,
                    height = media.height,
                    posterName = posterName,
                    posterMime = posterMime,
                    posterSha256 = posterSha256
                )
                val post = PendingPhotoPost(
                    id = id,
                    text = text,
                    replyToId = reply?.parentId,
                    files = emptyList(),
                    createdAtMs = System.currentTimeMillis(),
                    replyToPubkey = reply?.parentPubkey,
                    rootId = reply?.rootId,
                    authorPubkey = author,
                    video = entry
                )
                File(dir, "meta.json").writeText(gson.toJson(post))
                if (wipeEpoch.get() != epoch || FeedAccount.state.value.wiping ||
                    !FeedAccount.state.value.publicKeyHex.equals(author, ignoreCase = true)
                ) {
                    runCatching { dir.deleteRecursively() }
                    return@withContext null
                }
                _pending.value = readAll(context)
                post
            } catch (_: Exception) {
                runCatching { dir.deleteRecursively() }
                null
            }
        }
    }

    suspend fun flush(context: Context): Int = mutex.withLock {
        withContext(Dispatchers.IO) {
            val epoch = wipeEpoch.get()
            val app = context.applicationContext
            if (FeedAccount.state.value.wiping) return@withContext 0
            val pub = FeedAccount.state.value.publicKeyHex?.trim()?.lowercase() ?: return@withContext 0
            val priv = FeedAccount.privateKeyHex(app) ?: return@withContext 0
            if (UserBlossomServers.cached().isEmpty()) UserBlossomServers.refresh(app, pub)
            val servers = BlossomServers.choose(UserBlossomServers.cached())
            var sent = 0
            fun isStillValid(): Boolean =
                wipeEpoch.get() == epoch &&
                    !FeedAccount.state.value.wiping &&
                    FeedAccount.state.value.publicKeyHex?.trim()?.equals(pub, ignoreCase = true) == true

            for (post in readAll(app)) {
                if (!isStillValid()) break
                val postAuthor = post.authorPubkey?.trim()?.lowercase()
                if (post.hasVideo && postAuthor.isNullOrEmpty()) continue
                if (!postAuthor.isNullOrEmpty() && !postAuthor.equals(pub, ignoreCase = true)) {
                    continue
                }
                val replyTo: FeedPost? = when (val r = PhotoPostLogic.replyOf(post)) {
                    PhotoPostLogic.ReplyOf.None -> null
                    is PhotoPostLogic.ReplyOf.Reply -> PhotoPostLogic.parentStub(r.ref)
                    is PhotoPostLogic.ReplyOf.ReplyIncomplete ->
                        FeedNetwork.findPostById(app, r.parentId) ?: continue
                }
                val videoEntry = post.video
                val published = if (videoEntry != null) {
                    val vFile = videoFile(app, post, videoEntry)
                    if (!vFile.isFile || vFile.length() <= 0L) continue
                    val mediaFile = PreparedMediaFile(
                        file = vFile,
                        mime = videoEntry.mime,
                        sha256 = videoEntry.sha256,
                        sizeBytes = vFile.length(),
                        durationSeconds = videoEntry.durationSeconds,
                        width = videoEntry.width,
                        height = videoEntry.height
                    )
                    val videoRes = BlossomUploader.uploadFileSuspend(app, mediaFile, servers, pub, priv)
                    if (videoRes !is UploadResult.Ok) continue
                    if (!isStillValid()) break
                    val posterUrl = videoEntry.posterName?.let { pName ->
                        val pFile = File(File(root(app), post.id), pName)
                        val pSha = videoEntry.posterSha256
                        val pMime = videoEntry.posterMime ?: "image/jpeg"
                        if (pFile.isFile && pFile.length() in 1L..MAX_POSTER_BYTES && !pSha.isNullOrBlank()) {
                            val pBytes = runCatching { pFile.readBytes() }.getOrNull()
                            if (pBytes != null) {
                                (BlossomUploader.upload(app, PreparedImage(pBytes, pMime, pSha), servers, pub, priv) as? UploadResult.Ok)?.url
                            } else null
                        } else null
                    }
                    if (!isStillValid()) break
                    val imeta = VideoPrepPolicy.buildVideoImetaTag(
                        url = videoRes.url,
                        mime = videoEntry.mime,
                        sha256 = videoEntry.sha256,
                        sizeBytes = videoEntry.sizeBytes,
                        durationSeconds = videoEntry.durationSeconds,
                        width = videoEntry.width,
                        height = videoEntry.height,
                        posterUrl = posterUrl
                    )
                    FeedNetwork.publishNote(
                        app, post.text, replyTo,
                        mediaUrls = listOf(videoRes.url),
                        imetaTags = listOf(imeta)
                    )
                } else {
                    val uploaded = ArrayList<UploadedPicture>()
                    var ok = true
                    for (e in post.files) {
                        if (!isStillValid()) { ok = false; break }
                        val bytes = try { file(app, post, e).readBytes() } catch (_: Exception) { ok = false; break }
                        when (val r = BlossomUploader.upload(app, PreparedImage(bytes, e.mime, e.sha256), servers, pub, priv)) {
                            is UploadResult.Ok -> uploaded += UploadedPicture(r.url, e.mime, e.sha256)
                            is UploadResult.Failed -> { ok = false; break }
                        }
                    }
                    if (!ok || !isStillValid()) continue
                    FeedNetwork.publishNote(
                        app, post.text, replyTo,
                        mediaUrls = uploaded.map { it.url },
                        imetaTags = PhotoPostLogic.imetaTags(uploaded)
                    )
                }
                if (published) {
                    File(root(app), post.id).deleteRecursively()
                    sent++
                }
            }
            if (wipeEpoch.get() == epoch && !FeedAccount.state.value.wiping) {
                _pending.value = readAll(app)
            } else {
                _pending.value = emptyList()
            }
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
        wipeEpoch.incrementAndGet()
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
