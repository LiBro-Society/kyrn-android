package com.bitchat.android.feed

/** Small display helpers (pure, unit-tested). */
object FeedFormat {
    /** "now", "5m", "3h", "2d", "6w" from a post time to now (both in seconds). */
    fun age(nowSeconds: Long, createdSeconds: Long): String {
        val d = nowSeconds - createdSeconds
        return when {
            d < 45 -> "now"
            d < 3_600 -> "${(d / 60).coerceAtLeast(1)}m"
            d < 86_400 -> "${d / 3_600}h"
            d < 7 * 86_400L -> "${d / 86_400}d"
            else -> "${d / (7 * 86_400L)}w"
        }
    }
}
