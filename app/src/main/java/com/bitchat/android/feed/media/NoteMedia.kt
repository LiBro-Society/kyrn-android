package com.bitchat.android.feed.media

/** One picture of a note. */
data class NotePicture(val url: String, val alt: String? = null)

/** The (first) video of a note. [durationSeconds] comes from `imeta` when the author gave it. */
data class NoteVideo(val url: String, val durationSeconds: Int? = null, val posterUrl: String? = null)

/**
 * What a note shows besides its words: up to [NoteMediaExtractor.MAX_PICTURES] pictures, at most one
 * video, and the text with the shown URLs taken out.
 */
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

/**
 * Finds pictures and video in a note, from `imeta` tags (NIP-92) and from plain URLs in the text.
 * Pure functions: no network, no loading. Only https links count.
 */
object NoteMediaExtractor {
    const val MAX_PICTURES = 4

    private val URL_REGEX = Regex("""https?://[^\s<>"']+""", RegexOption.IGNORE_CASE)
    private val IMAGE_EXT = setOf("jpg", "jpeg", "png", "webp", "gif")
    private val VIDEO_EXT = setOf("mp4", "webm", "mov", "m4v")

    /** Characters that end a sentence rather than a link when they trail a URL in running text. */
    private const val TRAILING_PUNCTUATION = ".,;:!?)]}’”"

    fun extract(content: String, tags: List<List<String>> = emptyList()): NoteMedia {
        val pictures = LinkedHashMap<String, NotePicture>()
        var video: NoteVideo? = null

        // 1) imeta tags: the author said what each file is.
        for (tag in tags) {
            if (tag.firstOrNull() != "imeta") continue
            val fields = tag.drop(1).mapNotNull { f ->
                val i = f.indexOf(' ')
                if (i <= 0) null else f.substring(0, i) to f.substring(i + 1).trim()
            }.toMap()
            val url = fields["url"]?.takeIf { isHttpUrl(it) } ?: continue
            val mime = fields["m"]?.lowercase()
            when {
                mime?.startsWith("image/") == true || (mime == null && extensionOf(url) in IMAGE_EXT) ->
                    if (pictures.size < MAX_PICTURES) pictures.putIfAbsent(url, NotePicture(url, fields["alt"]?.takeIf { it.isNotBlank() }))
                mime?.startsWith("video/") == true || (mime == null && extensionOf(url) in VIDEO_EXT) ->
                    if (video == null) video = NoteVideo(
                        url = url,
                        durationSeconds = fields["duration"]?.toDoubleOrNull()?.takeIf { it >= 0 }?.toInt(),
                        posterUrl = (fields["image"] ?: fields["thumb"])?.takeIf { isHttpUrl(it) }
                    )
            }
        }

        // 2) plain URLs in the text.
        val shown = HashSet<String>(pictures.keys)
        video?.let { shown += it.url }
        for (m in URL_REGEX.findAll(content)) {
            val url = trimTrailing(m.value)
            if (!isHttpUrl(url)) continue
            when (extensionOf(url)) {
                in IMAGE_EXT -> if (pictures.size < MAX_PICTURES && pictures.putIfAbsent(url, NotePicture(url)) == null) shown += url
                in VIDEO_EXT -> if (video == null) {
                    video = NoteVideo(url)
                    shown += url
                } else if (url == video.url) {
                    shown += url
                }
            }
        }

        // 3) hide the shown URLs from the text.
        var text = content
        for (m in URL_REGEX.findAll(content).toList().reversed()) {
            val url = trimTrailing(m.value)
            if (url in shown) text = text.removeRange(m.range.first, m.range.first + url.length)
        }
        return NoteMedia(pictures.values.toList(), video, tidy(text))
    }

    private fun trimTrailing(url: String): String = url.trimEnd { it in TRAILING_PUNCTUATION }

    /** Pictures and video load from https only; a plain http link stays an ordinary link in the text. */
    private fun isHttpUrl(s: String): Boolean = s.startsWith("https://", ignoreCase = true)

    /** File extension of the URL path, lower case, or "" when there is none. */
    internal fun extensionOf(url: String): String {
        val noQuery = url.substringBefore('#').substringBefore('?')
        val path = noQuery.substringAfter("://").substringAfter('/', "")
        val last = path.substringAfterLast('/')
        val dot = last.lastIndexOf('.')
        return if (dot < 0) "" else last.substring(dot + 1).lowercase()
    }

    /** Collapses the gaps left by removed URLs: no leading or trailing blanks, no runs of 3+ newlines or double spaces. */
    private fun tidy(text: String): String =
        text.lines().joinToString("\n") { it.replace(Regex("[ \t]{2,}"), " ").trim() }
            .replace(Regex("\n{3,}"), "\n\n")
            .trim()
}
