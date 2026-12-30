package app.kyrn.feed.media

import android.content.Context
import android.net.Uri
import java.io.File
import java.util.concurrent.ConcurrentHashMap

internal object LocalPictureUris {
    private val pickedThisRun: MutableSet<String> = ConcurrentHashMap.newKeySet()

    fun rememberPicked(uris: List<Uri>) {
        for (uri in uris) pickedThisRun.add(uri.toString())
    }

    fun clear() {
        pickedThisRun.clear()
    }

    fun isLocalScheme(url: String): Boolean =
        url.startsWith("content:", ignoreCase = true) || url.startsWith("file:", ignoreCase = true)

    fun isAllowed(context: Context, url: String): Boolean {
        val uri = runCatching { Uri.parse(url) }.getOrNull() ?: return false
        return when (uri.scheme?.lowercase()) {
            "content" -> isAllowedContent(context, uri, url)
            "file" -> isAllowedFile(context, uri)
            else -> false
        }
    }

    private fun isAllowedContent(context: Context, uri: Uri, url: String): Boolean {
        val authority = uri.authority ?: return false
        if (authority == "media" && uri.path?.let { it.startsWith("/picker") && !it.contains("..") } == true) return true
        return url in pickedThisRun
    }

    private fun isAllowedFile(context: Context, uri: Uri): Boolean {
        if (!uri.authority.isNullOrEmpty()) return false
        val path = uri.path?.takeIf { it.isNotEmpty() } ?: return false
        val file = runCatching { File(path).canonicalFile }.getOrNull() ?: return false
        return mediaFolders(context).any { folder -> file.path.startsWith(folder.path + File.separator) }
    }

    private fun mediaFolders(context: Context): List<File> = listOf(
        File(context.cacheDir, "video_thumbs"),
        File(context.cacheDir, "video_prep/thumbs"),
        File(context.filesDir, "photo_posts"),
        File(context.filesDir, "images/incoming"),
        File(context.filesDir, "images/outgoing"),
        File(context.cacheDir, "images/incoming"),
    ).mapNotNull { runCatching { it.canonicalFile }.getOrNull() }
}
