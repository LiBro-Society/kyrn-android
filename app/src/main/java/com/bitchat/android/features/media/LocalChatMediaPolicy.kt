package com.bitchat.android.features.media

import android.content.Context
import java.io.File

/**
 * Restricts local chat photo rendering and retries to app-owned chat image folders,
 * preventing path traversal (`..`), arbitrary `cacheDir` reads, or external storage reads.
 */
object LocalChatMediaPolicy {
    /**
     * Resolves [path] to its canonical [File] when it is an existing regular file inside an allowed
     * app chat image directory (`<filesDir>/images/incoming/`, `<filesDir>/images/outgoing/`, or
     * `<cacheDir>/images/incoming/`). Returns `null` otherwise.
     */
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

    /** True only for existing regular files strictly inside `<filesDir>/images/outgoing/`. */
    fun isAllowedOutgoingImagePath(context: Context, path: String?): Boolean {
        val raw = path?.trim().orEmpty()
        if (raw.isEmpty()) return false
        return try {
            val outgoingRoot = File(context.filesDir.canonicalFile, "images/outgoing").canonicalFile
            val candidate = File(raw).canonicalFile
            if (!candidate.exists() || !candidate.isFile) return false
            val prefix = outgoingRoot.path.trimEnd(File.separatorChar) + File.separator
            candidate.path.startsWith(prefix)
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Pure canonical boundary check. Allows existing regular files strictly inside:
     * - `<filesDir>/images/incoming/`
     * - `<filesDir>/images/outgoing/`
     * - `<cacheDir>/images/incoming/` (when [cacheDirCanonical] is provided, matching [FileUtils.saveIncomingFile])
     */
    fun isAllowedPath(
        filesDirCanonical: File,
        candidateCanonical: File,
        cacheDirCanonical: File? = null
    ): Boolean {
        if (!candidateCanonical.exists() || !candidateCanonical.isFile) return false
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
