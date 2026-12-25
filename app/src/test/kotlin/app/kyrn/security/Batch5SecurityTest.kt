package app.kyrn.security

import android.app.Notification
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Parcel
import android.os.Parcelable
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.RemoteInput
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.test.core.app.ApplicationProvider
import app.kyrn.model.ChatMessage
import app.kyrn.model.DeliveryStatus
import app.kyrn.net.HttpClientProvider
import app.kyrn.nostr.OnlineDmService
import app.kyrn.services.ChatStateHub
import app.kyrn.services.ContactStore
import app.kyrn.services.ChatStore
import app.kyrn.services.InMemoryChatStoreCipher
import app.kyrn.services.MessageCoordinator
import app.kyrn.services.OfflineTransportBridge
import app.kyrn.services.ContactVerification
import app.kyrn.update.UpdateCheck
import app.kyrn.util.KyrnConstants.toHex
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import okhttp3.Interceptor
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.any
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.security.MessageDigest
import java.util.Date
import java.util.Random
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class Batch5SecurityTest {
    private lateinit var context: Context
    private val cleanup = mutableListOf<() -> Unit>()

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        val sysNm = context.getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager
        sysNm.cancelAll()
    }

    @After
    fun tearDown() {
        cleanup.reversed().forEach { runCatching { it() } }
        cleanup.clear()
        ContactVerification.clearCache()
    }

    private fun randomAscii(rng: Random, len: Int): String {
        val chars = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789-_.:/?=&#%@"
        return buildString(len) {
            repeat(len) { append(chars[rng.nextInt(chars.length)]) }
        }
    }

    private fun randomBytes(rng: Random, len: Int): ByteArray =
        ByteArray(len).also { rng.nextBytes(it) }

    private fun hex64(b: Byte): String = ByteArray(32) { b }.toHex()
    private fun hex128(b: Byte): String = ByteArray(64) { b }.toHex()

    private fun roundTripParcel(intent: Intent): Intent {
        val parcel = Parcel.obtain()
        return try {
            intent.writeToParcel(parcel, 0)
            parcel.setDataPosition(0)
            Intent.CREATOR.createFromParcel(parcel)
        } finally {
            parcel.recycle()
        }
    }

    private fun buildRawVerifyChallenge(noiseBytes: ByteArray, nonce: ByteArray): ByteArray =
        java.io.ByteArrayOutputStream().apply {
            write(0x01); write(noiseBytes.size); write(noiseBytes)
            write(0x02); write(nonce.size); write(nonce)
        }.toByteArray()

    private fun buildRawVerifyResponse(noiseBytes: ByteArray, nonce: ByteArray, sig: ByteArray): ByteArray =
        java.io.ByteArrayOutputStream().apply {
            write(0x01); write(noiseBytes.size); write(noiseBytes)
            write(0x02); write(nonce.size); write(nonce)
            write(0x03); write(sig.size); write(sig)
        }.toByteArray()

    @Test
    fun verifyChallengeFuzzRejectsMalformed() {
        val rng = Random(0xB501L)
        val validNoise = hex64(0x11)
        val validNonce = ByteArray(16) { 0x22 }
        val valid = ContactVerification.buildVerifyChallenge(validNoise, validNonce)
        assertNotNull(ContactVerification.parseVerifyChallenge(valid))

        for (lenByte in 0x80..0xFF) {
            assertNull(ContactVerification.parseVerifyChallenge(byteArrayOf(0x01, lenByte.toByte())))
        }
        for (cut in 0 until valid.size) {
            assertNull(ContactVerification.parseVerifyChallenge(valid.copyOfRange(0, cut)))
        }
        assertNull(ContactVerification.parseVerifyChallenge(valid + byteArrayOf(0x00)))

        assertNotNull(ContactVerification.parseVerifyChallenge(ContactVerification.buildVerifyChallenge(validNoise, ByteArray(32) { 0x22 })))
        assertNull(ContactVerification.parseVerifyChallenge(buildRawVerifyChallenge("abcd".toByteArray(Charsets.UTF_8), validNonce)))
        assertNull(ContactVerification.parseVerifyChallenge(buildRawVerifyChallenge("z".repeat(64).toByteArray(Charsets.UTF_8), validNonce)))
        assertNull(ContactVerification.parseVerifyChallenge(buildRawVerifyChallenge(validNoise.toByteArray(Charsets.UTF_8), ByteArray(15) { 0x22 })))
        assertNull(ContactVerification.parseVerifyChallenge(buildRawVerifyChallenge(validNoise.toByteArray(Charsets.UTF_8), ByteArray(33) { 0x22 })))

        repeat(250) { i ->
            val candidate = when (i % 4) {
                0 -> valid.copyOf().also { buf ->
                    val pos = rng.nextInt(buf.size)
                    buf[pos] = (buf[pos].toInt() xor (1 + rng.nextInt(255))).toByte()
                }
                1 -> randomBytes(rng, rng.nextInt(32))
                2 -> randomBytes(rng, 256 + rng.nextInt(512))
                else -> byteArrayOf(0x01, (0x80 + rng.nextInt(128)).toByte()) + randomBytes(rng, rng.nextInt(20))
            }
            if (!candidate.contentEquals(valid)) {
                runCatching { ContactVerification.parseVerifyChallenge(candidate) }.getOrElse {
                    throw AssertionError("parseVerifyChallenge threw on iteration $i", it)
                }
            }
        }
    }

    @Test
    fun updateCheckUrlAndJsonFuzzRejected() {
        val valid = "https://github.com/LiBro-Society/kyrn-android/releases/tag/v1.2.3"
        assertTrue(UpdateCheck.isAllowedReleaseUrl(valid))
        assertFalse(UpdateCheck.isAllowedReleaseUrl("https://github.com/other/repo/releases/tag/v1.2.3"))
        assertFalse(UpdateCheck.isAllowedReleaseUrl("https://github.com/LiBro-Society/kyrn-android/releases/download/v1.2.3/app.apk"))
        assertFalse(UpdateCheck.isAllowedReleaseUrl("$valid?q=1"))
        assertFalse(UpdateCheck.isAllowedReleaseUrl("$valid#frag"))
        assertFalse(UpdateCheck.isAllowedReleaseUrl("https://github.com/LiBro-Society/kyrn-android/releases/tag/../../evil"))
        assertFalse(UpdateCheck.isAllowedReleaseUrl("https://github.com/LiBro-Society/kyrn-android/releases/tag/%2e%2e"))
        assertFalse(UpdateCheck.isAllowedReleaseUrl("https://github.com/LiBro-Society/kyrn-android/releases/tag/v1.2.3%2fextra"))
        assertFalse(UpdateCheck.isAllowedReleaseUrl("https://github.com/LiBro-Society/kyrn-android/releases/tag/v1.2.3\\extra"))

        val mismatched = """{"tag_name":"v2.0.0","html_url":"$valid","draft":false,"prerelease":false}"""
        assertNull(UpdateCheck.parseReleaseJson(mismatched))

        val rng = Random(0xB504L)
        repeat(250) { i ->
            val urlCandidate = "https://github.com/LiBro-Society/kyrn-android/" + randomAscii(rng, 5 + rng.nextInt(80))
            assertFalse(UpdateCheck.isAllowedReleaseUrl(urlCandidate))
            val jsonCandidate = when (i % 3) {
                0 -> randomAscii(rng, rng.nextInt(250))
                1 -> """{"tag_name":"${randomAscii(rng, 12)}","html_url":"$urlCandidate","draft":false,"prerelease":false}"""
                else -> """{"tag_name":"v1.2.3","html_url":"$valid","draft":${rng.nextInt(2)},"body":"${randomAscii(rng, 60)}"}"""
            }
            runCatching { UpdateCheck.parseReleaseJson(jsonCandidate) }.getOrElse {
                throw AssertionError("parseReleaseJson threw on iteration $i", it)
            }
        }
    }

    @Test
    fun httpClientProviderDoesNotAttachAppIdentifyingUserAgentOnNonRelayClients() {
        HttpClientProvider.reset()
        cleanup += { HttpClientProvider.reset() }

        val nonRelayClients = listOf(
            HttpClientProvider.httpClient(),
            HttpClientProvider.mediaClient(),
            HttpClientProvider.mediaStreamClient()
        )
        for (client in nonRelayClients) {
            for (interceptor in client.interceptors + client.networkInterceptors) {
                var currentRequest = Request.Builder().url("https://media.example.com/").build()
                val chain = mock<Interceptor.Chain>()
                whenever(chain.request()).thenAnswer { currentRequest }
                whenever(chain.proceed(any())).thenAnswer { inv ->
                    val next = inv.getArgument<Request>(0)
                    currentRequest = next
                    Response.Builder()
                        .request(next)
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body("".toResponseBody())
                        .build()
                }
                interceptor.intercept(chain)
                val ua = currentRequest.header("User-Agent").orEmpty()
                assertFalse("Interceptor attached Kyrn User-Agent on non-relay client: $ua", ua.contains("kyrn", ignoreCase = true))
                assertFalse("Interceptor attached bitchat User-Agent: $ua", ua.contains("bitchat", ignoreCase = true))
            }
        }
    }

    @Test
    fun messageRouterIgnoresBlankPeerIdDeliveryReceipt() {
        val peerID = "aaaabbbbccccdddd"
        val convId = ContactStore.canonicalConversationId(peerID)
        val msg = ChatMessage(
            id = "msg-blank-peer",
            sender = "me",
            content = "hello",
            timestamp = Date(1_000_000L),
            isPrivate = true,
            deliveryStatus = DeliveryStatus.Sent
        )
        ChatStateHub.clear()
        ChatStateHub.addPrivateMessage(convId, msg)
        val bridge = mock<OfflineTransportBridge>()
        whenever(bridge.myPeerID).thenReturn("1111222233334444")
        whenever(bridge.hasEstablishedSession(peerID)).thenReturn(true)
        val router = MessageCoordinator.getInstance(context, bridge)
        cleanup += {
            MessageCoordinator.resetForTests()
            ChatStateHub.clear()
        }

        router.onMeshDeliveryReceiptReceived("msg-blank-peer", "")
        router.onMeshDeliveryReceiptReceived("msg-blank-peer", "   ")
        router.onMeshDeliveryReceiptReceived("msg-blank-peer", null)
        router.onMeshDeliveryReceiptReceived("msg-blank-peer", "9999888877776666")
        assertEquals(
            DeliveryStatus.Sent,
            ChatStateHub.privateMessages.value[convId]?.single()?.deliveryStatus
        )
    }

    private class BadTestParcelable() : Parcelable {
        constructor(parcel: Parcel) : this()
        override fun describeContents(): Int = 0
        override fun writeToParcel(dest: Parcel, flags: Int) = Unit
        companion object CREATOR : Parcelable.Creator<BadTestParcelable> {
            override fun createFromParcel(parcel: Parcel): BadTestParcelable =
                throw ClassCastException("simulated unknown parcelable")
            override fun newArray(size: Int): Array<BadTestParcelable?> = arrayOfNulls(size)
        }
    }
}
