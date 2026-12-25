package app.kyrn.nostr

object RelayUrlRule {
    const val MAX_URL_LENGTH = 200

    private val HOST_CHARS = Regex("^[a-z0-9.-]+(:[0-9]{1,5})?(/[a-z0-9._~/-]*)?$")

    private val BLOCKED_HOST_SUFFIXES = listOf(
        ".local", ".localhost", ".onion", ".internal", ".lan", ".home.arpa", ".localdomain"
    )

    fun normalize(raw: String?): String? {
        val trimmed = raw?.trim() ?: return null
        if (trimmed.isEmpty() || trimmed.length > MAX_URL_LENGTH) return null
        val lower = trimmed.lowercase()
        if (!lower.startsWith("wss://")) return null
        val rest = lower.removePrefix("wss://").trimEnd('/')
        if (rest.isEmpty() || rest.startsWith(".") || rest.startsWith("-")) return null
        if (!HOST_CHARS.matches(rest)) return null
        val hostPort = rest.substringBefore('/')
        val host = hostPort.substringBefore(':')
        if (host.isEmpty() || !host.contains('.') || host.endsWith(".") || host.contains("..")) return null
        val labels = host.split('.')
        if (labels.any { it.isEmpty() || it.length > 63 || it.startsWith("-") || it.endsWith("-") }) return null
        if (!labels.last()[0].isLetter()) return null
        if (host == "localhost" || BLOCKED_HOST_SUFFIXES.any { host.endsWith(it) }) return null
        if (hostPort.contains(':')) {
            val port = hostPort.substringAfter(':').toIntOrNull() ?: return null
            if (port !in 1..65535) return null
        }
        val path = rest.substringAfter('/', "")
        if (path.contains("..") || rest.contains("//")) return null
        return "wss://$rest"
    }
}
