package app.kyrn.net

interface ArtiEngine {
    fun version(): String
    fun start(dataDir: String): Int
    fun stop(): Int
    fun isReady(): Boolean
}

object KyrnArtiBridge : ArtiEngine {
    @Volatile
    private var loaded: Boolean = false
    @Volatile
    private var loadFailed: Boolean = false

    private fun ensureLoaded(): Boolean {
        if (loaded) return true
        if (loadFailed) return false
        synchronized(this) {
            if (loaded) return true
            if (loadFailed) return false
            return try {
                System.loadLibrary("kyrn_arti")
                loaded = true
                true
            } catch (_: UnsatisfiedLinkError) {
                loadFailed = true
                false
            }
        }
    }

    override fun version(): String =
        if (ensureLoaded()) runCatching { nativeVersion() ?: "unavailable" }.getOrDefault("unavailable") else "unavailable"

    override fun start(dataDir: String): Int =
        if (ensureLoaded()) runCatching { nativeStart(dataDir) }.getOrDefault(-10) else -11

    override fun stop(): Int =
        if (ensureLoaded()) runCatching { nativeStop() }.getOrDefault(-10) else 0

    override fun isReady(): Boolean =
        loaded && runCatching { nativeIsReady() }.getOrDefault(false)

    private external fun nativeVersion(): String?
    private external fun nativeStart(dataDir: String): Int
    private external fun nativeStop(): Int
    private external fun nativeIsReady(): Boolean
}
