package tv.herrin.app

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import tv.herrin.app.nativeplayback.NativeFongMiRoute
import java.io.ByteArrayInputStream
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.GZIPInputStream

/** One selected Spider session. Media3 owns Range and retries, never the plugin's
 * original Host, Content-Length or stale byte window. Apply the same policy to
 * child segments, subtitles and redirects as to the initial media probe. */
internal class SpiderMediaTransport(private val media: PlaybackMedia) : Interceptor {
    private val origin = media.uri.toHttpUrl()
    private val proxy = NativeFongMiRoute.isNativeProxy(media.uri)
    private val budget = AtomicInteger(16)
    private val rangeBudget = AtomicInteger(12)
    private val initialManifestServed = AtomicBoolean(false)

    fun client(): OkHttpClient = base.newBuilder().apply {
        if (media.spiderHttp11) protocols(listOf(Protocol.HTTP_1_1))
    }.addInterceptor(this).build()

    private fun sameOrigin(a: HttpUrl, b: HttpUrl) =
        a.scheme == b.scheme && a.host == b.host && a.port == b.port

    private fun isHlsPlaylistRequest(request: Request): Boolean {
        if (request.header("Range") != null) return false
        val path = request.url.encodedPath.lowercase(java.util.Locale.ROOT)
        return path.endsWith(".m3u8") ||
            (media.declaredMime == PlaybackFormatRetry.HLS && sameOrigin(origin, request.url) &&
                request.url.toString() == media.uri)
    }

    internal fun scoped(request: Request, credentials: Boolean): Request {
        val target = request.url
        val same = sameOrigin(origin, target)
        val local = isLocalHost(target.host)
        if (target.username.isNotEmpty() || target.password.isNotEmpty() || target.fragment != null ||
            (local && !same) || (!same && !target.isHttps && !media.allowHttpRedirects) ||
            (proxy && same && (target.encodedPath != "/proxy" ||
                target.queryParameterValues("session") != origin.queryParameterValues("session"))))
            throw IOException("Media origin rejected")
        val allowed = if (credentials && same) media.headers
            else HerrinRemoteMediaProbe.redirectHeaders(media.headers, personal = false)
        return request.newBuilder().apply {
            media.headers.keys.filterNot { it.equals("Range", true) }.forEach { removeHeader(it) }
            allowed.forEach { (key, value) ->
                if (key.lowercase() !in managed) header(key, value)
            }
            if (isHlsPlaylistRequest(request)) {
                header("Accept-Encoding", "identity")
            }
        }.build()
    }

    private fun normalizeHlsResponseIfNeeded(request: Request, response: Response): Response {
        if (response.code != 200) return response
        val contentType = response.header("Content-Type").orEmpty().lowercase(java.util.Locale.ROOT)
        val looksHls = contentType.contains("mpegurl") || isHlsPlaylistRequest(request)
        if (!looksHls) return response
        val peek = runCatching { response.peekBody(64).bytes() }.getOrNull() ?: return response
        if (peek.isEmpty()) return response
        val startsClean = peek.size >= 7 &&
            peek[0] == '#'.code.toByte() && peek[1] == 'E'.code.toByte() &&
            peek[2] == 'X'.code.toByte() && peek[3] == 'T'.code.toByte() &&
            peek[4] == 'M'.code.toByte() && peek[5] == '3'.code.toByte() &&
            peek[6] == 'U'.code.toByte()
        if (startsClean) return response

        val rawGzip = peek.size >= 2 && peek[0] == 0x1f.toByte() && peek[1] == 0x8b.toByte()
        val rawBody = response.body ?: return response
        val length = rawBody.contentLength()
        if (length > HerrinRemoteMediaProbe.MAX_VERIFIED_MANIFEST_BYTES) return response
        val bytes = runCatching { rawBody.bytes() }.getOrNull() ?: return response
        val decoded = if (rawGzip) {
            runCatching { GZIPInputStream(ByteArrayInputStream(bytes)).use { it.readBytes() } }.getOrNull() ?: bytes
        } else bytes
        val cleaned = HerrinRemoteMediaProbe.normalizeHlsManifestBytes(decoded)
        if (cleaned != null) {
            RuntimeDiagnostics.record(
                "PLAYBACK", "MEDIA_HLS_MANIFEST_NORMALIZED",
                "GZIP" to if (rawGzip) 1L else 0L,
                "BYTES" to cleaned.size.toLong(),
                session = media.diagnosticSessionId
            )
            val mediaType = (response.header("Content-Type") ?: PlaybackFormatRetry.HLS).toMediaTypeOrNull()
            return response.newBuilder()
                .removeHeader("Content-Encoding")
                .header("Content-Length", cleaned.size.toString())
                .body(cleaned.toResponseBody(mediaType))
                .build()
        }
        val textPrefix = decoded.take(32).toByteArray().toString(Charsets.UTF_8).trimStart()
        RuntimeDiagnostics.record(
            "PLAYBACK", "MEDIA_HLS_UNEXPECTED_BODY",
            "SAME_ORIGIN" to if (sameOrigin(origin, request.url)) 1L else 0L,
            "GZIP" to if (rawGzip) 1L else 0L,
            "HTML" to if (textPrefix.startsWith("<")) 1L else 0L,
            "JSON" to if (textPrefix.startsWith("{")) 1L else 0L,
            "BYTES" to bytes.size.toLong(),
            session = media.diagnosticSessionId
        )
        val mediaType = response.header("Content-Type")?.toMediaTypeOrNull()
        return response.newBuilder()
            .body(bytes.toResponseBody(mediaType))
            .build()
    }

    override fun intercept(chain: Interceptor.Chain): Response {
        var request = chain.request()
        val cachedManifest = media.verifiedInitialManifest
        if (cachedManifest != null &&
            request.method.equals("GET", ignoreCase = true) &&
            request.url.toString() == cachedManifest.uri &&
            initialManifestServed.compareAndSet(false, true)
        ) {
            // Re-validate origin/scheme policy before serving the verified manifest.
            val validated = scoped(request, credentials = true)
            RuntimeDiagnostics.record(
                "PLAYBACK", "MEDIA_VERIFIED_MANIFEST_REUSED",
                "BYTES" to cachedManifest.bytes.size.toLong(),
                session = media.diagnosticSessionId
            )
            return Response.Builder()
                .request(validated)
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .header("Content-Type", cachedManifest.contentType)
                .header("Content-Length", cachedManifest.bytes.size.toString())
                .body(cachedManifest.bytes.toResponseBody(cachedManifest.contentType.toMediaTypeOrNull()))
                .build()
        }
        var credentials = true
        repeat(6) { hop ->
            credentials = credentials && sameOrigin(origin, request.url)
            request = scoped(request, credentials)
            val response = chain.proceed(request)
            val local = proxy && sameOrigin(request.url, origin)
            val stage = when {
                !local -> "REMOTE"
                response.header("X-TV-Proxy-Origin") == "callback" -> "CALLBACK"
                else -> "LOCAL_PROXY"
            }
            if ((response.code >= 300 || hop > 0) && budget.getAndDecrement() > 0)
                RuntimeDiagnostics.record("PLAYBACK", "MEDIA_HTTP_$stage", "STATUS" to response.code.toLong(),
                    "HOP" to hop.toLong(), "RANGE" to if (request.header("Range") == null) 0L else 1L,
                    session = media.diagnosticSessionId)
            val range = request.header("Range")
            if (local && response.code == 206 && range != null && rangeBudget.getAndDecrement() > 0) {
                val actual = contentRange.matchEntire(response.header("Content-Range").orEmpty())
                RuntimeDiagnostics.record("PLAYBACK", "PROXY_MEDIA_RANGE",
                    "REQUEST_START" to (range.substringAfter("bytes=", "").substringBefore('-').toLongOrNull() ?: -1L),
                    "RESPONSE_START" to (actual?.groupValues?.get(1)?.toLongOrNull() ?: -1L),
                    "RESPONSE_END" to (actual?.groupValues?.get(2)?.toLongOrNull() ?: -1L),
                    "TOTAL" to (actual?.groupValues?.get(3)?.toLongOrNull() ?: -1L),
                    "BODY_LENGTH" to (response.body?.contentLength() ?: -1L),
                    session = media.diagnosticSessionId)
            }
            if (!response.isRedirect) return normalizeHlsResponseIfNeeded(request, response)
            response.use {
                val next = it.header("Location")?.let(request.url::resolve) ?: throw IOException("Invalid media redirect")
                request = request.newBuilder().url(next).build()
            }
        }
        throw IOException("Media redirect limit")
    }

    companion object {
        private val contentRange = Regex("""bytes (\d+)-(\d+)/(\d+|\*)""", RegexOption.IGNORE_CASE)

        fun isLocalHost(value: String?): Boolean {
            val host = value?.lowercase()?.removeSurrounding("[", "]")?.trimEnd('.') ?: return false
            return host == "localhost" || host.endsWith(".localhost") || host.startsWith("127.") ||
                host == "::1" || host == "0:0:0:0:0:0:0:1" || host == "::" || host == "0.0.0.0"
        }
        internal val managed = setOf("host", "range", "connection", "transfer-encoding", "content-length",
            "accept-encoding", "proxy-authorization")
        private val base = OkHttpClient.Builder()
            .dns(PosterHttpTransport.PreferIpv4Dns)
            .followRedirects(false).followSslRedirects(false)
            .retryOnConnectionFailure(false).connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS).build()
    }
}
