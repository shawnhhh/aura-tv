package tv.herrin.app

/**
 * ExoPlayer infers a progressive stream when an HLS/DASH endpoint omits its
 * extension. A parsing error alone is not evidence of a dead playback URL:
 * retry the very same authorized URL with an explicit manifest MIME type.
 *
 * This is deliberately not a web parser or a stream discovery service.
 */
internal object PlaybackFormatRetry {
    const val HLS = "application/x-mpegURL"
    const val DASH = "application/dash+xml"
    const val MP4 = "video/mp4"
    const val MKV = "video/x-matroska"
    const val TS = "video/mp2t"
    const val WEBM = "video/webm"
    const val FLV = "video/x-flv"

    /** Only supported formats from a trusted source result can override URL sniffing. */
    fun declaredMime(value: String?): String? = when (value?.substringBefore(';')?.trim()?.lowercase(java.util.Locale.ROOT)) {
        "application/x-mpegurl", "application/vnd.apple.mpegurl", "hls", "m3u8" -> HLS
        "application/dash+xml", "dash", "mpd" -> DASH
        "video/mp4", "mp4" -> MP4
        "video/x-matroska", "video/matroska", "mkv" -> MKV
        "video/mp2t", "ts", "m2ts" -> TS
        "video/webm", "webm" -> WEBM
        "video/x-flv", "flv" -> FLV
        else -> null
    }

    /** The format declared for a primary URL must not leak onto unrelated backup URLs. */
    fun candidateMime(uri: String, candidateIndex: Int, primaryDeclaredMime: String?): String? =
        if (candidateIndex == 0) declaredMime(primaryDeclaredMime) ?: initialMime(uri)
        else initialMime(uri)

    fun initialMime(uri: String): String? {
        val withoutFragment = uri.substringBefore('#').lowercase(java.util.Locale.ROOT)
        val path = withoutFragment.substringBefore('?')
        return when {
            path.endsWith(".m3u8") -> HLS
            path.endsWith(".mpd") -> DASH
            else -> null
        }
    }

    /** Only ambiguous, extensionless HTTP(S) sources need a pre-play format lookup. */
    fun needsInitialMimeProbe(uri: String): Boolean {
        // A Spider-owned listener can be GET-only. A speculative HEAD on
        // the opaque capability has no reliable connection to its container.
        if (uri.contains("&__herrin_media=") &&
            tv.herrin.app.nativeplayback.NativeFongMiRoute.isNativeProxy(uri)) return false
        val parsed = runCatching { java.net.URI(uri) }.getOrNull() ?: return false
        val scheme = parsed.scheme?.lowercase(java.util.Locale.ROOT)
        if (scheme !in setOf("http", "https") || parsed.host == null || parsed.userInfo != null) return false
        return parsed.path.orEmpty().substringAfterLast('/').let { '.' !in it }
    }

    /**
     * One bounded metadata lookup before the first prepare, never after player failure.
     * Keep credentials on the selected origin; do not follow redirects or inspect
     * alternate addresses. Unsupported HEAD leaves the original format unknown.
     * Caller must run this on IO, outside the player and Compose main thread.
     */
    fun probeInitialMime(uri: String, headers: Map<String, String>): String? {
        if (!needsInitialMimeProbe(uri)) return null
        var connection: java.net.HttpURLConnection? = null
        return try {
            val request = java.net.URL(uri).openConnection() as java.net.HttpURLConnection
            connection = request
            request.instanceFollowRedirects = false
            request.connectTimeout = 2_000
            request.readTimeout = 2_000
            request.useCaches = false
            request.requestMethod = "HEAD"
            headers.forEach { (name, value) ->
                if (name.lowercase(java.util.Locale.ROOT) !in
                    setOf("range", "content-length", "transfer-encoding", "host", "connection")) {
                    request.setRequestProperty(name, value)
                }
            }
            val code = request.responseCode
            if (code in 200..299) declaredMime(request.contentType)
            else if (code in setOf(301, 302, 303, 307, 308)) {
                request.getHeaderField("Location")?.let(::initialMime)
            } else null
        } catch (_: java.io.IOException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        } catch (_: SecurityException) {
            null
        } finally {
            connection?.disconnect()
        }
    }

    fun nextMime(uri: String, current: String?, errorCode: Int): String? {
        // Media3 3000–3999 denote parsing/content errors. Trying HLS/DASH for
        // HTTP 403 or a decoder failure would mask the actual root cause.
        if (errorCode !in 3000..3999 || initialMime(uri) != null) return null
        return when (current) {
            null -> HLS
            HLS -> DASH
            else -> null
        }
    }

    fun retryNextSource(
        errorCode: Int, httpStatus: Int? = null, allowNotFoundFallback: Boolean = false
    ): Boolean =
        errorCode in 2000..4999 && errorCode !in setOf(2006, 2007) &&
            httpStatus !in setOf(401, 403, 429) &&
            (allowNotFoundFallback || httpStatus !in setOf(404, 410))

    data class Attempt(val candidateIndex: Int, val uri: String, val mime: String?)

    /** One monotonic, bounded retry budget per user-selected playback session. */
    class Session(primary: String, alternates: List<String>, private val primaryMime: String?,
                  private val allowNotFoundFallback: Boolean = false) {
        val candidates: List<String> = (listOf(primary) + alternates).distinct().take(8)
        var current: Attempt = attempt(0)
            private set
        private var exhausted = false

        private fun attempt(index: Int) = Attempt(index, candidates[index],
            candidateMime(candidates[index], index, primaryMime))

        /** A deliberate user retry starts a fresh bounded traversal. */
        fun restart(): Attempt {
            current = attempt(0)
            exhausted = false
            return current
        }

        fun next(errorCode: Int, httpStatus: Int?): Attempt? {
            if (exhausted) return null
            // An HTTP response is stronger evidence than a parser code. In particular,
            // do not retry the same URL with different MIME types after an HTTP denial.
            val mime = if (httpStatus == null) nextMime(current.uri, current.mime, errorCode) else null
            if (mime != null) {
                current = current.copy(mime = mime)
                return current
            }
            if (retryNextSource(errorCode, httpStatus, allowNotFoundFallback) &&
                current.candidateIndex < candidates.lastIndex) {
                current = attempt(current.candidateIndex + 1)
                return current
            }
            exhausted = true
            return null
        }
    }
}
