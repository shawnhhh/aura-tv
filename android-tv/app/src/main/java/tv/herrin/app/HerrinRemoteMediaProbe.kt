package tv.herrin.app

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.URI
import java.util.concurrent.TimeUnit

/**
 * P0 playback-source gate: verify actual bounded HTTP MEDIA bytes, not merely a
 * Spider playerContent JSON or a CMS episode URL.
 *
 * A 2xx login HTML page, an empty 200 body and an invalid 206 are not video.
 * Localhost is accepted ONLY after the active Spider session proves ownership.
 * No arbitrary localhost HTTP probing, no unsafe redirect with credentials.
 *
 * Does NOT promise the whole movie or decoder works; Media3 frame tests and
 * physical TV acceptance remain separate.
 */
internal class HerrinRemoteMediaProbe(
    private val client: OkHttpClient = OkHttpClient.Builder()
        .followRedirects(false).followSslRedirects(false)
        .connectTimeout(1_500, TimeUnit.MILLISECONDS)
        .readTimeout(1_500, TimeUnit.MILLISECONDS)
        .callTimeout(2_800, TimeUnit.MILLISECONDS)
        .build(),
    // A token embedded in an untrusted URL is not user authorization.
    // Global TMDB source lookup explicitly supplies FongMiSessionAuthorization
    // for its current approved Spider site; all other callers fail closed.
    private val authorizeLocal: suspend (String) -> Boolean = { false },
    private val onHttpFailure: (Int, Long?) -> Unit = { _, _ -> },
    private val strictHttpFailure: Boolean = false,
    private val selectedSpider: Boolean = false,
    private val evidence: (String, String) -> Unit = { _, _ -> }
) {
    enum class Result {
        MEDIA, INVALID_URL, UNAUTHORIZED_LOCAL, HTTP_ERROR, LOGIN_OR_TEXT,
        INVALID_RANGE, EMPTY_BODY, INVALID_MANIFEST, NETWORK_ERROR, TLS_ERROR, TLS_TIMEOUT
    }

    suspend fun canRead(media: PlaybackMedia): Boolean = probe(media) == Result.MEDIA

    suspend fun probe(media: PlaybackMedia): Result = inspect(media)

    /** Validate redirects and the bytes of the final response in the same request.
     * Only the verified address and its remaining origin-scoped headers reach playback. */
    suspend fun preparePersonal(media: PlaybackMedia): Pair<Result, PlaybackMedia?> = prepare(media, personal = true)

    suspend fun prepareRemote(media: PlaybackMedia): Pair<Result, PlaybackMedia?> = prepare(media, personal = false)

    private suspend fun prepare(media: PlaybackMedia, personal: Boolean): Pair<Result, PlaybackMedia?> {
        var prepared: PlaybackMedia? = null
        val result = inspect(media, personal = personal, captureManifest = !personal) { address, headers, mime, http11, manifest ->
            val inferredMime = mime ?: PlaybackFormatRetry.initialMime(address)
            val urlExtensionMime = PlaybackFormatRetry.initialMime(address)
            val effectiveDeclaredMime = media.declaredMime ?: when {
                PlaybackFormatRetry.needsInitialMimeProbe(address) -> inferredMime
                mime != null && urlExtensionMime != null && mime != urlExtensionMime -> mime
                else -> null
            }
            prepared = media.copy(uri = address, headers = headers,
                declaredMime = effectiveDeclaredMime, spiderHttp11 = http11,
                verifiedInitialManifest = manifest)
        }
        return result to prepared
    }

    private suspend fun inspect(media: PlaybackMedia, personal: Boolean = false,
        captureManifest: Boolean = false,
        verified: (String, Map<String, String>, String?, Boolean, VerifiedHlsManifest?) -> Unit = { _, _, _, _, _ -> }): Result {
        require(media.kernelPlayback == null) { "Whole-kernel selections must not enter the legacy media probe" }
        val began = System.nanoTime()
        val ioPhase = java.util.concurrent.atomic.AtomicReference("NO_CONNECT_EVENT")
        val observedClient = client.newBuilder().eventListener(object: okhttp3.EventListener() {
            override fun dnsStart(call: okhttp3.Call, domainName: String) { ioPhase.set("DNS"); evidence("MEDIA_DNS_STARTED", "") }
            override fun dnsEnd(call: okhttp3.Call, domainName: String, inetAddressList: List<java.net.InetAddress>) { evidence("MEDIA_DNS_FINISHED", "") }
            override fun connectStart(call: okhttp3.Call, inetSocketAddress: java.net.InetSocketAddress, proxy: java.net.Proxy) {
                ioPhase.set("CONNECT")
                evidence("MEDIA_CONNECT_STARTED", "")
                evidence(if(proxy.type()==java.net.Proxy.Type.DIRECT) "MEDIA_TRANSPORT_DIRECT" else "MEDIA_TRANSPORT_VIA_PROXY", "")
            }
            override fun connectEnd(call: okhttp3.Call, inetSocketAddress: java.net.InetSocketAddress, proxy: java.net.Proxy, protocol: okhttp3.Protocol?) {
                ioPhase.set("REQUEST_HEADERS"); evidence("MEDIA_CONNECT_FINISHED", "")
            }
            override fun connectFailed(call: okhttp3.Call, inetSocketAddress: java.net.InetSocketAddress, proxy: java.net.Proxy, protocol: okhttp3.Protocol?, ioe: java.io.IOException) {
                evidence("MEDIA_CONNECT_FAILED", "")
            }
            override fun requestHeadersEnd(call: okhttp3.Call, request: Request) {
                ioPhase.set("RESPONSE_HEADERS"); evidence("MEDIA_REQUEST_HEADERS_SENT", "")
            }
            override fun responseHeadersEnd(call: okhttp3.Call, response: okhttp3.Response) {
                ioPhase.set("RESPONSE_BODY"); evidence("MEDIA_RESPONSE_HEADERS_RECEIVED", "")
            }
            override fun responseBodyStart(call: okhttp3.Call) { evidence("MEDIA_RESPONSE_BODY_STARTED", "") }
            override fun secureConnectStart(call: okhttp3.Call) { ioPhase.set("TLS"); evidence("MEDIA_TLS_STARTED", "") }
            override fun secureConnectEnd(call: okhttp3.Call, handshake: okhttp3.Handshake?) { evidence("MEDIA_TLS_FINISHED", "") }
            override fun callFailed(call: okhttp3.Call, ioe: java.io.IOException) {
                evidence(if (call.isCanceled()) "MEDIA_SOCKET_CANCELLED" else "MEDIA_CALL_FAILED", "")
            }
        }).build()
        var receivedBytes = 0
        var permittedLocalOrigin: URI? = null
        var url = media.uri
        // Use the same transport-owned header boundary as the eventual Media3
        // requests. A signed result may include a stale Host or a previous range.
        var headers = if (personal) media.headers
            else media.headers.filterKeys { it.lowercase() !in SpiderMediaTransport.managed }
        var http11 = media.spiderHttp11
        suspend fun readSelected(request: Request, read: (okhttp3.Response) -> Result?): Result? {
            fun compatible() = observedClient.newBuilder().protocols(listOf(okhttp3.Protocol.HTTP_1_1))
                .retryOnConnectionFailure(false).build()
            try {
                return readSourceResponse(if (http11) compatible() else observedClient, request, read)
            } catch (error: java.io.IOException) {
                if (!selectedSpider || personal || http11 || ioPhase.get() != "TLS" ||
                    !request.url.isHttps || PlaybackTls.classify(error) != PlaybackTls.PROTOCOL) throw error
                // No request headers have been sent. Only ALPN changes, once
                // within the caller's original deadline and the same hop.
                http11 = true
                evidence("MEDIA_TLS_PROTOCOL_HTTP11", "")
                return readSourceResponse(compatible(), request, read)
            }
        }
        val hops = 5
        repeat(hops) { hop ->
            val target = runCatching { URI(url) }.getOrNull() ?: return Result.INVALID_URL
            if (target.scheme?.lowercase() !in setOf("http", "https") ||
                target.rawUserInfo != null || target.host.isNullOrBlank() ||
                target.fragment != null) return Result.INVALID_URL
            if (isLoopback(target) && permittedLocalOrigin?.let { sameOrigin(it, target) } != true) {
                if (!authorizeLocal(url)) return Result.UNAUTHORIZED_LOCAL
                if (personal) permittedLocalOrigin = target
            }
            val request = try {
                Request.Builder().url(url).get().apply {
                    headers.forEach { (name, value) -> header(name, value) }
                    // Media3/FongMi requests HLS manifests without Range. A
                    // Spider proxy can dispatch Range as a different operation;
                    // probing it must not change the provider's manifest request.
                    // Reads below remain bounded even for a full 200 response.
                    if (!tv.herrin.app.nativeplayback.NativeFongMiRoute.isNativeProxy(url) &&
                        media.declaredMime != PlaybackFormatRetry.HLS &&
                        !target.path.orEmpty().lowercase().endsWith(".m3u8")) {
                        header("Range", "bytes=0-$PROBE_RANGE_END")
                    }
                    header("Accept-Encoding", "identity")
                }.build()
            } catch (_: IllegalArgumentException) {
                return Result.INVALID_URL
            }
            evidence("MEDIA_REQUEST", "HOP=$hop")
            evidence(if (isLoopback(target)) "MEDIA_TARGET_PROXY" else "MEDIA_TARGET_REMOTE", "")
            var declaredMime: String? = null
            var capturedManifest: VerifiedHlsManifest? = null
            val result = try { readSelected(request) readSourceResponse@ { reply ->
                evidence("MEDIA_HEADERS", "MS=${((System.nanoTime()-began)/1_000_000).coerceAtMost(99999)}")
                evidence("MEDIA_HTTP", "STATUS=${reply.code}")
                evidence(if (reply.header("Transfer-Encoding").equals("chunked", true)) "MEDIA_CHUNKED" else "MEDIA_NOT_CHUNKED", "")
                if (reply.code in setOf(301, 302, 303, 307, 308)) {
                    if (hop >= hops - 1) return@readSourceResponse Result.HTTP_ERROR
                    val location = reply.header("Location") ?: return@readSourceResponse Result.HTTP_ERROR
                    val redirected = runCatching { target.resolve(location) }.getOrNull()
                        ?: return@readSourceResponse Result.INVALID_URL
                    if (redirected.scheme?.lowercase() !in setOf("http", "https") ||
                        redirected.host.isNullOrBlank() || redirected.rawUserInfo != null ||
                        redirected.fragment != null ||
                        isLoopback(redirected) && permittedLocalOrigin?.let { sameOrigin(it, redirected) } != true ||
                        (personal || !media.allowHttpRedirects) &&
                            target.scheme.equals("https", true) && !redirected.scheme.equals("https", true))
                        return@readSourceResponse Result.INVALID_URL
                    // Never propagate a NAS/Spider/CMS cookie, token, or signed
                    // source-specific request header to a new CDN origin.
                    // Remote CDN edges may still validate portable Referer headers.
                    evidence("MEDIA_REDIRECT", "STATUS=${reply.code} HOP=$hop CROSS_ORIGIN=${if (sameOrigin(target, redirected)) 0 else 1}")
                    if (!sameOrigin(target, redirected)) {
                        headers = redirectHeaders(headers, personal)
                    }
                    url = redirected.toString()
                    return@readSourceResponse null
                }
                if (reply.code !in setOf(200, 206)) {
                    val retry=SourceHealthIndex.retryAfter(reply.header("Retry-After"),System.currentTimeMillis())
                    onHttpFailure(reply.code,retry)
                    if(strictHttpFailure)throw SourceHttpFailure(reply.code,retry)
                    return@readSourceResponse Result.HTTP_ERROR
                }
                if (reply.code == 206 &&
                    !validPartialContentRange(reply.header("Content-Range")))
                    return@readSourceResponse Result.INVALID_RANGE
                val contentType = reply.header("Content-Type").orEmpty()
                    .substringBefore(';').trim().lowercase()
                if (contentType in setOf("text/html", "application/xhtml+xml",
                        "application/json", "text/json"))
                    return@readSourceResponse Result.LOGIN_OR_TEXT
                declaredMime = PlaybackFormatRetry.declaredMime(contentType)
                evidence("MEDIA_TYPE_" + when {
                    contentType.contains("mpegurl") -> "HLS"
                    contentType.startsWith("video/") -> "VIDEO"
                    contentType.startsWith("text/") -> "TEXT"
                    contentType.contains("json") -> "JSON"
                    else -> "OTHER"
                }, "")
                val buffer = ByteArray((PROBE_RANGE_END + 1).toInt())
                val stream = reply.body?.byteStream() ?: return@readSourceResponse Result.EMPTY_BODY
                var streamEof = false
                val size = try {
                    var received=0
                    while(received<buffer.size) {
                        val count=stream.read(buffer,received,buffer.size-received)
                        if(count<0){ streamEof = true; break }
                        if(count==0)continue
                        if (received == 0) evidence("MEDIA_FIRST_BYTE", "MS=${((System.nanoTime()-began)/1_000_000).coerceAtMost(99999)}")
                        received+=count
                        receivedBytes = received
                        val prefix = buffer.copyOf(received).toString(Charsets.UTF_8)
                            .trimStart('\uFEFF',' ','\n','\r','\t')
                        if (prefix.startsWith("#EXTM3U\n") || prefix.startsWith("#EXTM3U\r\n") ||
                            MediaProbePrefix.identified(buffer, received)) break
                    }
                    received
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (error: Exception) {
                    evidence("MEDIA_BYTES", "COUNT=$receivedBytes")
                    // This inner catch returns before the outer phase reporter.
                    // Preserve the actual failure phase without changing I/O or its result.
                    evidence("MEDIA_FAILURE_RESPONSE_BODY", "")
                    evidence("MEDIA_BODY_IO_" + ioCode(error), "")
                    evidence("MEDIA_IO_" + ioCode(error), "")
                    return@readSourceResponse Result.NETWORK_ERROR
                }
                if (size <= 0) return@readSourceResponse Result.EMPTY_BODY
                MediaProbePrefix.detectMime(buffer, size)?.let { prefixMime ->
                    if (declaredMime == null) declaredMime = prefixMime
                }
                val beginning = buffer.copyOf(size).toString(Charsets.UTF_8).trimStart('\uFEFF',' ','\n','\r','\t')
                // An expired media URL can return a JSON status/player
                // envelope with a misleading binary/video Content-Type.
                // This is control text, never actual Media3 video bytes.
                val jsonEnvelope = beginning.startsWith("{") &&
                    beginning.drop(1).trimStart().startsWith("\"")
                if (beginning.startsWith("<!DOCTYPE html", true) ||
                    beginning.startsWith("<html", true) || jsonEnvelope)
                    return@readSourceResponse Result.LOGIN_OR_TEXT
                val looksHls = contentType.contains("mpegurl") ||
                    url.substringBefore('?').lowercase().endsWith(".m3u8") ||
                    beginning.startsWith("#EXTM3U")
                if (looksHls) return@readSourceResponse if (beginning.startsWith("#EXTM3U")) {
                    declaredMime = PlaybackFormatRetry.HLS
                    // Reuse the already-verified HLS manifest for ExoPlayer's initial GET so
                    // single-use / anti-replay signed M3U8 tokens are never consumed twice.
                    if (captureManifest && !tv.herrin.app.nativeplayback.NativeFongMiRoute.isNativeProxy(url)) {
                        capturedManifest = readBoundedManifest(
                            url, contentType.ifBlank { PlaybackFormatRetry.HLS },
                            buffer, size, stream, streamEof
                        )
                    }
                    Result.MEDIA
                } else Result.INVALID_MANIFEST
                val looksDash = contentType.contains("dash+xml") ||
                    url.substringBefore('?').lowercase().endsWith(".mpd")
                if (looksDash) return@readSourceResponse if ("<MPD" in beginning ||
                    ("<?xml" in beginning && "<MPD" in beginning)) {
                    declaredMime = PlaybackFormatRetry.DASH
                    Result.MEDIA
                } else Result.INVALID_MANIFEST
                if (contentType.startsWith("text/") || contentType.contains("xml"))
                    return@readSourceResponse Result.LOGIN_OR_TEXT
                Result.MEDIA
            } } catch(cancel:CancellationException){evidence("MEDIA_CANCELLED_CALLER", "");throw cancel} catch(error:Exception){
                evidence("MEDIA_FAILURE_" + ioPhase.get(), "")
                evidence("MEDIA_IO_" + ioCode(error), "")
                if (selectedSpider && ioPhase.get() == "TLS") {
                    val kind = PlaybackTls.classify(error)
                    evidence("MEDIA_TLS_" + kind.name,"")
                    return if (kind == PlaybackTls.TIMEOUT) Result.TLS_TIMEOUT else Result.TLS_ERROR
                }
                if(strictHttpFailure &&error is SourceHttpFailure)throw error
                return Result.NETWORK_ERROR
            }
            if (result != null) {
                if (result == Result.MEDIA) verified(url, headers, declaredMime, http11, capturedManifest)
                return result
            }
        }
        return Result.HTTP_ERROR
    }

    // Source selection must not mistake a malformed or impossible partial
    // response for a playable video. HTTP permits an unknown total ("*").
    // The probe requests the first byte range, so the response must start at 0.
    private val partialContentRange = Regex("""bytes 0-([0-9]{1,18})/([0-9]{1,18}|[*])""")

    private fun validPartialContentRange(header: String?): Boolean {
        val match = partialContentRange.matchEntire(header.orEmpty().trim())
            ?: return false
        val end = match.groupValues[1].toLongOrNull() ?: return false
        val total = match.groupValues[2]
        return end <= PROBE_RANGE_END &&
            (total == "*" || (total.toLongOrNull()?.let { it > end } == true))
    }

    private fun ioCode(error: Exception) = when(error) {
        is java.net.SocketTimeoutException, is java.io.InterruptedIOException -> "TIMEOUT"
        is java.net.UnknownHostException -> "DNS"
        is javax.net.ssl.SSLException -> "TLS"
        is java.net.ConnectException -> "CONNECT"
        is java.io.EOFException -> "EOF"
        else -> "OTHER"
    }

    private fun readBoundedManifest(
        url: String,
        contentType: String,
        prefix: ByteArray,
        prefixSize: Int,
        stream: java.io.InputStream,
        alreadyEof: Boolean
    ): VerifiedHlsManifest? = runCatching {
        val out = java.io.ByteArrayOutputStream(maxOf(prefixSize, 4096))
        out.write(prefix, 0, prefixSize)
        if (!alreadyEof) {
            val chunk = ByteArray(8192)
            while (true) {
                val read = stream.read(chunk)
                if (read < 0) break
                if (read == 0) continue
                if (out.size() + read > MAX_VERIFIED_MANIFEST_BYTES) return@runCatching null
                out.write(chunk, 0, read)
            }
        }
        val clean = normalizeHlsManifestBytes(out.toByteArray()) ?: return@runCatching null
        VerifiedHlsManifest(url, contentType, clean)
    }.getOrNull()

    private fun isLoopback(uri: URI) = SpiderMediaTransport.isLocalHost(uri.host)

    private fun sameOrigin(a: URI, b: URI): Boolean =
        a.scheme.equals(b.scheme, true) && a.host.equals(b.host, true) &&
            effectivePort(a) == effectivePort(b)

    private fun effectivePort(u: URI) = if (u.port != -1) u.port
        else if (u.scheme.equals("https", true)) 443 else 80

    companion object {
        const val PROBE_RANGE_END = 1023L
        const val MAX_VERIFIED_MANIFEST_BYTES = 1_048_576

        internal fun normalizeHlsManifestBytes(raw: ByteArray): ByteArray? {
            if (raw.isEmpty()) return null
            val text = raw.toString(Charsets.UTF_8).trimStart('\uFEFF', ' ', '\n', '\r', '\t')
            if (!text.startsWith("#EXTM3U")) return null
            return text.toByteArray(Charsets.UTF_8)
        }
        private val selectedPlaybackClient: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .dns(PosterHttpTransport.PreferIpv4Dns)
                .followRedirects(false).followSslRedirects(false)
                .connectTimeout(5_000, TimeUnit.MILLISECONDS)
                .readTimeout(5_000, TimeUnit.MILLISECONDS)
                .callTimeout(8_000, TimeUnit.MILLISECONDS)
                .build()
        }
        internal fun redirectHeaders(headers: Map<String, String>, personal: Boolean): Map<String, String> {
            val portable = if (personal) setOf("user-agent", "accept", "accept-language")
                else setOf("user-agent", "accept", "accept-language", "referer")
            return buildMap {
                headers.forEach { (name, value) ->
                    if (name.lowercase() !in portable) return@forEach
                    if (!name.equals("Referer", true)) put(name, value)
                    else {
                        // Cross-site CDN checks may need the provider origin. An
                        // original path, signed query, fragment or proxy capability
                        // must never travel with it to a different authority.
                        val ref = runCatching { URI(value) }.getOrNull() ?: return@forEach
                        if (ref.scheme?.lowercase() in setOf("http","https") && ref.rawUserInfo == null &&
                            !ref.host.isNullOrBlank() && !SpiderMediaTransport.isLocalHost(ref.host))
                            put(name, "${ref.scheme}://${ref.rawAuthority}/")
                    }
                }
            }
        }
        fun forSelectedPlayback(
            authorizeLocal: suspend (String) -> Boolean,
            evidence: (String, String) -> Unit
        ): HerrinRemoteMediaProbe = HerrinRemoteMediaProbe(
            client = selectedPlaybackClient, selectedSpider = true,
            authorizeLocal = authorizeLocal,
            evidence = evidence
        )
    }
}
