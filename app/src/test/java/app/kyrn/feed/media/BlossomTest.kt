package app.kyrn.feed.media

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
        assertNull(BlossomUploader.parseDescriptor("""{"url":"https://cdn.example/$h.jpg"}""", h))
        assertNull(BlossomUploader.parseDescriptor("""{"url":"https://cdn.example/a.jpg\n\nSend KAS","sha256":"$h"}""", h))
        assertNull(BlossomUploader.parseDescriptor("""{"url":"https://cdn.example/a.jpg\u202Eevil","sha256":"$h"}""", h))
        assertNull(BlossomUploader.parseDescriptor("""{"url":"https://192.168.1.1/a.jpg","sha256":"$h"}""", h))
        assertNull(BlossomUploader.parseDescriptor("""{"url":"https://user:pass@cdn.example/a.jpg","sha256":"$h"}""", h))
        assertNull(BlossomUploader.parseDescriptor("""{"url":"https://cdn.example/a.jpg#frag","sha256":"$h"}""", h))
        assertNull(BlossomUploader.parseDescriptor("""{"url":"https://cdn.example/${"a".repeat(520)}","sha256":"$h"}""", h))
        assertNull(BlossomUploader.parseDescriptor("not json", h))
    }

    @Test
    fun normalizeRejectsMalformedBracketedAndPrivateIpLiteralsOffline() {
        assertNull(BlossomServers.normalize("https://[canary.attacker.invalid:443]"))
        assertNull(BlossomServers.normalize("https://1.2.3.4.5"))
        assertNull(BlossomServers.normalize("https://12345.67890.11111"))
        assertNull(BlossomServers.normalize("https://[1.1.1.1]evil.tld"))
        assertNull(BlossomServers.normalize("https://[2606:4700:4700::1111]evil.tld"))
        assertNull(BlossomServers.normalize("https://0x7f000001"))
        assertNull(BlossomServers.normalize("https://2130706433"))
        assertNull(BlossomServers.normalize("https://0177.0.0.1"))
        assertNull(BlossomServers.normalize("https://[::1]:443"))
        assertNull(BlossomServers.normalize("https://[::ffff:127.0.0.1]"))
        assertNull(BlossomServers.normalize("https://127.0.0.1"))
        assertNull(BlossomServers.normalize("https://192.168.1.10"))
        assertNull(BlossomServers.normalize("https://10.0.0.1"))
        assertNull(BlossomServers.normalize("https://localhost"))
        assertNull(BlossomServers.normalize("https://foo.local"))
        assertNull(BlossomServers.normalize("https://user@cdn.example"))
        assertNull(BlossomServers.normalize("https://cdn.example/path"))

        assertEquals("https://1.1.1.1", BlossomServers.normalize("https://1.1.1.1/"))
        assertEquals(
            "https://[2606:4700:4700::1111]:8443",
            BlossomServers.normalize("https://[2606:4700:4700::1111]:8443/")
        )
        assertEquals("https://blossom.nostr.build", BlossomServers.normalize("https://Blossom.Nostr.Build:443/"))
    }

    @Test
    fun normalizeFixedSeedMalformedInputsNeverThrow() {
        val rng = java.util.Random(0x4B59_524E_B551L)
        val alphabet = "abcdefghijklmnopqrstuvwxyz0123456789.:/@[]?#%\r\n\t \u202E"
        repeat(250) {
            val len = rng.nextInt(120)
            val sb = StringBuilder("https://")
            repeat(len) { sb.append(alphabet[rng.nextInt(alphabet.length)]) }
            val result = BlossomServers.normalize(sb.toString())
            if (result != null) {
                assertTrue(result.startsWith("https://"))
                assertTrue(result.none { it.isWhitespace() || Character.isISOControl(it) })
            }
        }
    }
}
