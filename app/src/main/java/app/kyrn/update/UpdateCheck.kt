package app.kyrn.update

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.net.URI

data class AppVersion(
    val major: Int,
    val minor: Int,
    val patch: Int
) : Comparable<AppVersion> {
    init {
        require(major >= 0 && minor >= 0 && patch >= 0) { "Version parts must be non-negative" }
    }

    val displayTag: String get() = "v$major.$minor.$patch"

    override fun compareTo(other: AppVersion): Int {
        if (major != other.major) return major.compareTo(other.major)
        if (minor != other.minor) return minor.compareTo(other.minor)
        return patch.compareTo(other.patch)
    }
}

data class LatestRelease(
    val version: AppVersion,
    val htmlUrl: String,
    val isSecurityImportant: Boolean
)

data class UpdateBannerModel(
    val version: AppVersion,
    val htmlUrl: String,
    val isSecurityImportant: Boolean,
    val title: String,
    val subtitle: String?
)

object UpdateCheck {
    const val LATEST_RELEASE_URL: String =
        "https://api.github.com/repos/LiBro-Society/kyrn-android/releases/latest"

    const val CHECK_INTERVAL_MS: Long = 24L * 60L * 60L * 1000L
    const val SECURITY_IMPORTANT_LINE: String = "security: important"
    const val SECURITY_UPDATE_TITLE: String = "Important security update"
    const val MAX_RESPONSE_BYTES: Int = 256 * 1024

    private const val ALLOWED_RELEASE_PATH_PREFIX: String =
        "/LiBro-Society/kyrn-android/releases/tag/"
    private const val ALLOWED_URL_PREFIX: String =
        "https://github.com$ALLOWED_RELEASE_PATH_PREFIX"
    private val VERSION_REGEX =
        Regex("^[vV]?(0|[1-9][0-9]*)\\.(0|[1-9][0-9]*)\\.(0|[1-9][0-9]*)$")

    fun parseVersion(raw: String?): AppVersion? {
        val trimmed = raw?.trim() ?: return null
        val match = VERSION_REGEX.matchEntire(trimmed) ?: return null
        val major = match.groupValues[1].toIntOrNull() ?: return null
        val minor = match.groupValues[2].toIntOrNull() ?: return null
        val patch = match.groupValues[3].toIntOrNull() ?: return null
        return AppVersion(major, minor, patch)
    }

    fun compareVersions(candidate: String?, current: String?): Int? {
        val cand = parseVersion(candidate) ?: return null
        val curr = parseVersion(current) ?: return null
        return cand.compareTo(curr)
    }

    fun isNewerVersion(candidate: String?, current: String?): Boolean {
        val cmp = compareVersions(candidate, current) ?: return false
        return cmp > 0
    }

    fun isAllowedReleaseUrl(rawUrl: String?): Boolean {
        val trimmed = rawUrl?.trim() ?: return false
        if (!trimmed.startsWith(ALLOWED_URL_PREFIX)) return false
        if (trimmed.length <= ALLOWED_URL_PREFIX.length) return false
        if (trimmed.any { it.isWhitespace() || it.isISOControl() }) return false
        val lower = trimmed.lowercase()
        if (lower.contains("..") || lower.contains("%2e") || lower.contains("%2f") || trimmed.contains('\\')) {
            return false
        }
        val uri = try {
            URI(trimmed)
        } catch (_: Exception) {
            return false
        }
        if (!uri.scheme.equals("https", ignoreCase = true)) return false
        if (!uri.host.equals("github.com", ignoreCase = true)) return false
        if (uri.port != -1) return false
        if (uri.rawUserInfo != null) return false
        if (uri.rawQuery != null || uri.rawFragment != null) return false
        val path = uri.rawPath ?: return false
        if (!path.startsWith(ALLOWED_RELEASE_PATH_PREFIX)) return false
        val tag = path.removePrefix(ALLOWED_RELEASE_PATH_PREFIX)
        return parseVersion(tag) != null
    }

    fun hasImportantSecurityLine(body: String?): Boolean {
        if (body.isNullOrEmpty()) return false
        return body.lineSequence().any { line ->
            line.trim().equals(SECURITY_IMPORTANT_LINE, ignoreCase = true)
        }
    }

    fun parseReleaseJson(rawJson: String?): LatestRelease? {
        if (rawJson.isNullOrBlank()) return null
        val obj = try {
            val element = JsonParser.parseString(rawJson)
            if (element.isJsonObject) element.asJsonObject else return null
        } catch (_: Exception) {
            return null
        }

        val draft = optionalBooleanField(obj, "draft") ?: return null
        if (draft) return null

        val prerelease = optionalBooleanField(obj, "prerelease") ?: return null
        if (prerelease) return null

        val tagRaw = strictStringField(obj, "tag_name") ?: return null
        val version = parseVersion(tagRaw) ?: return null

        val htmlUrl = strictStringField(obj, "html_url")?.trim() ?: return null
        if (!isAllowedReleaseUrl(htmlUrl)) return null
        val urlVersion = parseVersion(htmlUrl.substringAfterLast('/')) ?: return null
        if (urlVersion != version) return null

        val body = optionalStringField(obj, "body") ?: return null
        return LatestRelease(
            version = version,
            htmlUrl = htmlUrl,
            isSecurityImportant = hasImportantSecurityLine(body)
        )
    }

    fun shouldCheck(
        enabled: Boolean,
        lastCheckedAtMs: Long,
        nowMs: Long,
        intervalMs: Long = CHECK_INTERVAL_MS
    ): Boolean {
        if (!enabled) return false
        if (lastCheckedAtMs <= 0L) return true
        val elapsed = nowMs - lastCheckedAtMs
        if (elapsed < 0L) return true
        return elapsed >= intervalMs
    }

    fun isVersionDismissed(candidate: AppVersion, dismissedVersion: String?): Boolean {
        val dismissed = parseVersion(dismissedVersion) ?: return false
        return candidate <= dismissed
    }

    fun updateAvailableText(version: AppVersion): String =
        "Update available: Kyrn ${version.displayTag}"

    fun bannerFor(
        release: LatestRelease?,
        currentVersionName: String,
        dismissedVersion: String?
    ): UpdateBannerModel? {
        if (release == null) return null
        val current = parseVersion(currentVersionName) ?: return null
        if (release.version <= current) return null
        if (!isAllowedReleaseUrl(release.htmlUrl)) return null
        if (isVersionDismissed(release.version, dismissedVersion)) return null

        val versionLine = updateAvailableText(release.version)
        return if (release.isSecurityImportant) {
            UpdateBannerModel(
                version = release.version,
                htmlUrl = release.htmlUrl,
                isSecurityImportant = true,
                title = SECURITY_UPDATE_TITLE,
                subtitle = versionLine
            )
        } else {
            UpdateBannerModel(
                version = release.version,
                htmlUrl = release.htmlUrl,
                isSecurityImportant = false,
                title = versionLine,
                subtitle = null
            )
        }
    }

    private fun strictStringField(obj: JsonObject, key: String): String? {
        val elem = obj.get(key) ?: return null
        if (!elem.isJsonPrimitive) return null
        val prim = elem.asJsonPrimitive
        if (!prim.isString) return null
        return prim.asString
    }

    private fun optionalStringField(obj: JsonObject, key: String): String? {
        val elem = obj.get(key)
        if (elem == null || elem.isJsonNull) return ""
        if (!elem.isJsonPrimitive) return null
        val prim = elem.asJsonPrimitive
        if (!prim.isString) return null
        return prim.asString
    }

    private fun optionalBooleanField(obj: JsonObject, key: String): Boolean? {
        val elem = obj.get(key)
        if (elem == null || elem.isJsonNull) return false
        if (!elem.isJsonPrimitive) return null
        val prim = elem.asJsonPrimitive
        if (!prim.isBoolean) return null
        return prim.asBoolean
    }
}
