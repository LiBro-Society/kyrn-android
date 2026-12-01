package com.bitchat.android.feed.media

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import androidx.exifinterface.media.ExifInterface
import com.bitchat.android.net.OkHttpProvider
import com.bitchat.android.nostr.NostrCrypto
import com.bitchat.android.nostr.NostrEvent
import com.google.gson.Gson
import com.google.gson.JsonParser
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.TimeUnit

/** Which Blossom servers to try, in order. Pure. See docs/BLOSSOM.md. */
object BlossomServers {
    /** Public servers that accept free uploads, used when the account has no kind 10063 list. */
    val DEFAULTS: List<String> = listOf(
        "https://blossom.nostr.build",
        "https://24242.io"
    )

    /** The user's own list wins; with none (or none usable) the defaults apply. */
    fun choose(userList: List<String>): List<String> {
        val cleaned = userList.mapNotNull(::normalize).distinct()
        return cleaned.ifEmpty { DEFAULTS }
    }

    /**
     * The user's own list first, then [DEFAULTS] without duplicates.
     * Used when signing with a throwaway key so a pubkey-gated personal server
     * that rejects it falls back to the public default servers.
     */
    fun chooseWithDefaultFallback(userList: List<String>): List<String> =
        (userList.mapNotNull(::normalize) + DEFAULTS).distinct()

    /** https only, no path, no trailing slash; anything else is dropped. */
    fun normalize(raw: String): String? {
        val t = raw.trim().trimEnd('/')
        if (!t.startsWith("https://", ignoreCase = true)) return null
        val host = t.substring(8).substringBefore('/')
        if (host.isEmpty() || host.any { it.isWhitespace() }) return null
        return "https://" + host.lowercase()
    }

    /** `server` tags of a kind 10063 event, in order. */
    fun fromServerListTags(tags: List<List<String>>): List<String> =
        tags.filter { it.size >= 2 && it[0] == "server" }.map { it[1] }
}

/** How large an upload picture gets. Pure. */
object ImagePlan {
    const val MAX_EDGE = 2048

    /** Size after scaling so that the longer edge is at most [maxEdge]; never enlarges. */
    fun targetSize(width: Int, height: Int, maxEdge: Int = MAX_EDGE): Pair<Int, Int> {
        require(width > 0 && height > 0)
        val longest = maxOf(width, height)
        if (longest <= maxEdge) return width to height
        val scale = maxEdge.toDouble() / longest
        return maxOf(1, Math.round(width * scale).toInt()) to maxOf(1, Math.round(height * scale).toInt())
    }

    /** Degrees to rotate to make an EXIF orientation upright. */
    fun rotationDegrees(exifOrientation: Int): Int = when (exifOrientation) {
        ExifInterface.ORIENTATION_ROTATE_90, ExifInterface.ORIENTATION_TRANSPOSE -> 90
        ExifInterface.ORIENTATION_ROTATE_180, ExifInterface.ORIENTATION_FLIP_VERTICAL -> 180
        ExifInterface.ORIENTATION_ROTATE_270, ExifInterface.ORIENTATION_TRANSVERSE -> 270
        else -> 0
    }
}

/** Result of preparing a picture for upload. */
class PreparedImage(val bytes: ByteArray, val mime: String, val sha256: String)

/** Removes all metadata (EXIF including GPS) by re-encoding from pixels, upright and at most [ImagePlan.MAX_EDGE]. */
object ExifStripper {
    fun prepare(original: ByteArray): PreparedImage? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(original, 0, original.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        val isPng = bounds.outMimeType == "image/png"
        // Decode already scaled down by a power of two, then fine-scale below.
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= ImagePlan.MAX_EDGE) sample *= 2
        val decoded = BitmapFactory.decodeByteArray(
            original, 0, original.size, BitmapFactory.Options().apply { inSampleSize = sample }
        ) ?: return null
        val orientation = try {
            ExifInterface(ByteArrayInputStream(original))
                .getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
        } catch (_: Exception) {
            ExifInterface.ORIENTATION_NORMAL
        }
        val (w, h) = ImagePlan.targetSize(decoded.width, decoded.height)
        val matrix = Matrix().apply {
            if (w != decoded.width) postScale(w.toFloat() / decoded.width, h.toFloat() / decoded.height)
            val deg = ImagePlan.rotationDegrees(orientation)
            if (deg != 0) postRotate(deg.toFloat())
        }
        val upright = Bitmap.createBitmap(decoded, 0, 0, decoded.width, decoded.height, matrix, true)
        val out = ByteArrayOutputStream()
        upright.compress(if (isPng) Bitmap.CompressFormat.PNG else Bitmap.CompressFormat.JPEG, 90, out)
        val bytes = out.toByteArray()
        return PreparedImage(bytes, if (isPng) "image/png" else "image/jpeg", sha256Hex(bytes))
    }

    fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
}

/** BUD-11 upload authorization: a signed kind 24242 event in the Authorization header. */
object BlossomAuth {
    const val KIND = 24242
    const val VALIDITY_SECONDS = 600

    fun uploadEvent(pubkey: String, privateKey: String, sha256: String, nowSeconds: Int): NostrEvent =
        NostrEvent(
            pubkey = pubkey,
            createdAt = nowSeconds,
            kind = KIND,
            tags = listOf(
                listOf("t", "upload"),
                listOf("x", sha256),
                listOf("expiration", (nowSeconds + VALIDITY_SECONDS).toString())
            ),
            content = "Upload"
        ).sign(privateKey)

    fun header(event: NostrEvent): String =
        "Nostr " + Base64.getEncoder().encodeToString(Gson().toJson(event).toByteArray())
}

/** Outcome of one upload. [url] is the https address to put in the post. */
sealed class UploadResult {
    class Ok(val url: String, val sha256: String) : UploadResult()
    class Failed(val reason: String) : UploadResult()
}

/** Uploads one prepared picture, trying the servers in order. Uses the app's network client, so Tor applies. */
object BlossomUploader {
    private const val MAX_UPLOAD_CACHE = 256
    private val uploadedUrlCache = java.util.concurrent.ConcurrentHashMap<String, String>()

    internal fun clearUploadedUrlCache() {
        uploadedUrlCache.clear()
    }

    private fun cacheUploadedUrl(key: String, url: String) {
        if (uploadedUrlCache.size >= MAX_UPLOAD_CACHE && !uploadedUrlCache.containsKey(key)) {
            uploadedUrlCache.clear()
        }
        uploadedUrlCache[key] = url
    }

    private fun extensionForMime(mime: String): String =
        if (mime.equals("image/png", ignoreCase = true)) ".png" else ".jpg"

    private fun probeExistingBlob(client: OkHttpClient, candidates: List<String>): String? {
        for (candidate in candidates) {
            if (!candidate.startsWith("https://")) continue
            try {
                val headReq = Request.Builder().url(candidate).head().build()
                client.newCall(headReq).execute().use { headResp ->
                    if (headResp.isSuccessful) {
                        val finalUrl = headResp.request.url.toString()
                        if (finalUrl.startsWith("https://")) return finalUrl
                    }
                }
            } catch (_: Exception) {
                // Try the next candidate or fall through to the next server.
            }
        }
        return null
    }

    /** Parse a BUD-02 blob descriptor; returns the url only when it is https and the hash matches ours. */
    fun parseDescriptor(json: String, expectedSha256: String): String? = try {
        val o = JsonParser.parseString(json).asJsonObject
        val url = o.get("url")?.asString
        val sha = o.get("sha256")?.asString
        if (url != null && url.startsWith("https://") && (sha == null || sha.equals(expectedSha256, true))) url else null
    } catch (_: Exception) {
        null
    }

    fun upload(context: Context, image: PreparedImage, servers: List<String>, pubkey: String, privateKey: String): UploadResult =
        uploadWithClient(
            image = image,
            servers = servers,
            pubkey = pubkey,
            privateKey = privateKey,
            client = OkHttpProvider.httpClient().newBuilder().callTimeout(60, TimeUnit.SECONDS).build()
        )

    internal fun uploadWithClient(
        image: PreparedImage,
        servers: List<String>,
        pubkey: String,
        privateKey: String,
        client: OkHttpClient,
        nowSeconds: Int = (System.currentTimeMillis() / 1000).toInt()
    ): UploadResult {
        if (servers.isEmpty()) return UploadResult.Failed("No server")
        val auth = BlossomAuth.header(BlossomAuth.uploadEvent(pubkey, privateKey, image.sha256, nowSeconds))
        val ext = extensionForMime(image.mime)
        var lastReason = "No server answered"
        for (server in servers) {
            val base = BlossomServers.normalize(server)
            if (base == null) {
                lastReason = "Unsupported server"
                continue
            }
            val cacheKey = "$base|${image.sha256.lowercase()}"
            try {
                val req = Request.Builder()
                    .url("$base/upload")
                    .header("Authorization", auth)
                    .header("X-SHA-256", image.sha256)
                    .put(image.bytes.toRequestBody(image.mime.toMediaType()))
                    .build()
                client.newCall(req).execute().use { resp ->
                    val body = resp.body.string()
                    if (resp.isSuccessful) {
                        val url = parseDescriptor(body, image.sha256)
                        if (url != null) {
                            cacheUploadedUrl(cacheKey, url)
                            return UploadResult.Ok(url, image.sha256)
                        }
                        lastReason = "Unexpected answer"
                    } else {
                        if (resp.code == 409) {
                            val existingFromBody = parseDescriptor(body, image.sha256)
                            if (existingFromBody != null) {
                                cacheUploadedUrl(cacheKey, existingFromBody)
                                return UploadResult.Ok(existingFromBody, image.sha256)
                            }
                        }
                        val cachedUrl = uploadedUrlCache[cacheKey]
                        val probeCandidates = when {
                            resp.code == 409 || resp.code == 400 || resp.code == 422 ->
                                listOfNotNull(
                                    cachedUrl,
                                    "$base/${image.sha256}$ext",
                                    "$base/${image.sha256}"
                                ).distinct()
                            cachedUrl != null -> listOf(cachedUrl)
                            else -> emptyList()
                        }
                        val existingUrl = if (probeCandidates.isNotEmpty()) {
                            probeExistingBlob(client, probeCandidates)
                        } else {
                            null
                        }
                        if (existingUrl != null) {
                            cacheUploadedUrl(cacheKey, existingUrl)
                            return UploadResult.Ok(existingUrl, image.sha256)
                        }
                        lastReason = "Server said ${resp.code}"
                    }
                }
            } catch (e: Exception) {
                lastReason = "Could not reach the server"
            }
        }
        return UploadResult.Failed(lastReason)
    }
}

/**
 * Uploads [image] with a fresh throwaway keypair per call and [BlossomServers.chooseWithDefaultFallback]
 * so private chat photos cannot be listed under the user's real pubkey and still succeed if a
 * pubkey-gated personal server rejects the throwaway key.
 */
internal fun uploadWithThrowawayKey(
    image: PreparedImage,
    userServers: List<String>,
    generateKeyPair: () -> Pair<String, String> = NostrCrypto::generateKeyPair,
    upload: (PreparedImage, List<String>, String, String) -> UploadResult
): UploadResult {
    val servers = BlossomServers.chooseWithDefaultFallback(userServers)
    val (ephemeralPriv, ephemeralPub) = generateKeyPair()
    return upload(image, servers, ephemeralPub, ephemeralPriv)
}

/**
 * Uploads [image] with the account's real keypair and [BlossomServers.choose] so public profile
 * avatars stay associated with the user's pubkey.
 */
internal fun uploadWithAccountKey(
    image: PreparedImage,
    userServers: List<String>,
    pubkey: String,
    privateKey: String,
    upload: (PreparedImage, List<String>, String, String) -> UploadResult
): UploadResult {
    val servers = BlossomServers.choose(userServers)
    return upload(image, servers, pubkey, privateKey)
}
