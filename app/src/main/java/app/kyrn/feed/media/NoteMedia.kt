package app.kyrn.feed.media

data class NotePicture(val url: String, val alt: String? = null)

data class NoteVideo(val url: String, val durationSeconds: Int? = null, val posterUrl: String? = null)

data class NoteMedia(
    val pictures: List<NotePicture>,
    val video: NoteVideo?,
    val text: String
) {
    val hasMedia: Boolean get() = pictures.isNotEmpty() || video != null

    companion object {
        val NONE = NoteMedia(emptyList(), null, "")
    }
}

object NoteMediaExtractor {
    const val MAX_PICTURES = 4

    private val URL_REGEX = Regex("""https?://[^\s<>"']+""", RegexOption.IGNORE_CASE)
    private val IMAGE_EXT = setOf("jpg", "jpeg", "png", "webp", "gif")
    private val VIDEO_EXT = setOf("mp4", "webm", "mov", "m4v", "m3u8")
    private val HLS_MIME = setOf("application/x-mpegurl", "application/vnd.apple.mpegurl")
    private const val BSKY_CDN_HOST = "cdn.bsky.app"
    private val BSKY_FEED_IMAGE_PATHS = listOf("img/feed_fullsize/", "img/feed_thumbnail/")

    private const val TRAILING_PUNCTUATION = ".,;:!?)]}’”"

    fun extract(content: String, tags: List<List<String>> = emptyList()): NoteMedia {
        val pictures = LinkedHashMap<String, NotePicture>()
        var video: NoteVideo? = null

        for (tag in tags) {
            if (tag.firstOrNull() != "imeta") continue
            val fields = tag.drop(1).mapNotNull { f ->
                val i = f.indexOf(' ')
                if (i <= 0) null else f.substring(0, i) to f.substring(i + 1).trim()
            }.toMap()
            val url = fields["url"]?.takeIf { isHttpUrl(it) } ?: continue
            val mime = fields["m"]?.lowercase()
            when {
                mime?.startsWith("image/") == true || (mime == null && isImageUrl(url)) ->
                    if (pictures.size < MAX_PICTURES) pictures.putIfAbsent(url, NotePicture(url, fields["alt"]?.takeIf { it.isNotBlank() }))
                mime?.startsWith("video/") == true || mime in HLS_MIME || (mime == null && extensionOf(url) in VIDEO_EXT) ->
                    if (video == null) video = NoteVideo(
                        url = url,
                        durationSeconds = fields["duration"]?.toDoubleOrNull()?.takeIf { it >= 0 }?.toInt(),
                        posterUrl = (fields["image"] ?: fields["thumb"])?.takeIf { isHttpUrl(it) }
                    )
            }
        }

        val shown = HashSet<String>(pictures.keys)
        video?.let { shown += it.url }
        for (m in URL_REGEX.findAll(content)) {
            val url = trimTrailing(m.value)
            if (!isHttpUrl(url)) continue
            when {
                isImageUrl(url) -> if (pictures.size < MAX_PICTURES && pictures.putIfAbsent(url, NotePicture(url)) == null) shown += url
                extensionOf(url) in VIDEO_EXT -> if (video == null) {
                    video = NoteVideo(url)
                    shown += url
                } else if (url == video.url) {
                    shown += url
                }
            }
        }

        if (video == null) {
            var matchedYouTubeUrl: String? = null
            for (m in URL_REGEX.findAll(content)) {
                val url = trimTrailing(m.value)
                val ytRef = YouTubeUrlParser.parse(url) ?: continue
                if (matchedYouTubeUrl == null) {
                    val ytThumbKey = pictures.keys.firstOrNull { YouTubeUrlParser.isYouTubeThumbnailUrl(it) }
                    if (ytThumbKey != null) {
                        pictures.remove(ytThumbKey)
                    }
                    video = NoteVideo(
                        url = ytRef.canonicalWatchUrl,
                        durationSeconds = null,
                        posterUrl = ytThumbKey
                    )
                    matchedYouTubeUrl = url
                    shown += url
                } else if (url == matchedYouTubeUrl || ytRef.canonicalWatchUrl == video?.url) {
                    shown += url
                }
            }
        }

        var text = content
        for (m in URL_REGEX.findAll(content).toList().reversed()) {
            val url = trimTrailing(m.value)
            if (url in shown) text = text.removeRange(m.range.first, m.range.first + url.length)
        }
        return NoteMedia(pictures.values.toList(), video, tidy(text))
    }

    private fun trimTrailing(url: String): String = url.trimEnd { it in TRAILING_PUNCTUATION }

    private fun isHttpUrl(s: String): Boolean = s.startsWith("https://", ignoreCase = true)

    internal fun isImageUrl(url: String): Boolean {
        if (extensionOf(url) in IMAGE_EXT) return true
        val noFragment = url.substringBefore('#')
        val noQuery = noFragment.substringBefore('?')
        val last = noQuery.substringAfter("://").substringAfter('/', "").substringAfterLast('/')
        val at = last.lastIndexOf('@')
        if (at > 0 && last.substring(at + 1).lowercase() in IMAGE_EXT) return true
        val hostAndPath = noQuery.substringAfter("://")
        val host = hostAndPath.substringBefore('/').substringBefore(':').lowercase()
        val path = hostAndPath.substringAfter('/', "")
        if (host == BSKY_CDN_HOST && BSKY_FEED_IMAGE_PATHS.any { path.startsWith(it) } && last.isNotEmpty()) return true
        val query = noFragment.substringAfter('?', "")
        return query.split('&').any { p ->
            val eq = p.indexOf('=')
            eq > 0 && p.substring(0, eq).equals("format", ignoreCase = true) &&
                p.substring(eq + 1).lowercase() in IMAGE_EXT
        }
    }

    internal fun extensionOf(url: String): String {
        val noQuery = url.substringBefore('#').substringBefore('?')
        val path = noQuery.substringAfter("://").substringAfter('/', "")
        val last = path.substringAfterLast('/')
        val dot = last.lastIndexOf('.')
        return if (dot < 0) "" else last.substring(dot + 1).lowercase()
    }

    private fun tidy(text: String): String =
        text.lines().joinToString("\n") { it.replace(Regex("[ \t]{2,}"), " ").trim() }
            .replace(Regex("\n{3,}"), "\n\n")
            .trim()
}
