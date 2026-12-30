package app.kyrn.feed.media

import app.kyrn.net.RouteMode
import java.util.Locale

data class YouTubeVideoRef(
    val videoId: String,
    val isShort: Boolean,
    val canonicalWatchUrl: String,
    val thumbnailUrl: String,
    val embedUrl: String
)

object YouTubeUrlParser {
    const val MAX_URL_LENGTH = 2048

    private val VIDEO_ID_REGEX = Regex("^[A-Za-z0-9_-]{11}$")
    private val IPV4_LITERAL_REGEX = Regex("^\\d{1,3}(\\.\\d{1,3}){3}$")
    private val HOST_LABEL_REGEX = Regex("^[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?$")

    private val WATCH_HOSTS = setOf(
        "youtube.com",
        "www.youtube.com",
        "m.youtube.com"
    )
    private val SHORT_HOSTS = setOf(
        "youtu.be",
        "www.youtu.be"
    )
    private val NOCOOKIE_HOSTS = setOf(
        "youtube-nocookie.com",
        "www.youtube-nocookie.com"
    )
    private val THUMBNAIL_HOSTS = setOf(
        "i.ytimg.com",
        "img.youtube.com"
    )

    internal fun isValidVideoId(videoId: String): Boolean = VIDEO_ID_REGEX.matches(videoId)

    internal fun hasForbiddenChars(raw: String): Boolean {
        for (ch in raw) {
            if (ch.isISOControl() || ch.isWhitespace() || ch == '\\') return true
            if (Character.getType(ch) == Character.FORMAT.toInt()) return true
        }
        return false
    }

    internal data class ParsedHttpsUrl(
        val host: String,
        val path: String,
        val query: String?,
        val fragment: String?
    )

    internal fun parseStrictHttpsUrl(rawUrl: String, maxLength: Int): ParsedHttpsUrl? {
        if (rawUrl.isEmpty() || rawUrl.length > maxLength) return null
        if (hasForbiddenChars(rawUrl)) return null
        if (!rawUrl.startsWith("https://", ignoreCase = true)) return null

        val rest = rawUrl.substring(8)
        if (rest.isEmpty()) return null

        val authorityEnd = rest.indexOfAny(charArrayOf('/', '?', '#')).let { if (it < 0) rest.length else it }
        val authority = rest.substring(0, authorityEnd)
        if (authority.isEmpty()) return null
        if ('@' in authority || ':' in authority || '[' in authority || ']' in authority) return null

        val host = authority.lowercase(Locale.ROOT)
        if (!isValidHostname(host)) return null

        val afterAuthority = rest.substring(authorityEnd)
        val fragIdx = afterAuthority.indexOf('#')
        val withoutFrag = if (fragIdx >= 0) afterAuthority.substring(0, fragIdx) else afterAuthority
        val fragment = if (fragIdx >= 0) afterAuthority.substring(fragIdx + 1) else null

        val queryIdx = withoutFrag.indexOf('?')
        val path = if (queryIdx >= 0) withoutFrag.substring(0, queryIdx) else withoutFrag
        val query = if (queryIdx >= 0) withoutFrag.substring(queryIdx + 1) else null

        if (path.contains("..")) return null
        val lowerPath = path.lowercase(Locale.ROOT)
        if (lowerPath.contains("%2e") || lowerPath.contains("%2f") || lowerPath.contains("%5c")) return null

        return ParsedHttpsUrl(host = host, path = path, query = query, fragment = fragment)
    }

    internal fun isValidHostname(host: String): Boolean {
        if (host.isEmpty() || host.length > 253) return false
        if (IPV4_LITERAL_REGEX.matches(host)) return false
        val labels = host.split('.')
        if (labels.size < 2) return false
        return labels.all { HOST_LABEL_REGEX.matches(it) }
    }

    fun parse(rawUrl: String): YouTubeVideoRef? {
        val parsed = parseStrictHttpsUrl(rawUrl, MAX_URL_LENGTH) ?: return null
        val path = parsed.path

        val match: Pair<String, Boolean>? = when (parsed.host) {
            in WATCH_HOSTS -> parseWatchHost(path, parsed.query)
            in SHORT_HOSTS -> parseSingleSegmentId(path)?.let { it to false }
            in NOCOOKIE_HOSTS -> parsePrefixedId(path, "embed")?.let { it to false }
            else -> null
        }

        val (videoId, isShort) = match ?: return null
        if (!isValidVideoId(videoId)) return null

        val canonicalWatchUrl = if (isShort) {
            "https://www.youtube.com/shorts/$videoId"
        } else {
            "https://www.youtube.com/watch?v=$videoId"
        }
        return YouTubeVideoRef(
            videoId = videoId,
            isShort = isShort,
            canonicalWatchUrl = canonicalWatchUrl,
            thumbnailUrl = "https://i.ytimg.com/vi/$videoId/hqdefault.jpg",
            embedUrl = "https://www.youtube-nocookie.com/embed/$videoId?rel=0&modestbranding=1&playsinline=1"
        )
    }

    fun isYouTubeThumbnailUrl(rawUrl: String): Boolean {
        val parsed = parseStrictHttpsUrl(rawUrl, MAX_URL_LENGTH) ?: return false
        return parsed.host in THUMBNAIL_HOSTS && parsed.path.startsWith("/vi/")
    }

    private fun parseWatchHost(path: String, query: String?): Pair<String, Boolean>? {
        if (path == "/watch") {
            val v = extractUniqueQueryParam(query ?: return null, "v") ?: return null
            return v to false
        }
        parsePrefixedId(path, "shorts")?.let { return it to true }
        parsePrefixedId(path, "embed")?.let { return it to false }
        parsePrefixedId(path, "live")?.let { return it to false }
        return null
    }

    private fun parseSingleSegmentId(path: String): String? {
        if (!path.startsWith('/')) return null
        val trimmed = if (path.endsWith('/') && path.length > 1) path.dropLast(1) else path
        val segment = trimmed.removePrefix("/")
        if (segment.isEmpty() || '/' in segment) return null
        return segment.takeIf(::isValidVideoId)
    }

    private fun parsePrefixedId(path: String, prefix: String): String? {
        val expected = "/$prefix/"
        if (!path.startsWith(expected)) return null
        val rest = path.removePrefix(expected)
        val segment = if (rest.endsWith('/') && rest.length > 1) rest.dropLast(1) else rest
        if (segment.isEmpty() || '/' in segment) return null
        return segment.takeIf(::isValidVideoId)
    }

    private fun extractUniqueQueryParam(query: String, key: String): String? {
        var found: String? = null
        for (part in query.split('&')) {
            if (part.isEmpty()) continue
            val eq = part.indexOf('=')
            if (eq <= 0) continue
            val k = part.substring(0, eq)
            if (k == key) {
                if (found != null) return null
                found = part.substring(eq + 1)
            }
        }
        return found?.takeIf(::isValidVideoId)
    }
}

object YouTubeEmbedPolicy {
    const val BASE_URL = "https://kyrn.app/"
    private const val MAX_RESOURCE_URL_LENGTH = 4096

    private val ALLOWED_SUBRESOURCE_EXACT_HOSTS = setOf(
        "www.youtube-nocookie.com",
        "www.youtube.com",
        "i.ytimg.com",
        "s.ytimg.com",
        "yt3.ggpht.com",
        "yt3.googleusercontent.com",
        "fonts.gstatic.com",
        "www.gstatic.com",
        "ssl.gstatic.com",
        "apis.google.com",
        "jnn-pa.googleapis.com",
        "youtubei.googleapis.com"
    )

    private val ALLOWED_HTTP_METHODS = setOf("GET", "POST", "OPTIONS", "HEAD")

    private const val GOOGLE_SCRIPT_HOST = "www.google.com"
    private const val GOOGLE_SCRIPT_PATH_PREFIX = "/js/"

    private val YOUTUBE_PATH_RESTRICTED_HOSTS = setOf(
        "www.youtube-nocookie.com",
        "www.youtube.com"
    )

    private val BLOCKED_YOUTUBE_PATH_PREFIXES = listOf(
        "/redirect",
        "/attribution_link",
        "/ptracking",
        "/api/stats",
        "/log_event",
        "/generate_204",
        "/error_204",
        "/csi_204",
        "/pagead",
        "/pcs",
        "/youtubei/v1/log_event",
        "/youtubei/v1/att",
        "/youtubei/v1/feedback"
    )

    private val ALLOWED_SUBRESOURCE_SUFFIXES = listOf(
        ".googlevideo.com",
        ".ytimg.com",
        ".ggpht.com"
    )

    fun shouldAllowWebView(torMode: RouteMode, statusMode: RouteMode = torMode): Boolean =
        torMode == RouteMode.DIRECT && statusMode == RouteMode.DIRECT

    fun isAllowedHttpMethod(method: String?): Boolean =
        method != null && method.uppercase(Locale.ROOT) in ALLOWED_HTTP_METHODS

    fun isAllowedEmbedUrl(rawUrl: String, expectedVideoId: String? = null): Boolean {
        val parsed = YouTubeUrlParser.parseStrictHttpsUrl(rawUrl, MAX_RESOURCE_URL_LENGTH) ?: return false
        if (parsed.host != "www.youtube-nocookie.com") return false
        val path = parsed.path
        if (!path.startsWith("/embed/")) return false
        val rest = path.removePrefix("/embed/")
        val id = if (rest.endsWith('/') && rest.length > 1) rest.dropLast(1) else rest
        if (id.isEmpty() || '/' in id) return false
        if (!YouTubeUrlParser.isValidVideoId(id)) return false
        if (expectedVideoId != null && id != expectedVideoId) return false
        return true
    }

    fun isAllowedSubframeNavigation(rawUrl: String, expectedVideoId: String? = null): Boolean =
        isAllowedEmbedUrl(rawUrl, expectedVideoId)

    fun isAllowedResourceUrl(
        rawUrl: String,
        isForMainFrame: Boolean,
        expectedVideoId: String? = null
    ): Boolean {
        val parsed = YouTubeUrlParser.parseStrictHttpsUrl(rawUrl, MAX_RESOURCE_URL_LENGTH) ?: return false
        if (isForMainFrame) {
            return isAllowedEmbedUrl(rawUrl, expectedVideoId)
        }
        val host = parsed.host
        if (host in YOUTUBE_PATH_RESTRICTED_HOSTS) {
            val lowerPath = parsed.path.lowercase(Locale.ROOT)
            if ('%' in lowerPath || "//" in lowerPath || "/./" in lowerPath || lowerPath.endsWith("/.")) {
                return false
            }
            if (BLOCKED_YOUTUBE_PATH_PREFIXES.any { lowerPath == it || lowerPath.startsWith("$it/") }) {
                return false
            }
            return true
        }
        if (host == GOOGLE_SCRIPT_HOST) {
            val lowerPath = parsed.path.lowercase(Locale.ROOT)
            if ('%' in lowerPath || "//" in lowerPath || "/./" in lowerPath || lowerPath.endsWith("/.")) {
                return false
            }
            return lowerPath.startsWith(GOOGLE_SCRIPT_PATH_PREFIX)
        }
        if (host in ALLOWED_SUBRESOURCE_EXACT_HOSTS) return true
        return ALLOWED_SUBRESOURCE_SUFFIXES.any { suffix ->
            host.endsWith(suffix) && host.length > suffix.length
        }
    }
}
