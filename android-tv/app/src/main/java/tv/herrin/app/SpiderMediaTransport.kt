package tv.herrin.app

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import tv.herrin.app.nativeplayback.NativeFongMiRoute
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** One selected Spider session. Media3 owns Range and retries, never the plugin's
 * original Host, Content-Length or stale byte window. Apply the same policy to
 * child segments, subtitles and redirects as to the initial media probe. */
internal class SpiderMediaTransport(private val media: PlaybackMedia) : Interceptor {
    private val origin = media.uri.toHttpUrl()
    private val proxy = NativeFongMiRoute.isNativeProxy(media.uri)
    private val budget = AtomicInteger(16)
    private val rangeBudget = AtomicInteger(12)

    fun client(): OkHttpClient = base.newBuilder().apply {
        if (media.spiderHttp11) protocols(listOf(okhttp3.Protocol.HTTP_1_1))
    }.addInterceptor(this).build()

    private fun sameOrigin(a: HttpUrl, b: HttpUrl) =
        a.scheme == b.scheme && a.host == b.host && a.port == b.port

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
        }.build()
    }

    override fun intercept(chain: Interceptor.Chain): Response {
        var request = chain.request()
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
            if (!response.isRedirect) return response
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
        private val base = OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
            .retryOnConnectionFailure(false).connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS).build()
    }
}
