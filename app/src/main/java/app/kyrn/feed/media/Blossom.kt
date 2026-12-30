package app.kyrn.feed.media

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import androidx.exifinterface.media.ExifInterface
import app.kyrn.net.HttpClientProvider
import app.kyrn.nostr.NostrKeyCrypto
import app.kyrn.nostr.NostrEvent
import com.google.gson.Gson
import com.google.gson.JsonParser
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okio.buffer
import kotlinx.coroutines.suspendCancellableCoroutine
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume

object BlossomServers {
    val DEFAULTS: List<String> = listOf(
        "https://blossom.nostr.build",
        "https://24242.io"
    )

    fun choose(userList: List<String>): List<String> {
        val cleaned = userList.mapNotNull(::normalize).distinct()
        return cleaned.ifEmpty { DEFAULTS }
    }

    fun chooseWithDefaultFallback(userList: List<String>): List<String> =
        (userList.mapNotNull(::normalize) + DEFAULTS).distinct()

    fun normalize(raw: String): String? {
        val t = raw.trim().trimEnd('/')
        if (t.length > 200 || !t.startsWith("https://", ignoreCase = true)) return null
        if (t.any { it.isWhitespace() || Character.isISOControl(it) || Character.getType(it) == Character.FORMAT.toInt() }) {
            return null
        }
        val authorityRaw = t.substring(8).substringBefore('/').substringBefore('?').substringBefore('#')
        if (authorityRaw.isEmpty() || authorityRaw.contains('@')) return null
        if (authorityRaw.contains('[') || authorityRaw.contains(']')) {
            if (!authorityRaw.startsWith("[")) return null
            val closeIdx = authorityRaw.indexOf(']')
            if (closeIdx <= 1) return null
            val afterBracket = authorityRaw.substring(closeIdx + 1)
            if (afterBracket.isNotEmpty()) {
                if (!afterBracket.startsWith(":")) return null
                val portStr = afterBracket.substring(1)
                val port = portStr.toIntOrNull() ?: return null
                if (port !in 1..65535) return null
            }
            val bracketHost = authorityRaw.substring(1, closeIdx)
            if (parseIpv6BytesOrNull(bracketHost) == null) return null
        }
        val parsed = t.toHttpUrlOrNull() ?: return null
        if (parsed.scheme != "https") return null
        if (parsed.username.isNotEmpty() || parsed.password.isNotEmpty()) return null
        if (parsed.encodedPath != "/" || parsed.query != null || parsed.fragment != null) return null

        val host = parsed.host.lowercase()
        if (host.isEmpty() || host == "localhost" ||
            host.endsWith(".local") || host.endsWith(".localhost") ||
            host.endsWith(".internal") || host.endsWith(".lan") ||
            host.endsWith(".home.arpa") || host.endsWith(".localdomain")
        ) return null

        val ipBytes = parseNumericIpBytesOrNull(host)
        if (ipBytes != null) {
            val addr = runCatching { java.net.InetAddress.getByAddress(ipBytes) }.getOrNull() ?: return null
            if (!app.kyrn.net.PublicOnlyDns.isPublic(addr)) return null
        } else {
            if (host.contains(':') || !host.contains('.')) return null
            val labels = host.split('.')
            val allNumericLabels = labels.all { lbl ->
                lbl.isNotEmpty() && (
                    lbl.all { it.isDigit() } ||
                        (lbl.startsWith("0x") && lbl.length > 2 && lbl.substring(2).all { it in '0'..'9' || it in 'a'..'f' })
                    )
            }
            if (allNumericLabels) return null
        }

        val formattedHost = if (host.contains(':')) "[$host]" else host
        return if (parsed.port == 443) "https://$formattedHost" else "https://$formattedHost:${parsed.port}"
    }

    internal fun parseNumericIpBytesOrNull(host: String): ByteArray? =
        parseIpv4BytesOrNull(host) ?: parseIpv6BytesOrNull(host)

    private fun parseIpv4BytesOrNull(host: String): ByteArray? {
        val parts = host.split('.')
        if (parts.size != 4) return null
        val out = ByteArray(4)
        for (i in 0..3) {
            val p = parts[i]
            if (p.isEmpty() || p.length > 3 || !p.all { it.isDigit() }) return null
            if (p.length > 1 && p[0] == '0') return null
            val v = p.toIntOrNull() ?: return null
            if (v !in 0..255) return null
            out[i] = v.toByte()
        }
        return out
    }

    private fun parseIpv6BytesOrNull(raw: String): ByteArray? {
        val s = raw.lowercase()
        if (s.isEmpty() || !s.contains(':') || s.contains('%') || s.contains(":::")) return null
        val doubleColonIdx = s.indexOf("::")
        if (doubleColonIdx >= 0 && s.indexOf("::", doubleColonIdx + 2) >= 0) return null

        val headGroups = ArrayList<Int>(8)
        val tailGroups = ArrayList<Int>(8)

        fun parseSegment(seg: String, target: MutableList<Int>, allowTrailingIpv4: Boolean): Boolean {
            if (seg.isEmpty()) return true
            val parts = seg.split(':')
            for (idx in parts.indices) {
                val part = parts[idx]
                if (part.isEmpty()) return false
                if (part.contains('.')) {
                    if (!allowTrailingIpv4 || idx != parts.lastIndex) return false
                    val v4 = parseIpv4BytesOrNull(part) ?: return false
                    target.add(((v4[0].toInt() and 0xFF) shl 8) or (v4[1].toInt() and 0xFF))
                    target.add(((v4[2].toInt() and 0xFF) shl 8) or (v4[3].toInt() and 0xFF))
                } else {
                    if (part.length > 4 || !part.all { it in '0'..'9' || it in 'a'..'f' }) return false
                    target.add(part.toInt(16))
                }
            }
            return true
        }

        if (doubleColonIdx >= 0) {
            val head = s.substring(0, doubleColonIdx)
            val tail = s.substring(doubleColonIdx + 2)
            if (!parseSegment(head, headGroups, allowTrailingIpv4 = false)) return null
            if (!parseSegment(tail, tailGroups, allowTrailingIpv4 = true)) return null
            val missing = 8 - (headGroups.size + tailGroups.size)
            if (missing < 1) return null
            val out = ByteArray(16)
            var pos = 0
            for (g in headGroups) {
                out[pos++] = (g ushr 8).toByte()
                out[pos++] = (g and 0xFF).toByte()
            }
            pos += missing * 2
            for (g in tailGroups) {
                out[pos++] = (g ushr 8).toByte()
                out[pos++] = (g and 0xFF).toByte()
            }
            return out
        } else {
            if (!parseSegment(s, headGroups, allowTrailingIpv4 = true)) return null
            if (headGroups.size != 8) return null
            val out = ByteArray(16)
            var pos = 0
            for (g in headGroups) {
                out[pos++] = (g ushr 8).toByte()
                out[pos++] = (g and 0xFF).toByte()
            }
            return out
        }
    }

    fun fromServerListTags(tags: List<List<String>>): List<String> =
        tags.filter { it.size >= 2 && it[0] == "server" }.map { it[1] }
}

object ImagePlan {
    const val MAX_EDGE = 2048

    fun targetSize(width: Int, height: Int, maxEdge: Int = MAX_EDGE): Pair<Int, Int> {
        require(width > 0 && height > 0)
        val longest = maxOf(width, height)
        if (longest <= maxEdge) return width to height
        val scale = maxEdge.toDouble() / longest
        return maxOf(1, Math.round(width * scale).toInt()) to maxOf(1, Math.round(height * scale).toInt())
    }

    fun rotationDegrees(exifOrientation: Int): Int = when (exifOrientation) {
        ExifInterface.ORIENTATION_ROTATE_90, ExifInterface.ORIENTATION_TRANSPOSE -> 90
        ExifInterface.ORIENTATION_ROTATE_180, ExifInterface.ORIENTATION_FLIP_VERTICAL -> 180
        ExifInterface.ORIENTATION_ROTATE_270, ExifInterface.ORIENTATION_TRANSVERSE -> 270
        else -> 0
    }
}

class PreparedImage(val bytes: ByteArray, val mime: String, val sha256: String)

class PreparedMediaFile(
    val file: File,
    val mime: String,
    val sha256: String,
    val sizeBytes: Long,
    val durationSeconds: Int? = null,
    val width: Int? = null,
    val height: Int? = null,
    val posterJpeg: PreparedImage? = null
)

object ExifStripper {
    fun prepare(original: ByteArray): PreparedImage? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(original, 0, original.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        val isPng = bounds.outMimeType == "image/png"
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

    fun sha256Hex(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(64 * 1024)
        FileInputStream(file).use { input ->
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                if (n > 0) digest.update(buf, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}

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

sealed class UploadResult {
    class Ok(val url: String, val sha256: String) : UploadResult()
    class Failed(val reason: String) : UploadResult()
}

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

    internal fun extensionForMime(mime: String): String = when (mime.trim().lowercase()) {
        "image/png" -> ".png"
        "image/webp" -> ".webp"
        "image/gif" -> ".gif"
        "video/mp4" -> ".mp4"
        "video/quicktime" -> ".mov"
        "video/webm" -> ".webm"
        "video/x-m4v" -> ".m4v"
        else -> if (mime.trim().startsWith("video/", ignoreCase = true)) ".mp4" else ".jpg"
    }

    private const val MAX_DESCRIPTOR_URL_CHARS = 512

    internal fun validateUploadedUrl(raw: String?): String? {
        val url = raw ?: return null
        if (url.isEmpty() || url.length > MAX_DESCRIPTOR_URL_CHARS) return null
        if (url.any { it.isWhitespace() || Character.isISOControl(it) || Character.getType(it) == Character.FORMAT.toInt() }) {
            return null
        }
        if (!url.startsWith("https://", ignoreCase = true)) return null
        val parsed = url.toHttpUrlOrNull() ?: return null
        if (parsed.scheme != "https") return null
        if (parsed.username.isNotEmpty() || parsed.password.isNotEmpty() || parsed.fragment != null) return null
        val formattedHost = if (parsed.host.contains(':')) "[${parsed.host}]" else parsed.host
        val authority = if (parsed.port == 443) "https://$formattedHost" else "https://$formattedHost:${parsed.port}"
        if (BlossomServers.normalize(authority) == null) return null
        return url
    }

    private fun probeExistingBlob(
        client: OkHttpClient,
        candidates: List<String>,
        expectedMimePrefix: String? = null
    ): String? {
        for (candidate in candidates) {
            if (validateUploadedUrl(candidate) == null) continue
            try {
                val headReq = Request.Builder().url(candidate).head().build()
                client.newCall(headReq).execute().use { headResp ->
                    if (headResp.isSuccessful) {
                        val contentType = headResp.header("Content-Type")?.trim()?.lowercase()
                        if (expectedMimePrefix != null && (
                                contentType.isNullOrEmpty() ||
                                    (!contentType.startsWith(expectedMimePrefix) &&
                                        !contentType.startsWith("application/octet-stream"))
                            )
                        ) {
                            continue
                        }
                        val finalUrl = validateUploadedUrl(headResp.request.url.toString())
                        if (finalUrl != null) return finalUrl
                    }
                }
            } catch (_: Exception) {
            }
        }
        return null
    }

    private suspend fun probeExistingBlobSuspend(
        client: OkHttpClient,
        candidates: List<String>,
        expectedMimePrefix: String? = null
    ): String? {
        for (candidate in candidates) {
            if (validateUploadedUrl(candidate) == null) continue
            val headReq = Request.Builder().url(candidate).head().build()
            val headOutcome = executeCancellable(client, headReq) ?: continue
            val matchedUrl = headOutcome.use { headResp ->
                if (!headResp.isSuccessful) return@use null
                val contentType = headResp.header("Content-Type")?.trim()?.lowercase()
                if (expectedMimePrefix != null && (
                        contentType.isNullOrEmpty() ||
                            (!contentType.startsWith(expectedMimePrefix) &&
                                !contentType.startsWith("application/octet-stream"))
                    )
                ) {
                    return@use null
                }
                validateUploadedUrl(headResp.request.url.toString())
            }
            if (matchedUrl != null) return matchedUrl
        }
        return null
    }

    fun parseDescriptor(json: String, expectedSha256: String): String? = try {
        val o = JsonParser.parseString(json).asJsonObject
        val url = validateUploadedUrl(o.get("url")?.asString)
        val sha = o.get("sha256")?.asString
        if (url != null && sha != null && sha.equals(expectedSha256, ignoreCase = true)) url else null
    } catch (_: Exception) {
        null
    }

    fun upload(context: Context, image: PreparedImage, servers: List<String>, pubkey: String, privateKey: String): UploadResult =
        uploadWithClient(
            image = image,
            servers = servers,
            pubkey = pubkey,
            privateKey = privateKey,
            client = HttpClientProvider.httpClient().newBuilder()
                .callTimeout(60, TimeUnit.SECONDS)
                .followRedirects(false)
                .followSslRedirects(false)
                .build()
        )

    fun uploadFile(
        context: Context,
        media: PreparedMediaFile,
        servers: List<String>,
        pubkey: String,
        privateKey: String,
        onProgress: ((Int?) -> Unit)? = null
    ): UploadResult = uploadFileWithClient(
        media = media,
        servers = servers,
        pubkey = pubkey,
        privateKey = privateKey,
        client = HttpClientProvider.httpClient().newBuilder()
            .callTimeout(180, TimeUnit.SECONDS)
            .writeTimeout(180, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .build(),
        onProgress = onProgress
    )

    suspend fun uploadFileSuspend(
        context: Context,
        media: PreparedMediaFile,
        servers: List<String>,
        pubkey: String,
        privateKey: String,
        onProgress: ((Int?) -> Unit)? = null
    ): UploadResult = uploadFileSuspendWithClient(
        media = media,
        servers = servers,
        pubkey = pubkey,
        privateKey = privateKey,
        client = HttpClientProvider.httpClient().newBuilder()
            .callTimeout(180, TimeUnit.SECONDS)
            .writeTimeout(180, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .build(),
        onProgress = onProgress
    )

    internal suspend fun uploadFileSuspendWithClient(
        media: PreparedMediaFile,
        servers: List<String>,
        pubkey: String,
        privateKey: String,
        client: OkHttpClient,
        nowSeconds: Int = (System.currentTimeMillis() / 1000).toInt(),
        onProgress: ((Int?) -> Unit)? = null
    ): UploadResult {
        if (!media.file.isFile || media.file.length() <= 0L) {
            return UploadResult.Failed("Media file unavailable")
        }
        if (servers.isEmpty()) return UploadResult.Failed("No server")
        val auth = BlossomAuth.header(BlossomAuth.uploadEvent(pubkey, privateKey, media.sha256, nowSeconds))
        val ext = extensionForMime(media.mime)
        val expectedPrefix = media.mime.trim().lowercase().substringBefore('/').takeIf { it.isNotEmpty() }?.let { "$it/" }
        var lastReason = "No server answered"
        for ((index, server) in servers.withIndex()) {
            if (index > 0) onProgress?.invoke(null)
            val base = BlossomServers.normalize(server)
            if (base == null) {
                lastReason = "Unsupported server"
                continue
            }
            val cacheKey = "$base|${media.sha256.lowercase()}"
            val baseBody = media.file.asRequestBody(media.mime.toMediaType())
            val reqBody = if (onProgress != null) ProgressRequestBody(baseBody) { onProgress(it) } else baseBody
            val req = Request.Builder()
                .url("$base/upload")
                .header("Authorization", auth)
                .header("X-SHA-256", media.sha256)
                .put(reqBody)
                .build()
            val outcome = executeCancellable(client, req)
            if (outcome == null) {
                lastReason = "Could not reach the server"
                continue
            }
            val (respCode, respSuccessful, body) = outcome.use { resp ->
                Triple(resp.code, resp.isSuccessful, readBoundedBody(resp.body, MAX_UPLOAD_DESCRIPTOR_BYTES))
            }
            if (body == null) {
                lastReason = "Response too large"
                continue
            }
            if (respSuccessful) {
                val url = parseDescriptor(body, media.sha256)
                if (url != null) {
                    cacheUploadedUrl(cacheKey, url)
                    return UploadResult.Ok(url, media.sha256)
                }
                lastReason = "Unexpected answer"
            } else {
                if (respCode == 409) {
                    val existingFromBody = parseDescriptor(body, media.sha256)
                    if (existingFromBody != null) {
                        cacheUploadedUrl(cacheKey, existingFromBody)
                        return UploadResult.Ok(existingFromBody, media.sha256)
                    }
                }
                val cachedUrl = uploadedUrlCache[cacheKey]
                val probeCandidates = when {
                    respCode == 409 || respCode == 400 || respCode == 422 ->
                        listOfNotNull(
                            cachedUrl,
                            "$base/${media.sha256}$ext",
                            "$base/${media.sha256}"
                        ).distinct()
                    cachedUrl != null -> listOf(cachedUrl)
                    else -> emptyList()
                }
                val existingUrl = if (probeCandidates.isNotEmpty()) {
                    probeExistingBlobSuspend(client, probeCandidates, expectedPrefix)
                } else {
                    null
                }
                if (existingUrl != null) {
                    cacheUploadedUrl(cacheKey, existingUrl)
                    return UploadResult.Ok(existingUrl, media.sha256)
                }
                lastReason = "Server said $respCode"
            }
        }
        return UploadResult.Failed(lastReason)
    }

    private suspend fun executeCancellable(client: OkHttpClient, req: Request): Response? =
        suspendCancellableCoroutine { cont ->
            val call = client.newCall(req)
            cont.invokeOnCancellation { runCatching { call.cancel() } }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (cont.isActive) cont.resume(null)
                }

                override fun onResponse(call: Call, response: Response) {
                    if (cont.isActive) {
                        cont.resume(response)
                    } else {
                        runCatching { response.close() }
                    }
                }
            })
        }

    internal fun uploadWithClient(
        image: PreparedImage,
        servers: List<String>,
        pubkey: String,
        privateKey: String,
        client: OkHttpClient,
        nowSeconds: Int = (System.currentTimeMillis() / 1000).toInt()
    ): UploadResult = uploadBodyWithClient(
        bodyFactory = { image.bytes.toRequestBody(image.mime.toMediaType()) },
        mime = image.mime,
        sha256 = image.sha256,
        servers = servers,
        pubkey = pubkey,
        privateKey = privateKey,
        client = client,
        nowSeconds = nowSeconds
    )

    internal fun uploadFileWithClient(
        media: PreparedMediaFile,
        servers: List<String>,
        pubkey: String,
        privateKey: String,
        client: OkHttpClient,
        nowSeconds: Int = (System.currentTimeMillis() / 1000).toInt(),
        onProgress: ((Int?) -> Unit)? = null
    ): UploadResult {
        if (!media.file.isFile || media.file.length() <= 0L) {
            return UploadResult.Failed("Media file unavailable")
        }
        return uploadBodyWithClient(
            bodyFactory = {
                val baseBody = media.file.asRequestBody(media.mime.toMediaType())
                if (onProgress != null) ProgressRequestBody(baseBody) { onProgress(it) } else baseBody
            },
            mime = media.mime,
            sha256 = media.sha256,
            servers = servers,
            pubkey = pubkey,
            privateKey = privateKey,
            client = client,
            nowSeconds = nowSeconds,
            onRetryNextServer = { onProgress?.invoke(null) }
        )
    }

    private class ProgressRequestBody(
        private val delegate: RequestBody,
        private val onProgress: (Int) -> Unit
    ) : RequestBody() {
        override fun contentType() = delegate.contentType()
        override fun contentLength() = delegate.contentLength()
        override fun writeTo(sink: okio.BufferedSink) {
            val total = contentLength()
            var written = 0L
            var lastPct = -1
            val countingSink = object : okio.ForwardingSink(sink) {
                override fun write(source: okio.Buffer, byteCount: Long) {
                    super.write(source, byteCount)
                    written += byteCount
                    if (total > 0L) {
                        val pct = ((written * 100L) / total).toInt().coerceIn(0, 100)
                        if (pct != lastPct) {
                            lastPct = pct
                            onProgress(pct)
                        }
                    }
                }
            }
            val wrapped = countingSink.buffer()
            delegate.writeTo(wrapped)
            wrapped.flush()
        }
    }

    private fun uploadBodyWithClient(
        bodyFactory: () -> RequestBody,
        mime: String,
        sha256: String,
        servers: List<String>,
        pubkey: String,
        privateKey: String,
        client: OkHttpClient,
        nowSeconds: Int,
        onRetryNextServer: (() -> Unit)? = null
    ): UploadResult {
        if (servers.isEmpty()) return UploadResult.Failed("No server")
        val auth = BlossomAuth.header(BlossomAuth.uploadEvent(pubkey, privateKey, sha256, nowSeconds))
        val ext = extensionForMime(mime)
        val expectedPrefix = mime.trim().lowercase().substringBefore('/').takeIf { it.isNotEmpty() }?.let { "$it/" }
        var lastReason = "No server answered"
        for ((index, server) in servers.withIndex()) {
            if (index > 0) onRetryNextServer?.invoke()
            val base = BlossomServers.normalize(server)
            if (base == null) {
                lastReason = "Unsupported server"
                continue
            }
            val cacheKey = "$base|${sha256.lowercase()}"
            try {
                val req = Request.Builder()
                    .url("$base/upload")
                    .header("Authorization", auth)
                    .header("X-SHA-256", sha256)
                    .put(bodyFactory())
                    .build()
                client.newCall(req).execute().use { resp ->
                    val body = readBoundedBody(resp.body, MAX_UPLOAD_DESCRIPTOR_BYTES)
                    if (body == null) {
                        lastReason = "Response too large"
                        continue
                    }
                    if (resp.isSuccessful) {
                        val url = parseDescriptor(body, sha256)
                        if (url != null) {
                            cacheUploadedUrl(cacheKey, url)
                            return UploadResult.Ok(url, sha256)
                        }
                        lastReason = "Unexpected answer"
                    } else {
                        if (resp.code == 409) {
                            val existingFromBody = parseDescriptor(body, sha256)
                            if (existingFromBody != null) {
                                cacheUploadedUrl(cacheKey, existingFromBody)
                                return UploadResult.Ok(existingFromBody, sha256)
                            }
                        }
                        val cachedUrl = uploadedUrlCache[cacheKey]
                        val probeCandidates = when {
                            resp.code == 409 || resp.code == 400 || resp.code == 422 ->
                                listOfNotNull(
                                    cachedUrl,
                                    "$base/${sha256}$ext",
                                    "$base/${sha256}"
                                ).distinct()
                            cachedUrl != null -> listOf(cachedUrl)
                            else -> emptyList()
                        }
                        val existingUrl = if (probeCandidates.isNotEmpty()) {
                            probeExistingBlob(client, probeCandidates, expectedPrefix)
                        } else {
                            null
                        }
                        if (existingUrl != null) {
                            cacheUploadedUrl(cacheKey, existingUrl)
                            return UploadResult.Ok(existingUrl, sha256)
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

    private const val MAX_UPLOAD_DESCRIPTOR_BYTES = 64 * 1024

    private fun readBoundedBody(body: okhttp3.ResponseBody, maxBytes: Int): String? {
        val source = body.source()
        val buf = okio.Buffer()
        var total = 0L
        while (total <= maxBytes.toLong()) {
            val read = source.read(buf, 8192L)
            if (read < 0L) break
            total += read
            if (total > maxBytes.toLong()) return null
        }
        return buf.readUtf8()
    }
}

internal fun uploadWithThrowawayKey(
    image: PreparedImage,
    userServers: List<String>,
    generateKeyPair: () -> Pair<String, String> = NostrKeyCrypto::generateKeyPair,
    upload: (PreparedImage, List<String>, String, String) -> UploadResult
): UploadResult {
    val servers = BlossomServers.chooseWithDefaultFallback(userServers)
    val (ephemeralPriv, ephemeralPub) = generateKeyPair()
    return upload(image, servers, ephemeralPub, ephemeralPriv)
}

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

internal suspend fun uploadFileWithThrowawayKey(
    media: PreparedMediaFile,
    userServers: List<String>,
    generateKeyPair: () -> Pair<String, String> = NostrKeyCrypto::generateKeyPair,
    upload: suspend (PreparedMediaFile, List<String>, String, String) -> UploadResult
): UploadResult {
    val servers = BlossomServers.chooseWithDefaultFallback(userServers)
    val (ephemeralPriv, ephemeralPub) = generateKeyPair()
    return upload(media, servers, ephemeralPub, ephemeralPriv)
}
