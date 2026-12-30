package app.kyrn.feed.media

import app.kyrn.nostr.NostrKeyCrypto
import app.kyrn.nostr.NostrEvent
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.util.Base64

@RunWith(RobolectricTestRunner::class)
class ChatPhotoUploadTest {
    private fun sampleImage(): PreparedImage {
        val bytes = byteArrayOf(1, 2, 3, 4)
        return PreparedImage(bytes = bytes, mime = "image/jpeg", sha256 = ExifStripper.sha256Hex(bytes))
    }

    private fun decodeAuthEvent(authHeader: String?): NostrEvent {
        assertNotNull("Authorization header must be present", authHeader)
        val rawHeader = authHeader!!
        assertTrue("Authorization must use Nostr scheme", rawHeader.startsWith("Nostr "))
        val json = String(Base64.getDecoder().decode(rawHeader.removePrefix("Nostr ")))
        val event = NostrEvent.fromJsonString(json)
        assertNotNull("Authorization event must parse", event)
        return event!!
    }

    private fun fakeClient(handler: (url: String, authHeader: String?) -> Pair<Int, String>): OkHttpClient =
        OkHttpClient.Builder()
            .addInterceptor { chain ->
                val req = chain.request()
                val (code, body) = handler(req.url.toString(), req.header("Authorization"))
                Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(code)
                    .message(if (code in 200..299) "OK" else "Error")
                    .apply { if (req.method == "HEAD" && code == 200) header("Content-Type", "image/jpeg") }
                    .body(body.toResponseBody("application/json".toMediaType()))
                    .build()
            }
            .build()

    @Test
    fun `chat photo upload signs with a pubkey that is not the real pubkey`() {
        val (_, realPub) = NostrKeyCrypto.generateKeyPair()
        val image = sampleImage()
        var authEvent: NostrEvent? = null
        val client = fakeClient { _, authHeader ->
            authEvent = decodeAuthEvent(authHeader)
            200 to """{"url":"https://blossom.nostr.build/${image.sha256}.jpg","sha256":"${image.sha256}"}"""
        }

        val result = uploadWithThrowawayKey(
            image = image,
            userServers = emptyList()
        ) { img, servers, pub, priv ->
            BlossomUploader.uploadWithClient(img, servers, pub, priv, client)
        }

        assertTrue(result is UploadResult.Ok)
        val signed = authEvent!!
        assertEquals(BlossomAuth.KIND, signed.kind)
        assertTrue(signed.isValidSignature())
        assertNotEquals(realPub, signed.pubkey)
    }

    @Test
    fun `two consecutive chat photo uploads use different pubkeys`() {
        val image = sampleImage()
        val seenPubkeys = mutableListOf<String>()
        val client = fakeClient { _, authHeader ->
            val event = decodeAuthEvent(authHeader)
            assertEquals(BlossomAuth.KIND, event.kind)
            assertTrue(event.isValidSignature())
            seenPubkeys += event.pubkey
            200 to """{"url":"https://blossom.nostr.build/${image.sha256}.jpg","sha256":"${image.sha256}"}"""
        }

        val first = uploadWithThrowawayKey(image, emptyList()) { img, servers, pub, priv ->
            BlossomUploader.uploadWithClient(img, servers, pub, priv, client)
        }
        val second = uploadWithThrowawayKey(image, emptyList()) { img, servers, pub, priv ->
            BlossomUploader.uploadWithClient(img, servers, pub, priv, client)
        }

        assertTrue(first is UploadResult.Ok)
        assertTrue(second is UploadResult.Ok)
        assertEquals(2, seenPubkeys.size)
        assertNotEquals(seenPubkeys[0], seenPubkeys[1])
    }

    @Test
    fun `profile avatar upload still signs with the user real pubkey`() {
        val (realPriv, realPub) = NostrKeyCrypto.generateKeyPair()
        val image = sampleImage()
        var authEvent: NostrEvent? = null
        val client = fakeClient { _, authHeader ->
            authEvent = decodeAuthEvent(authHeader)
            200 to """{"url":"https://my.server/${image.sha256}.jpg","sha256":"${image.sha256}"}"""
        }

        val result = uploadWithAccountKey(
            image = image,
            userServers = listOf("https://my.server"),
            pubkey = realPub,
            privateKey = realPriv
        ) { img, servers, pub, priv ->
            BlossomUploader.uploadWithClient(img, servers, pub, priv, client)
        }

        assertTrue(result is UploadResult.Ok)
        val signed = authEvent!!
        assertEquals(BlossomAuth.KIND, signed.kind)
        assertTrue(signed.isValidSignature())
        assertEquals(realPub, signed.pubkey)
    }

    @Test
    fun `user server 401 or 403 falls back to default server and succeeds`() {
        val image = sampleImage()
        val expectedUrl = "https://blossom.nostr.build/${image.sha256}.jpg"

        for (rejectCode in listOf(401, 403)) {
            val attemptedUrls = mutableListOf<String>()
            val client = fakeClient { url, authHeader ->
                attemptedUrls += url
                val event = decodeAuthEvent(authHeader)
                assertTrue(event.isValidSignature())
                if (url.startsWith("https://private.example/")) {
                    rejectCode to """{"error":"unauthorized"}"""
                } else {
                    200 to """{"url":"$expectedUrl","sha256":"${image.sha256}"}"""
                }
            }

            val result = uploadWithThrowawayKey(
                image = image,
                userServers = listOf("https://private.example")
            ) { img, servers, pub, priv ->
                BlossomUploader.uploadWithClient(img, servers, pub, priv, client)
            }

            assertTrue("Expected Ok on $rejectCode fallback", result is UploadResult.Ok)
            assertEquals(expectedUrl, (result as UploadResult.Ok).url)
            assertEquals(
                listOf("https://private.example/upload", "https://blossom.nostr.build/upload"),
                attemptedUrls
            )
        }
    }

    @Test
    fun `chat server order places user servers first then defaults without duplicates`() {
        val ordered = BlossomServers.chooseWithDefaultFallback(
            listOf(
                "https://My.Server/",
                "https://24242.io/",
                "http://insecure.example",
                "https://my.server",
                "https://Second.Example/",
                "https://Rejected.Example/path"
            )
        )
        assertEquals(
            listOf(
                "https://my.server",
                "https://24242.io",
                "https://second.example",
                "https://blossom.nostr.build"
            ),
            ordered
        )
        assertEquals(BlossomServers.DEFAULTS, BlossomServers.chooseWithDefaultFallback(emptyList()))
        assertEquals(BlossomServers.DEFAULTS, BlossomServers.chooseWithDefaultFallback(listOf("http://nope")))
    }

    @Test
    fun `duplicate upload returning 409 or 400 succeeds via existing descriptor or HEAD probe`() {
        BlossomUploader.clearUploadedUrlCache()
        val image = sampleImage()
        val expectedUrl = "https://blossom.nostr.build/${image.sha256}.jpg"

        val client409Body = fakeClient { _, _ ->
            409 to """{"url":"$expectedUrl","sha256":"${image.sha256}"}"""
        }
        val r1 = uploadWithThrowawayKey(image, emptyList()) { img, servers, pub, priv ->
            BlossomUploader.uploadWithClient(img, servers, pub, priv, client409Body)
        }
        assertTrue(r1 is UploadResult.Ok)
        assertEquals(expectedUrl, (r1 as UploadResult.Ok).url)

        BlossomUploader.clearUploadedUrlCache()
        val headClient = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val req = chain.request()
                val (code, body) = when {
                    req.method == "PUT" -> 400 to """{"error":"already exists"}"""
                    req.method == "HEAD" && req.url.toString() == expectedUrl -> 200 to ""
                    else -> 404 to ""
                }
                Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(code)
                    .message(if (code in 200..299) "OK" else "Error")
                    .apply { if (req.method == "HEAD" && code == 200) header("Content-Type", "image/jpeg") }
                    .body(body.toResponseBody("application/json".toMediaType()))
                    .build()
            }
            .build()
        val r2 = uploadWithThrowawayKey(image, emptyList()) { img, servers, pub, priv ->
            BlossomUploader.uploadWithClient(img, servers, pub, priv, headClient)
        }
        assertTrue(r2 is UploadResult.Ok)
        assertEquals(expectedUrl, (r2 as UploadResult.Ok).url)

        BlossomUploader.clearUploadedUrlCache()
        val cdnUrl = "https://image.nostr.build/${image.sha256}.jpg"
        var putCalls = 0
        val cachedClient = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val req = chain.request()
                val (code, body) = when {
                    req.method == "PUT" && putCalls == 0 -> {
                        putCalls++
                        200 to """{"url":"$cdnUrl","sha256":"${image.sha256}"}"""
                    }
                    req.method == "PUT" -> {
                        putCalls++
                        403 to """{"error":"duplicate"}"""
                    }
                    req.method == "HEAD" && req.url.toString() == cdnUrl -> 200 to ""
                    else -> 404 to ""
                }
                Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(code)
                    .message(if (code in 200..299) "OK" else "Error")
                    .apply { if (req.method == "HEAD" && code == 200) header("Content-Type", "image/jpeg") }
                    .body(body.toResponseBody("application/json".toMediaType()))
                    .build()
            }
            .build()
        val first = uploadWithThrowawayKey(image, emptyList()) { img, servers, pub, priv ->
            BlossomUploader.uploadWithClient(img, servers, pub, priv, cachedClient)
        }
        val second = uploadWithThrowawayKey(image, emptyList()) { img, servers, pub, priv ->
            BlossomUploader.uploadWithClient(img, servers, pub, priv, cachedClient)
        }
        assertTrue(first is UploadResult.Ok)
        assertTrue(second is UploadResult.Ok)
        assertEquals(cdnUrl, (second as UploadResult.Ok).url)
        BlossomUploader.clearUploadedUrlCache()
    }
}
