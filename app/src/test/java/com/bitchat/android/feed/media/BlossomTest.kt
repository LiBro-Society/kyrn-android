package com.bitchat.android.feed.media

import androidx.exifinterface.media.ExifInterface
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BlossomTest {
    @Test
    fun usersOwnServerListWinsAndIsCleaned() {
        val chosen = BlossomServers.choose(listOf("https://My.Server/", "http://insecure.example", "https://my.server", "  "))
        assertEquals(listOf("https://my.server"), chosen)
    }

    @Test
    fun noUsableListMeansTheDefaults() {
        assertEquals(BlossomServers.DEFAULTS, BlossomServers.choose(emptyList()))
        assertEquals(BlossomServers.DEFAULTS, BlossomServers.choose(listOf("http://nope")))
        assertEquals(2, BlossomServers.DEFAULTS.size)
        assertTrue(BlossomServers.DEFAULTS.all { it.startsWith("https://") })
    }

    @Test
    fun serverTagsAreReadInOrder() {
        val tags = listOf(listOf("server", "https://a.example"), listOf("p", "x"), listOf("server", "https://b.example"))
        assertEquals(listOf("https://a.example", "https://b.example"), BlossomServers.fromServerListTags(tags))
    }

    @Test
    fun pictureIsScaledDownToTheLongestEdgeNeverUp() {
        assertEquals(2048 to 1024, ImagePlan.targetSize(4096, 2048))
        assertEquals(1024 to 2048, ImagePlan.targetSize(2048, 4096))
        assertEquals(800 to 600, ImagePlan.targetSize(800, 600))
    }

    @Test
    fun exifOrientationMapsToRotation() {
        assertEquals(0, ImagePlan.rotationDegrees(ExifInterface.ORIENTATION_NORMAL))
        assertEquals(90, ImagePlan.rotationDegrees(ExifInterface.ORIENTATION_ROTATE_90))
        assertEquals(180, ImagePlan.rotationDegrees(ExifInterface.ORIENTATION_ROTATE_180))
        assertEquals(270, ImagePlan.rotationDegrees(ExifInterface.ORIENTATION_ROTATE_270))
    }

    @Test
    fun descriptorMustBeHttpsAndMatchOurHash() {
        val h = "ab".repeat(32)
        assertEquals("https://cdn.example/$h.jpg", BlossomUploader.parseDescriptor("""{"url":"https://cdn.example/$h.jpg","sha256":"$h"}""", h))
        assertNull(BlossomUploader.parseDescriptor("""{"url":"http://cdn.example/a.jpg","sha256":"$h"}""", h))
        assertNull(BlossomUploader.parseDescriptor("""{"url":"https://cdn.example/a.jpg","sha256":"${"cd".repeat(32)}"}""", h))
        assertNull(BlossomUploader.parseDescriptor("not json", h))
    }
}
