package app.kyrn.feed

import android.os.SystemClock
import app.kyrn.net.HttpClientProvider
import com.google.gson.Strictness
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.ByteArrayOutputStream
import java.io.StringReader
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

data class ParsedNip05(
    val localPart: String,
    val domain: String
) {
    val canonical: String get() = "$localPart@$domain"

    val displayLabel: String get() = if (localPart == "_") domain else canonical
}

object Nip05Verifier {
    internal const val MAX_IDENTIFIER_CHARS = 256
    internal const val MAX_LOCAL_CHARS = 64
    internal const val MAX_DOMAIN_CHARS = 253
    internal const val MAX_LABEL_CHARS = 63
    internal const val MAX_RESPONSE_BYTES = 64 * 1024
    internal const val MAX_CACHE_ENTRIES = 128
    internal const val POSITIVE_TTL_MS = 15L * 60L * 1000L
    internal const val NEGATIVE_TTL_MS = 2L * 60L * 1000L

    private val LOCAL_REGEX = Regex("^[a-z0-9._-]{1,64}$")
    private val LABEL_REGEX = Regex("^[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?$")
    private val NUMERIC_OR_HEX_LABEL_REGEX = Regex("^(?:[0-9]+|0x[0-9a-f]+)$")
    private val HEX_64_REGEX = Regex("^[0-9a-fA-F]{64}$")

    private val RESERVED_SUFFIXES = listOf(".local", ".internal", ".localhost", ".arpa")

    private data class CacheKey(
        val pubkeyHex: String,
        val canonicalNip05: String,
        val route: HttpClientProvider.Route
    )

    private data class CacheEntry(
        val verifiedLabel: String?,
        val expiresAtMs: Long
    )

    private val cacheLock = Any()
    private val cacheEpoch = AtomicLong(0L)
    private val cache = object : LinkedHashMap<CacheKey, CacheEntry>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<CacheKey, CacheEntry>?): Boolean =
            size > MAX_CACHE_ENTRIES
    }

    @Volatile
    private var cachedClientPair: Pair<OkHttpClient, OkHttpClient>? = null

    fun parse(raw: String?): ParsedNip05? {
        if (raw == null) return null
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || trimmed.length > MAX_IDENTIFIER_CHARS) return null
        val at = trimmed.indexOf('@')
        if (at <= 0 || at != trimmed.lastIndexOf('@') || at == trimmed.lastIndex) return null

        val local = trimmed.substring(0, at).lowercase()
        val domain = trimmed.substring(at + 1).lowercase()

        if (local.length !in 1..MAX_LOCAL_CHARS || !LOCAL_REGEX.matches(local)) return null
        if (domain.length !in 3..MAX_DOMAIN_CHARS) return null
        if (domain == "localhost" || RESERVED_SUFFIXES.any { domain.endsWith(it) }) return null

        val labels = domain.split('.')
        if (labels.size < 2) return null
        for (label in labels) {
            if (label.length !in 1..MAX_LABEL_CHARS || !LABEL_REGEX.matches(label)) return null
        }
        val tld = labels.last()
        if (tld.length < 2 || tld.all { it.isDigit() }) return null
        if (labels.all { NUMERIC_OR_HEX_LABEL_REGEX.matches(it) }) return null

        return ParsedNip05(localPart = local, domain = domain)
    }

    internal fun parseResponse(json: String, localPart: String, expectedPubkeyHex: String): Boolean {
        if (json.isEmpty() || json.length > MAX_RESPONSE_BYTES) return false
        if (!HEX_64_REGEX.matches(expectedPubkeyHex)) return false
        val expectedLower = expectedPubkeyHex.lowercase()
        val targetLocal = localPart.lowercase()
        if (targetLocal.isEmpty() || !LOCAL_REGEX.matches(targetLocal)) return false

        return try {
            val reader = JsonReader(StringReader(json)).apply { strictness = Strictness.STRICT }
            if (reader.peek() != JsonToken.BEGIN_OBJECT) return false
            reader.beginObject()
            val topSeen = HashSet<String>()
            var matchedPubkey: String? = null
            var foundNames = false
            while (reader.hasNext()) {
                val key = reader.nextName()
                if (!topSeen.add(key)) return false
                if (key == "names") {
                    foundNames = true
                    if (reader.peek() != JsonToken.BEGIN_OBJECT) return false
                    reader.beginObject()
                    val namesSeen = HashSet<String>()
                    while (reader.hasNext()) {
                        val nameKey = reader.nextName()
                        if (!namesSeen.add(nameKey)) return false
                        if (nameKey.equals(targetLocal, ignoreCase = true)) {
                            if (reader.peek() != JsonToken.STRING) return false
                            val candidate = reader.nextString().trim()
                            if (!HEX_64_REGEX.matches(candidate)) return false
                            val candidateLower = candidate.lowercase()
                            if (matchedPubkey != null && matchedPubkey != candidateLower) return false
                            matchedPubkey = candidateLower
                        } else {
                            if (!skipStrictValue(reader, 3)) return false
                        }
                    }
                    reader.endObject()
                } else {
                    if (!skipStrictValue(reader, 2)) return false
                }
            }
            reader.endObject()
            if (reader.peek() != JsonToken.END_DOCUMENT) return false
            foundNames && matchedPubkey == expectedLower
        } catch (_: Throwable) {
            false
        }
    }

    private const val MAX_JSON_DEPTH = 8

    private fun skipStrictValue(reader: JsonReader, depth: Int): Boolean {
        if (depth > MAX_JSON_DEPTH) return false
        return when (reader.peek()) {
            JsonToken.BEGIN_OBJECT -> {
                reader.beginObject()
                val seen = HashSet<String>()
                while (reader.hasNext()) {
                    val k = reader.nextName()
                    if (!seen.add(k)) return false
                    if (!skipStrictValue(reader, depth + 1)) return false
                }
                reader.endObject()
                true
            }
            JsonToken.BEGIN_ARRAY -> {
                reader.beginArray()
                while (reader.hasNext()) {
                    if (!skipStrictValue(reader, depth + 1)) return false
                }
                reader.endArray()
                true
            }
            JsonToken.STRING -> { reader.nextString(); true }
            JsonToken.NUMBER -> { reader.nextString(); true }
            JsonToken.BOOLEAN -> { reader.nextBoolean(); true }
            JsonToken.NULL -> { reader.nextNull(); true }
            else -> false
        }
    }

    internal fun buildUrl(parsed: ParsedNip05): HttpUrl =
        HttpUrl.Builder()
            .scheme("https")
            .host(parsed.domain)
            .addPathSegments(".well-known/nostr.json")
            .addQueryParameter("name", parsed.localPart)
            .build()

    fun peekVerified(
        pubkeyHex: String?,
        rawNip05: String?,
        nowMs: Long = defaultClockMs()
    ): String? {
        val pub = pubkeyHex?.trim()?.lowercase()?.takeIf { HEX_64_REGEX.matches(it) } ?: return null
        val parsed = parse(rawNip05) ?: return null
        val route = currentRouteOrNull() ?: return null
        val key = CacheKey(pub, parsed.canonical, route)
        synchronized(cacheLock) {
            val entry = cache[key] ?: return null
            if (nowMs >= entry.expiresAtMs) {
                cache.remove(key)
                return null
            }
            return entry.verifiedLabel
        }
    }

    suspend fun verify(pubkeyHex: String?, rawNip05: String?): String? =
        verifyInternal(
            pubkeyHex = pubkeyHex,
            rawNip05 = rawNip05,
            urlBuilder = ::buildUrl,
            routedClientProvider = {
                val routed = HttpClientProvider.routedHttpClient()
                nip05ClientFor(routed.client) to routed.route
            },
            nowMsProvider = ::defaultClockMs
        )

    internal suspend fun verifyInternal(
        pubkeyHex: String?,
        rawNip05: String?,
        urlBuilder: (ParsedNip05) -> HttpUrl,
        routedClientProvider: () -> Pair<OkHttpClient, HttpClientProvider.Route>,
        nowMsProvider: () -> Long
    ): String? {
        val pub = pubkeyHex?.trim()?.lowercase()?.takeIf { HEX_64_REGEX.matches(it) } ?: return null
        val parsed = parse(rawNip05) ?: return null

        val (client, route) = try {
            routedClientProvider()
        } catch (_: Throwable) {
            return null
        }

        if (parsed.domain.endsWith(".onion") && route != HttpClientProvider.Route.TOR) {
            return null
        }

        val key = CacheKey(pub, parsed.canonical, route)
        val now = nowMsProvider()
        synchronized(cacheLock) {
            val entry = cache[key]
            if (entry != null) {
                if (now < entry.expiresAtMs) return entry.verifiedLabel
                cache.remove(key)
            }
        }

        val epoch = cacheEpoch.get()
        val outcome = withContext(Dispatchers.IO) {
            fetchAndCheck(client, urlBuilder(parsed), parsed.localPart, pub)
        }
        val label = if (outcome == FetchOutcome.VERIFIED) parsed.displayLabel else null
        if (outcome != FetchOutcome.TRANSIENT_ERROR) {
            val ttl = if (outcome == FetchOutcome.VERIFIED) POSITIVE_TTL_MS else NEGATIVE_TTL_MS
            val after = nowMsProvider()
            synchronized(cacheLock) {
                if (cacheEpoch.get() == epoch) {
                    cache[key] = CacheEntry(verifiedLabel = label, expiresAtMs = after + ttl)
                }
            }
        }
        return label
    }

    fun clearCache() {
        cacheEpoch.incrementAndGet()
        synchronized(cacheLock) { cache.clear() }
        cachedClientPair = null
    }

    private fun nip05ClientFor(base: OkHttpClient): OkHttpClient {
        cachedClientPair?.let { (cachedBase, derived) ->
            if (cachedBase === base) return derived
        }
        val derived = base.newBuilder()
            .followRedirects(false)
            .followSslRedirects(false)
            .callTimeout(8, TimeUnit.SECONDS)
            .connectTimeout(6, TimeUnit.SECONDS)
            .readTimeout(6, TimeUnit.SECONDS)
            .build()
        cachedClientPair = base to derived
        return derived
    }

    private enum class FetchOutcome {
        VERIFIED,
        DEFINITIVE_REJECT,
        TRANSIENT_ERROR
    }

    private fun fetchAndCheck(
        client: OkHttpClient,
        url: HttpUrl,
        localPart: String,
        expectedPubkeyHex: String
    ): FetchOutcome {
        val request = Request.Builder()
            .url(url)
            .header("Accept", "application/json")
            .get()
            .build()
        return try {
            client.newCall(request).execute().use { response ->
                val code = response.code
                if (code == 429 || code in 500..599) return FetchOutcome.TRANSIENT_ERROR
                if (!response.isSuccessful) return FetchOutcome.DEFINITIVE_REJECT
                val body = response.body
                val contentLength = body.contentLength()
                if (contentLength > MAX_RESPONSE_BYTES) return FetchOutcome.DEFINITIVE_REJECT
                val bytes = readBoundedBytes(body.byteStream(), MAX_RESPONSE_BYTES)
                    ?: return FetchOutcome.DEFINITIVE_REJECT
                val json = try {
                    Charsets.UTF_8.newDecoder()
                        .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                        .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
                        .decode(java.nio.ByteBuffer.wrap(bytes))
                        .toString()
                } catch (_: Throwable) {
                    return FetchOutcome.DEFINITIVE_REJECT
                }
                if (parseResponse(json, localPart, expectedPubkeyHex)) {
                    FetchOutcome.VERIFIED
                } else {
                    FetchOutcome.DEFINITIVE_REJECT
                }
            }
        } catch (_: Throwable) {
            FetchOutcome.TRANSIENT_ERROR
        }
    }

    private fun readBoundedBytes(stream: java.io.InputStream, maxBytes: Int): ByteArray? {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(4096)
        var total = 0
        while (true) {
            val n = stream.read(buf)
            if (n < 0) break
            total += n
            if (total > maxBytes) return null
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    private fun currentRouteOrNull(): HttpClientProvider.Route? = try {
        HttpClientProvider.currentRouteSnapshot()
    } catch (_: Throwable) {
        null
    }

    private fun defaultClockMs(): Long = try {
        SystemClock.elapsedRealtime()
    } catch (_: Throwable) {
        System.currentTimeMillis()
    }
}
