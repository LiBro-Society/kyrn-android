package app.kyrn.features.media

import android.content.Context
import java.io.File

object LocalChatMediaPolicy {
    fun resolveAllowedLocalImageFile(context: Context, path: String?): File? {
        val raw = path?.trim().orEmpty()
        if (raw.isEmpty()) return null
        val lower = raw.lowercase()
        if (lower.startsWith("http://") ||
            lower.startsWith("https://") ||
            lower.startsWith("content://") ||
            lower.startsWith("file://")
        ) {
            return null
        }
        return try {
            val filesDirCanonical = context.filesDir.canonicalFile
            val cacheDirCanonical = context.cacheDir.canonicalFile
            val candidateCanonical = File(raw).canonicalFile
            if (isAllowedPath(filesDirCanonical, candidateCanonical, cacheDirCanonical)) {
                candidateCanonical
            } else {
                null
            }
        } catch (_: Exception) {
            null
        }
    }

    fun isAllowedLocalImagePath(context: Context, path: String?): Boolean =
        resolveAllowedLocalImageFile(context, path) != null

    private val ALLOWED_IMAGE_EXTENSIONS = setOf("jpg", "jpeg", "png", "webp", "gif", "bmp")

    private fun hasAllowedImageExtension(file: File): Boolean {
        val ext = file.name.substringAfterLast('.', missingDelimiterValue = "").lowercase()
        return ext in ALLOWED_IMAGE_EXTENSIONS
    }

    fun isAllowedOutgoingMediaPath(context: Context, path: String?): Boolean {
        val raw = path?.trim().orEmpty()
        if (raw.isEmpty()) return false
        return try {
            val filesDir = context.filesDir.canonicalFile
            val candidate = File(raw).canonicalFile
            if (!candidate.exists() || !candidate.isFile) return false
            val allowedRoots = listOf(
                File(filesDir, "images/outgoing"),
                File(filesDir, "files/outgoing"),
                File(filesDir, "voicenotes")
            )
            allowedRoots.any { root ->
                val prefix = root.path.trimEnd(File.separatorChar) + File.separator
                candidate.path.startsWith(prefix)
            }
        } catch (_: Exception) {
            false
        }
    }

    fun isAllowedOutgoingImagePath(context: Context, path: String?): Boolean {
        val raw = path?.trim().orEmpty()
        if (raw.isEmpty()) return false
        return try {
            val outgoingRoot = File(context.filesDir.canonicalFile, "images/outgoing").canonicalFile
            val candidate = File(raw).canonicalFile
            if (!candidate.exists() || !candidate.isFile || !hasAllowedImageExtension(candidate)) return false
            val prefix = outgoingRoot.path.trimEnd(File.separatorChar) + File.separator
            candidate.path.startsWith(prefix)
        } catch (_: Exception) {
            false
        }
    }

    fun isAllowedPath(
        filesDirCanonical: File,
        candidateCanonical: File,
        cacheDirCanonical: File? = null
    ): Boolean {
        if (!candidateCanonical.exists() || !candidateCanonical.isFile) return false
        if (!hasAllowedImageExtension(candidateCanonical)) return false
        val candidatePath = candidateCanonical.path
        val allowedRoots = buildList {
            add(File(filesDirCanonical, "images/incoming"))
            add(File(filesDirCanonical, "images/outgoing"))
            if (cacheDirCanonical != null) {
                add(File(cacheDirCanonical, "images/incoming"))
            }
        }
        return allowedRoots.any { root ->
            val prefix = root.path.trimEnd(File.separatorChar) + File.separator
            candidatePath.startsWith(prefix)
        }
    }
}
