package app.kyrn.feed.media

import android.content.Context
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class LocalPictureUrisTest {
    private val context: Context = ApplicationProvider.getApplicationContext()

    private fun allowed(url: String) = LocalPictureUris.isAllowed(context, url)

    @After
    fun tearDown() = LocalPictureUris.clear()

    @Test
    fun systemPhotoPickerUris() {
        assertTrue(allowed("content://media/picker/0/com.android.providers.media.photopicker/media/1000000034"))
        assertTrue(allowed("content://media/picker_get_content/0/com.android.providers.media.photopicker/media/12"))
        assertFalse(allowed("content://media/external/images/media/12"))
    }

    @Test
    fun fileProviderRefused() {
        assertFalse(allowed("content://${context.packageName}.fileprovider/cache/photo.jpg"))
        assertFalse(allowed("content://${context.packageName}.fileprovider.evil/cache/photo.jpg"))
    }

    @Test
    fun uriOurPickerReturnedThisRun() {
        val fromOlderPicker = "content://com.android.providers.media.documents/document/image%3A123"
        assertFalse(allowed(fromOlderPicker))
        LocalPictureUris.rememberPicked(listOf(Uri.parse(fromOlderPicker)))
        assertTrue(allowed(fromOlderPicker))
        assertFalse(allowed("content://com.android.providers.media.documents/document/image%3A124"))
        LocalPictureUris.clear()
        assertFalse(allowed(fromOlderPicker))
    }

    @Test
    fun foreignAndNoteSourcedContentUrisRefused() {
        assertFalse(allowed("content://com.evil.provider/secret.jpg"))
        assertFalse(allowed("content://com.android.contacts/contacts/1/photo"))
        assertFalse(allowed("content://"))
        assertFalse(allowed("content:///no-authority"))
    }

    @Test
    fun eachMediaFolderAllowed() {
        val files = listOf(
            File(File(context.cacheDir, "video_thumbs"), "abc.jpg"),
            File(File(context.filesDir, "photo_posts/post1"), "0.bin"),
            File(File(context.filesDir, "images/incoming"), "a.jpg"),
            File(File(context.filesDir, "images/outgoing"), "b.jpg"),
            File(File(context.cacheDir, "images/incoming"), "c.jpg"),
        )
        for (file in files) assertTrue(file.path, allowed(localFileUri(file)))
    }

    @Test
    fun filesOutsideTheMediaFoldersRefused() {
        assertFalse(allowed(localFileUri(File(context.filesDir, "secret.db"))))
        assertFalse(allowed(localFileUri(File(context.cacheDir, "video_thumbs"))))
        assertFalse(allowed(localFileUri(File(context.filesDir, "photo_posts_evil/x.jpg"))))
        assertFalse(allowed("file:///etc/hosts"))
        assertFalse(allowed("file:///sdcard/DCIM/x.jpg"))
        assertFalse(allowed("file://otherhost/" + File(context.filesDir, "photo_posts/p/0.bin").path))
        assertFalse(allowed("file://"))
    }

    @Test
    fun traversalOutOfAMediaFolderRefused() {
        val escape = File(context.filesDir, "photo_posts").path + "/../shared_prefs/keys.xml"
        assertFalse(allowed("file://$escape"))
        val encoded = File(context.filesDir, "photo_posts").path + "/%2E%2E/shared_prefs/keys.xml"
        assertFalse(allowed("file://$encoded"))
    }

    @Test
    fun remoteAndOtherSchemesAreNotLocal() {
        assertFalse(LocalPictureUris.isLocalScheme("https://example.com/a.jpg"))
        assertFalse(LocalPictureUris.isLocalScheme("/data/user/0/x/files/images/incoming/a.jpg"))
        assertTrue(LocalPictureUris.isLocalScheme("CONTENT://media/picker/0/x"))
        assertTrue(LocalPictureUris.isLocalScheme("file:/one/slash"))
        assertFalse(allowed("https://example.com/a.jpg"))
        assertFalse(allowed("javascript:alert(1)"))
    }

    @Test
    fun queuedPhotoPostPreviewIsAFileUriPictureHostLoads() {
        val post = PendingPhotoPost(
            id = "post1",
            text = "",
            replyToId = null,
            files = listOf(PendingPhotoPost.Entry("0.bin", "image/jpeg", "00")),
            createdAtMs = 0L,
        )
        val uri = localFileUri(PhotoPostQueue.file(context, post, post.files.single()))
        assertTrue(uri, uri.startsWith("file:///"))
        assertTrue(uri, allowed(uri))
        val source = File("src/main/java/app/kyrn/shell/HomeHost.kt").readText()
        assertTrue(source.contains("localFileUri(PhotoPostQueue.file(context, q, e))"))
        assertFalse(source.contains("PhotoPostQueue.file(context, q, e).toURI()"))
        assertEquals(0, Regex("""\.toURI\(\)\.toString\(\)""").findAll(source).count())
    }
}
