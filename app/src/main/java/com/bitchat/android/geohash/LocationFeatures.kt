package com.bitchat.android.geohash

/**
 * Gates legacy geohash-based location channels, presence heartbeats, and location notes
 * while the app focuses on global Nostr + offline multi-hop mesh without requiring GPS/location.
 */
object LocationFeatures {
    const val ENABLED: Boolean = false
}
