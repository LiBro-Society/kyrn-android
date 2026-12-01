package com.bitchat.android.feed.media

import android.content.Context
import coil.ImageLoader
import coil.disk.DiskCache
import coil.memory.MemoryCache
import com.bitchat.android.net.OkHttpProvider
import okhttp3.Call
import okhttp3.Interceptor
import okhttp3.MediaType
import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.ResponseBody
import okio.Buffer
import okio.BufferedSource
import okio.ForwardingSource
import okio.Source
import okio.buffer
import java.io.File
import java.io.IOException

/**
 * Builds the app's Coil [ImageLoader]. Every request goes through [OkHttpProvider], read again for
 * each request, so Tor applies as soon as it is switched on. Pictures larger than
 * [PicturePolicy.MAX_BYTES] are refused, there is a memory and a disk cache, and Coil decodes at
 * display size.
 */
object PictureLoader {
    @Volatile
    private var loader: ImageLoader? = null

    private val clientLock = Any()
    @Volatile
    private var cachedBaseClient: OkHttpClient? = null
    @Volatile
    private var cachedSizedClient: OkHttpClient? = null

    private fun sizedClient(): OkHttpClient {
        val base = OkHttpProvider.httpClient()
        val currentBase = cachedBaseClient
        val currentSized = cachedSizedClient
        if (currentBase === base && currentSized != null) return currentSized
        return synchronized(clientLock) {
            val b = OkHttpProvider.httpClient()
            val cb = cachedBaseClient
            val cs = cachedSizedClient
            if (cb === b && cs != null) cs
            else b.newBuilder()
                .addNetworkInterceptor(SizeLimitInterceptor(PicturePolicy.MAX_BYTES))
                .build()
                .also {
                    cachedBaseClient = b
                    cachedSizedClient = it
                }
        }
    }

    fun get(context: Context): ImageLoader {
        loader?.let { return it }
        return synchronized(this) {
            loader ?: build(context.applicationContext).also { loader = it }
        }
    }

    private fun build(app: Context): ImageLoader =
        ImageLoader.Builder(app)
            .callFactory {
                Call.Factory { request ->
                    sizedClient().newCall(request)
                }
            }
            .memoryCache { MemoryCache.Builder(app).maxSizePercent(0.15).build() }
            .diskCache {
                DiskCache.Builder()
                    .directory(File(app.cacheDir, "pictures"))
                    .maxSizeBytes(100L * 1024 * 1024)
                    .build()
            }
            .respectCacheHeaders(false) // pictures are content-addressed enough; keep them
            .crossfade(true)
            .build()

    /** Drops cached pictures (panic wipe). */
    fun clear(context: Context) {
        val l = loader
        try {
            l?.memoryCache?.clear()
            l?.diskCache?.clear()
        } catch (_: Exception) {
        }
        try {
            File(context.applicationContext.cacheDir, "pictures").deleteRecursively()
        } catch (_: Exception) {
        }
        try {
            File(context.applicationContext.cacheDir, "videos").deleteRecursively()
        } catch (_: Exception) {
        }
        try {
            VideoThumbnails.clear(context)
        } catch (_: Exception) {
        }
    }
}

/** Refuses a response whose declared length is over [cap], and cuts off a body that grows past it. */
internal class SizeLimitInterceptor(private val cap: Long) : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val response = chain.proceed(chain.request())
        val body = response.body
        if (!PicturePolicy.declaredLengthAllowed(body.contentLength(), cap)) {
            response.close()
            throw IOException("Picture too large")
        }
        return response.newBuilder().body(LimitedBody(body, cap)).build()
    }
}

private class LimitedBody(private val delegate: ResponseBody, private val cap: Long) : ResponseBody() {
    override fun contentType(): MediaType? = delegate.contentType()
    override fun contentLength(): Long = delegate.contentLength()

    override fun source(): BufferedSource {
        val upstream = delegate.source()
        return object : ForwardingSource(upstream as Source) {
            private var total = 0L
            override fun read(sink: Buffer, byteCount: Long): Long {
                val n = super.read(sink, byteCount)
                if (n > 0) {
                    total += n
                    if (total > cap) throw IOException("Picture too large")
                }
                return n
            }
        }.buffer()
    }
}
