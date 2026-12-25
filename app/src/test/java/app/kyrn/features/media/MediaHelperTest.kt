package app.kyrn.features.media

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import androidx.exifinterface.media.ExifInterface
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import kotlin.random.Random

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MediaHelperTest {
    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
    }

    @Test
    fun `stripAndScale strips EXIF GPS and camera metadata`() {
        val bmp = Bitmap.createBitmap(64, 48, Bitmap.Config.ARGB_8888)
        bmp.eraseColor(Color.CYAN)
        val tmp = File(context.cacheDir, "exif_in.jpg")
        try {
            tmp.outputStream().use { out ->
                assertTrue(bmp.compress(Bitmap.CompressFormat.JPEG, 95, out))
            }
            ExifInterface(tmp).apply {
                setAttribute(ExifInterface.TAG_MAKE, "TestCameraMake")
                setAttribute(ExifInterface.TAG_MODEL, "TestCameraModel")
                setAttribute(ExifInterface.TAG_GPS_LATITUDE, "12/1,34/1,56/1")
                setAttribute(ExifInterface.TAG_GPS_LATITUDE_REF, "N")
                setAttribute(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_ROTATE_90.toString())
                saveAttributes()
            }
            val rawWithExif = tmp.readBytes()
            val stripped = MediaHelper.stripAndScale(rawWithExif)
            assertNotNull("Expected valid JPEG output", stripped)
            assertTrue(stripped!!.size <= MediaHelper.MAX_MESH_IMAGE_BYTES)

            val outExif = ExifInterface(ByteArrayInputStream(stripped))
            assertNull(outExif.getAttribute(ExifInterface.TAG_MAKE))
            assertNull(outExif.getAttribute(ExifInterface.TAG_MODEL))
            assertNull(outExif.getAttribute(ExifInterface.TAG_GPS_LATITUDE))
        } finally {
            bmp.recycle()
            tmp.delete()
        }
    }

    @Test
    fun `downscaleForMesh rejects non-content URI schemes`() {
        val secretFile = File(context.filesDir, "private_note.txt").apply {
            writeText("secret")
        }
        try {
            val fileUri = Uri.fromFile(secretFile)
            assertNull(MediaHelper.downscaleForMesh(context, fileUri))
            assertNull(MediaHelper.downscaleForMesh(context, Uri.parse("http://example.com/a.jpg")))
            assertNull(MediaHelper.downscaleForMesh(context, Uri.parse("android.resource://app.kyrn/1")))
        } finally {
            secretFile.delete()
        }
    }

    @Test
    fun `stripAndScale rejects empty, oversized, non-positive budget, and fixed-seed malformed bytes`() {
        assertNull(MediaHelper.stripAndScale(ByteArray(0)))
        assertNull(MediaHelper.stripAndScale(ByteArray(16), maxBytes = 0))
        assertNull(MediaHelper.stripAndScale(ByteArray(16), maxBytes = -1))
        assertNull(MediaHelper.stripAndScale(ByteArray(MediaHelper.MAX_MESH_INPUT_BYTES.toInt() + 1)))

        val rng = Random(0xB442_0001L)
        repeat(200) { i ->
            val len = rng.nextInt(1, 2048)
            val payload = rng.nextBytes(len)
            if (i % 3 == 0 && payload.size >= 4) {
                payload[0] = 0xFF.toByte()
                payload[1] = 0xD8.toByte()
                payload[2] = 0xFF.toByte()
                payload[3] = 0xE1.toByte()
            } else if (i % 3 == 1 && payload.size >= 8) {
                byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
                    .copyInto(payload, 0)
            }
            val result = MediaHelper.stripAndScale(payload)
            if (result != null) {
                assertTrue(result.size <= MediaHelper.MAX_MESH_IMAGE_BYTES)
            }
        }
    }

    @Test
    fun `clearAllMedia removes all media directories cleanly`() {
        val imgFile = File(File(context.filesDir, "images/outgoing").apply { mkdirs() }, "img_1.jpg")
            .apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val cacheImg = File(File(context.cacheDir, "images").apply { mkdirs() }, "tmp.jpg")
            .apply { writeBytes(byteArrayOf(4, 5, 6)) }

        assertTrue(imgFile.exists())
        assertTrue(cacheImg.exists())
        assertTrue(MediaHelper.clearAllMedia(context))
        assertFalse(imgFile.exists())
        assertFalse(cacheImg.exists())
    }
}
