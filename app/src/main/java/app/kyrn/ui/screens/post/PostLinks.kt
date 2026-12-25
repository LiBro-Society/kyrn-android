package app.kyrn.ui.screens.post

import android.content.Intent
import android.net.Uri

internal object PostLinks {
    data class Link(val start: Int, val end: Int, val url: String)

    private val URL_TOKEN = Regex("https?://[^\\s<>\"'\\)\\]\\p{Cf}]+")

    fun find(text: String): List<Link> = URL_TOKEN.findAll(text).mapNotNull { match ->
        val trimmed = match.value.trimEnd('.', ',', '!', '?', ';', ':')
        if (trimmed.substringAfter("://").isEmpty()) return@mapNotNull null
        Link(match.range.first, match.range.first + trimmed.length, trimmed)
    }.toList()

    fun openable(url: String): Uri? {
        val uri = runCatching { Uri.parse(url) }.getOrNull() ?: return null
        val scheme = uri.scheme?.lowercase() ?: return null
        if (scheme != "http" && scheme != "https") return null
        if (uri.host.isNullOrEmpty()) return null
        return uri
    }

    fun browserIntent(url: String): Intent? = openable(url)?.let { uri ->
        Intent(Intent.ACTION_VIEW, uri).addCategory(Intent.CATEGORY_BROWSABLE)
    }
}
