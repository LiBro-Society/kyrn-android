package com.bitchat.android.features.media

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.net.Uri
import android.os.Build
import androidx.exifinterface.media.ExifInterface
import com.bitchat.android.feed.FeedAccount
import com.bitchat.android.feed.FeedDatabase
import com.bitchat.android.feed.FeedKeys
import com.bitchat.android.feed.FeedNetwork
import com.bitchat.android.feed.PortableBackup
import com.bitchat.android.identity.SecureIdentityStateManager
import com.bitchat.android.model.BitchatMessage
import com.bitchat.android.model.BitchatMessageType
import com.bitchat.android.model.DeliveryStatus
import com.bitchat.android.nostr.NostrCrypto
import com.bitchat.android.shell.DmRoute
import com.bitchat.android.shell.InboxLogic
import com.bitchat.android.shell.MergedConversation
import com.bitchat.android.shell.buildChatBubbleItem
import com.bitchat.android.shell.inboxInputs
import com.bitchat.android.shell.isChatPhotoEnabled
import com.bitchat.android.shell.toDm
import com.bitchat.android.ui.screens.chat.DeliveryStatus as UiStatus
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.util.Date

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.P], manifest = Config.NONE)
class OfflineChatPhotoTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        FeedNetwork.offlineForTests = true
        FeedAccount.secureProvider = { ctx ->
            SecureIdentityStateManager(
                ctx.getSharedPreferences("test_offline_photo_prefs", Context.MODE_PRIVATE),
                testOnly = true
            )
        }
        context.getSharedPreferences("test_offline_photo_prefs", Context.MODE_PRIVATE).edit().clear().commit()
        FeedAccount.resetForTests()
        FeedDatabase.getInstance(context).wipeAll()
    }

    @After
    fun tearDown() {
        runBlocking {
            FeedAccount.wipe(context)
        }
        FeedAccount.resetForTests()
        context.getSharedPreferences("test_offline_photo_prefs", Context.MODE_PRIVATE).edit().clear().commit()
        FeedAccount.secureProvider = null
        FeedNetwork.offlineForTests = false
        FeedDatabase.getInstance(context).wipeAll()
        File(context.filesDir, "images").deleteRecursively()
        File(context.cacheDir, "images").deleteRecursively()
    }

    private fun makeTestJpegWithSyntheticExif(width: Int = 800, height: Int = 600): ByteArray {
        val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val paint = Paint()
        for (i in 0 until 16) {
            paint.color = if (i % 2 == 0) Color.BLUE else Color.YELLOW
            canvas.drawRect(
                0f,
                (i * height / 16f),
                width.toFloat(),
                ((i + 1) * height / 16f),
                paint
            )
        }
        val tmp = File.createTempFile("synthetic_src_", ".jpg", context.cacheDir)
        return try {
            tmp.outputStream().use { bmp.compress(Bitmap.CompressFormat.JPEG, 92, it) }
            val exif = ExifInterface(tmp.absolutePath)
            exif.setAttribute(ExifInterface.TAG_MAKE, "SyntheticCamera")
            exif.setAttribute(ExifInterface.TAG_GPS_LATITUDE, "12/1,34/1,56/1")
            exif.setAttribute(ExifInterface.TAG_GPS_LATITUDE_REF, "N")
            exif.setAttribute(ExifInterface.TAG_GPS_LONGITUDE, "12/1,34/1,56/1")
            exif.setAttribute(ExifInterface.TAG_GPS_LONGITUDE_REF, "E")
            exif.setAttribute(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_ROTATE_90.toString())
            exif.saveAttributes()
            tmp.readBytes()
        } finally {
            bmp.recycle()
            tmp.delete()
        }
    }

    @Test
    fun `stripAndScale and downscaleForMesh fit 56 KB budget and strip GPS EXIF`() {
        val rawWithExif = makeTestJpegWithSyntheticExif()
        val prepared = ImageUtils.stripAndScale(rawWithExif, maxBytes = ImageUtils.MAX_MESH_IMAGE_BYTES)
        assertNotNull(prepared)
        assertTrue(prepared!!.size <= ImageUtils.MAX_MESH_IMAGE_BYTES)

        val verifyTmp = File.createTempFile("stripped_", ".jpg", context.cacheDir)
        try {
            verifyTmp.writeBytes(prepared)
            val outExif = ExifInterface(verifyTmp.absolutePath)
            assertNull(outExif.getAttribute(ExifInterface.TAG_GPS_LATITUDE))
            assertNull(outExif.getAttribute(ExifInterface.TAG_GPS_LONGITUDE))
            assertNull(outExif.getAttribute(ExifInterface.TAG_MAKE))
            assertEquals(
                ExifInterface.ORIENTATION_UNDEFINED,
                outExif.getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_UNDEFINED)
            )
        } finally {
            verifyTmp.delete()
        }

        val srcUriFile = File(context.cacheDir, "IMG_SECRET_GALLERY_NAME.jpg").apply {
            writeBytes(rawWithExif)
        }
        try {
            val savedPath = ImageUtils.downscaleForMesh(context, Uri.fromFile(srcUriFile))
            assertNotNull(savedPath)
            val savedFile = File(savedPath!!)
            assertTrue(savedFile.exists())
            assertTrue(savedFile.length() <= ImageUtils.MAX_MESH_IMAGE_BYTES)
            assertFalse(savedFile.name.contains("SECRET_GALLERY"))
            assertTrue(savedFile.name.startsWith("img_"))
            assertTrue(savedFile.name.endsWith(".jpg"))
            assertTrue(LocalChatMediaPolicy.isAllowedLocalImagePath(context, savedPath))
        } finally {
            srcUriFile.delete()
        }
    }

    @Test
    fun `stripAndScale rejects over-10MB input and impossible budget`() {
        val oversized = ByteArray(10 * 1024 * 1024 + 1) { 0x01 }
        assertNull(ImageUtils.stripAndScale(oversized))

        val tiny = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888)
        try {
            val res = ImageUtils.compressBitmapToBudget(tiny, maxBytes = 8) { _, _ ->
                ByteArray(100) { 0x7F }
            }
            assertNull(res)
        } finally {
            tiny.recycle()
        }
    }

    @Test
    fun `LocalChatMediaPolicy enforces app chat image directories and blocks traversal and arbitrary cache`() {
        val filesOutgoing = File(context.filesDir, "images/outgoing").apply { mkdirs() }
        val filesIncoming = File(context.filesDir, "images/incoming").apply { mkdirs() }
        val cacheIncoming = File(context.cacheDir, "images/incoming").apply { mkdirs() }
        val cachePictures = File(context.cacheDir, "pictures").apply { mkdirs() }

        val outImg = File(filesOutgoing, "out.jpg").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val inImg = File(filesIncoming, "in.jpg").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val cacheInImg = File(cacheIncoming, "recv.jpg").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val cacheRootImg = File(context.cacheDir, "leak.jpg").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val cachePicImg = File(cachePictures, "pic.jpg").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val filesSecret = File(context.filesDir, "secret.jpg").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val externalTmp = File.createTempFile("external_", ".jpg").apply { writeBytes(byteArrayOf(1, 2, 3)) }

        try {
            assertTrue(LocalChatMediaPolicy.isAllowedLocalImagePath(context, outImg.absolutePath))
            assertTrue(LocalChatMediaPolicy.isAllowedLocalImagePath(context, inImg.absolutePath))
            assertTrue(LocalChatMediaPolicy.isAllowedLocalImagePath(context, cacheInImg.absolutePath))
            assertEquals(outImg.canonicalFile, LocalChatMediaPolicy.resolveAllowedLocalImageFile(context, outImg.absolutePath))
            assertTrue(LocalChatMediaPolicy.isAllowedOutgoingImagePath(context, outImg.absolutePath))
            assertFalse(LocalChatMediaPolicy.isAllowedOutgoingImagePath(context, cacheInImg.absolutePath))

            // Traversal (pointing to an existing file outside images/), cache root/other subdirs,
            // files root, directory, nonexistent, external, URLs
            val traversal = File(filesOutgoing, "../../secret.jpg").absolutePath
            assertTrue("Test precondition: traversal target must exist", File(traversal).exists())
            assertFalse(LocalChatMediaPolicy.isAllowedLocalImagePath(context, traversal))
            assertNull(LocalChatMediaPolicy.resolveAllowedLocalImageFile(context, traversal))
            assertFalse(LocalChatMediaPolicy.isAllowedLocalImagePath(context, cacheRootImg.absolutePath))
            assertFalse(LocalChatMediaPolicy.isAllowedLocalImagePath(context, cachePicImg.absolutePath))
            assertFalse(LocalChatMediaPolicy.isAllowedLocalImagePath(context, filesSecret.absolutePath))
            assertFalse(LocalChatMediaPolicy.isAllowedLocalImagePath(context, filesOutgoing.absolutePath))
            assertFalse(LocalChatMediaPolicy.isAllowedLocalImagePath(context, File(filesOutgoing, "missing.jpg").absolutePath))
            assertFalse(LocalChatMediaPolicy.isAllowedLocalImagePath(context, externalTmp.absolutePath))
            assertFalse(LocalChatMediaPolicy.isAllowedLocalImagePath(context, "https://example.invalid/a.jpg"))

            // Pure 2-arg isAllowedPath blocks cacheDir
            assertFalse(
                LocalChatMediaPolicy.isAllowedPath(
                    context.filesDir.canonicalFile,
                    cacheInImg.canonicalFile
                )
            )
            assertTrue(
                LocalChatMediaPolicy.isAllowedPath(
                    context.filesDir.canonicalFile,
                    outImg.canonicalFile
                )
            )
        } finally {
            externalTmp.delete()
        }
    }

    @Test
    fun `InboxHost and InboxLogic hide local image paths and block pictures in unaccepted requests`() {
        val incomingDir = File(context.cacheDir, "images/incoming").apply { mkdirs() }
        val incomingPhoto = File(incomingDir, "mesh_photo.jpg").apply { writeBytes(byteArrayOf(1, 2, 3)) }

        val incomingMsg = BitchatMessage(
            id = "img-in-1",
            sender = "peer",
            content = incomingPhoto.absolutePath,
            type = BitchatMessageType.Image,
            timestamp = Date(1_000L),
            isPrivate = true,
            senderPeerID = "0011223344556677"
        )
        val dmIn = toDm(incomingMsg, mine = false, route = DmRoute.MESH)
        assertEquals("", dmIn.text)
        assertEquals(incomingPhoto.absolutePath, dmIn.localImagePath)

        val conv = MergedConversation(
            id = "fp:abc",
            accountPubkey = null,
            nickname = "Peer",
            aliases = setOf("0011223344556677"),
            messages = listOf(dmIn)
        )
        assertEquals("Photo", InboxLogic.preview(conv))
        assertFalse(InboxLogic.preview(conv).contains(incomingPhoto.name))

        // Unaccepted request must NEVER reveal localImagePath in pictures
        val requestBubble = buildChatBubbleItem(
            m = dmIn,
            isRequest = true,
            photoLabel = "Photo",
            isAllowedLocalImage = { LocalChatMediaPolicy.isAllowedLocalImagePath(context, it) },
            status = null
        )
        assertTrue(requestBubble.pictures.isEmpty())
        assertEquals("Photo", requestBubble.text)

        // Accepted chat renders the validated image with blank text
        val acceptedBubble = buildChatBubbleItem(
            m = dmIn,
            isRequest = false,
            photoLabel = "Photo",
            isAllowedLocalImage = { LocalChatMediaPolicy.isAllowedLocalImagePath(context, it) },
            status = null
        )
        assertEquals(listOf(incomingPhoto.absolutePath), acceptedBubble.pictures)
        assertEquals("", acceptedBubble.text)

        // Outgoing PartiallyDelivered and Failed states map cleanly
        val outgoingDir = File(context.filesDir, "images/outgoing").apply { mkdirs() }
        val outgoingPhoto = File(outgoingDir, "img_1_abcd.jpg").apply { writeBytes(byteArrayOf(4, 5, 6)) }

        val sendingMsg = BitchatMessage(
            id = "img-out-1",
            sender = "me",
            content = outgoingPhoto.absolutePath,
            type = BitchatMessageType.Image,
            timestamp = Date(2_000L),
            isPrivate = true,
            deliveryStatus = DeliveryStatus.PartiallyDelivered(3, 10)
        )
        val dmSending = toDm(sendingMsg, mine = true, route = DmRoute.MESH)
        assertEquals(3, dmSending.transferSent)
        assertEquals(10, dmSending.transferTotal)
        assertFalse(dmSending.transferFailed)

        val sendingBubble = buildChatBubbleItem(
            m = dmSending,
            isRequest = false,
            photoLabel = "Photo",
            isAllowedLocalImage = { LocalChatMediaPolicy.isAllowedLocalImagePath(context, it) },
            status = UiStatus.WAITING
        )
        assertEquals(0.3f, sendingBubble.transferProgress!!, 0.001f)
        assertEquals(UiStatus.ON_ITS_WAY, sendingBubble.status)
        assertFalse(sendingBubble.transferFailed)

        // Nostr gateway VIA_NEARBY must never bleed onto a local mesh photo bubble
        val clampedStatusBubble = buildChatBubbleItem(
            m = dmSending.copy(transferSent = null, transferTotal = null),
            isRequest = false,
            photoLabel = "Photo",
            isAllowedLocalImage = { LocalChatMediaPolicy.isAllowedLocalImagePath(context, it) },
            status = UiStatus.VIA_NEARBY
        )
        assertEquals(UiStatus.WAITING, clampedStatusBubble.status)

        val failedMsg = sendingMsg.copy(deliveryStatus = DeliveryStatus.Failed("timeout"))
        val dmFailed = toDm(failedMsg, mine = true, route = DmRoute.MESH)
        assertTrue(dmFailed.transferFailed)
        val failedBubble = buildChatBubbleItem(
            m = dmFailed,
            isRequest = false,
            photoLabel = "Photo",
            isAllowedLocalImage = { LocalChatMediaPolicy.isAllowedLocalImagePath(context, it) },
            status = UiStatus.WAITING
        )
        assertTrue(failedBubble.transferFailed)
        assertNull(failedBubble.transferProgress)
    }

    @Test
    fun `inboxInputs drops system messages so media errors never impersonate the peer`() {
        val peerKey = "0011223344556677"
        val onlySystemKey = "1122334455667788"
        val sysMsg = BitchatMessage(
            id = "sys-1",
            sender = "system",
            content = "Private media was not sent",
            timestamp = Date(1_000L),
            isPrivate = true
        )
        val realMsg = BitchatMessage(
            id = "msg-1",
            sender = "peer",
            content = "hello",
            timestamp = Date(2_000L),
            isPrivate = true,
            senderPeerID = peerKey
        )
        val inputs = inboxInputs(
            context = context,
            chats = mapOf(
                onlySystemKey to listOf(sysMsg),
                peerKey to listOf(sysMsg, realMsg)
            ),
            nicknames = mapOf(peerKey to "Peer"),
            myNickname = "me",
            myPeerID = "aabbccddeeff0011",
            nearbyAccountPeers = emptyMap()
        )
        assertEquals(1, inputs.size)
        assertEquals(peerKey, inputs.single().key)
        assertEquals(listOf("msg-1"), inputs.single().messages.map { it.id })
    }

    @Test
    fun `photo button enablement allows online and nearby offline only`() {
        assertTrue(isChatPhotoEnabled(online = true, ownPubkeyPresent = true, uploadingPhoto = false, nearbyMeshPeerId = null))
        assertTrue(isChatPhotoEnabled(online = false, ownPubkeyPresent = false, uploadingPhoto = false, nearbyMeshPeerId = "0011223344556677"))
        assertFalse(isChatPhotoEnabled(online = false, ownPubkeyPresent = true, uploadingPhoto = false, nearbyMeshPeerId = null))
        assertFalse(isChatPhotoEnabled(online = true, ownPubkeyPresent = false, uploadingPhoto = false, nearbyMeshPeerId = null))
        assertFalse(isChatPhotoEnabled(online = false, ownPubkeyPresent = true, uploadingPhoto = true, nearbyMeshPeerId = "0011223344556677"))
    }

    private fun seedMediaFiles(): List<File> {
        val f1 = File(File(context.filesDir, "images/outgoing").apply { mkdirs() }, "sent.jpg").apply { writeBytes(byteArrayOf(1)) }
        val f2 = File(File(context.filesDir, "images/incoming").apply { mkdirs() }, "legacy.jpg").apply { writeBytes(byteArrayOf(2)) }
        val f3 = File(File(context.cacheDir, "images/incoming").apply { mkdirs() }, "recv.jpg").apply { writeBytes(byteArrayOf(3)) }
        val f4 = File(File(context.cacheDir, "pictures").apply { mkdirs() }, "cached.bin").apply { writeBytes(byteArrayOf(4)) }
        return listOf(f1, f2, f3, f4)
    }

    @Test
    fun `FeedAccount wipe remove account switch and restoreBackup delete chat media files`(): Unit = runBlocking {
        // 1. wipe
        val wipeFiles = seedMediaFiles()
        assertTrue(FeedAccount.wipe(context))
        wipeFiles.forEach { assertFalse("${it.path} must be deleted by wipe", it.exists()) }

        // 2. remove
        val (priv1, _) = NostrCrypto.generateKeyPair()
        val parsed1 = FeedKeys.parsePrivateKey(priv1) as FeedKeys.ParseResult.Ok
        assertTrue(FeedAccount.importKey(context, parsed1))
        val removeFiles = seedMediaFiles()
        assertTrue(FeedAccount.remove(context))
        removeFiles.forEach { assertFalse("${it.path} must be deleted by remove", it.exists()) }

        // 3. account switch via importKey (including before ensureInit after process reset)
        assertTrue(FeedAccount.importKey(context, parsed1))
        FeedAccount.resetForTests()
        val switchFiles = seedMediaFiles()
        val (priv2, _) = NostrCrypto.generateKeyPair()
        val parsed2 = FeedKeys.parsePrivateKey(priv2) as FeedKeys.ParseResult.Ok
        assertTrue(FeedAccount.importKey(context, parsed2))
        switchFiles.forEach { assertFalse("${it.path} must be deleted on account switch", it.exists()) }

        // 4. restoreBackup
        val restoreFiles = seedMediaFiles()
        val (priv3, _) = NostrCrypto.generateKeyPair()
        val seed3 = "11".repeat(32)
        assertTrue(FeedAccount.restoreBackup(context, PortableBackup.RestoreResult.Ok(priv3, seed3, 1_700_000_000L)))
        restoreFiles.forEach { assertFalse("${it.path} must be deleted on restoreBackup", it.exists()) }
    }
}
