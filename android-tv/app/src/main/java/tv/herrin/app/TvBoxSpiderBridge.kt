package tv.herrin.app

import android.content.Context
import com.github.catvod.Runtime
import com.github.catvod.Proxy as CatVodProxy
import tv.herrin.app.nativeplayback.NativeFongMiProxy
import tv.herrin.app.nativeplayback.NativeFongMiRoute
import com.github.catvod.crawler.Spider
import com.github.catvod.net.Net
import com.github.catvod.utils.Local
import com.github.catvod.utils.RuntimeModule
import dalvik.system.DexClassLoader
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.lang.reflect.InvocationTargetException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.zip.ZipFile

/**
 * GPL-3.0 CatVod adapter. The SDK source is vendored from FongMi/TV@123cc08.
 * User-supplied executable JARs are only run following an explicit source application.
 * External code runs with application permissions: see docs/CATVOD_GPL.md.
 */
internal sealed interface SpiderResult<out T> {
    data class Ready<T>(val value: T) : SpiderResult<T>
    data class Failure(val message: String, val authorizationEnded: Boolean = false,
                       val workerLost: Boolean = false, val retryWarmup: Boolean = false,
                       val bootFault: SpiderBootFault? = null, val expiredBeforePlay: Boolean = false,
                       val searchDeadline: Boolean = false) : SpiderResult<Nothing>
}

internal object SpiderVodCodec {
    /** Empty transport bodies are not a valid no-results list or proof of login. */
    fun searchRoot(payload: String): JSONObject {
        check(payload.isNotBlank()) { "SOURCE_EMPTY_RESPONSE：站点搜索返回空内容，尚不能判断资源或授权状态" }
        val root = try { JSONObject(payload) } catch (_: Exception) {
            error("SOURCE_RESPONSE_INVALID：站点搜索返回无效 JSON")
        }
        when (root.optInt("code", root.optInt("status", 0))) {
            401 -> error("SOURCE_AUTH_REQUIRED：站点接口要求授权")
            403 -> error("SOURCE_ACCESS_DENIED：站点接口拒绝访问")
            419 -> error("SOURCE_SESSION_EXPIRED：站点接口会话已失效")
        }
        check(root.optJSONArray("list") != null) { "SOURCE_INTERFACE_ERROR：站点搜索缺少结果列表" }
        return root
    }

    fun listing(json: String, site: TvBoxSite): List<Film> {
        val array = JSONObject(json).optJSONArray("list") ?: return emptyList()
        return (0 until minOf(array.length(), 80)).mapNotNull { index ->
            val vod = array.optJSONObject(index) ?: return@mapNotNull null
            val id = vod.optString("vod_id").trim()
            val title = vod.optString("vod_name").trim().take(120)
            if (id.length !in 1..4096 || title.isEmpty()) return@mapNotNull null
            Film(id = "spider-${site.key.hashCode().toUInt().toString(16)}-${id.hashCode().toUInt().toString(16)}-$index",
                title = title, subtitle = vod.optString("vod_remarks").take(80),
                category = TvBoxCategories.topLevel(vod.optString("type_name")),
                providerCategoryMissing = TvBoxCategories.missing(vod.optString("type_name")),
                year = vod.optString("vod_year").take(10),
                synopsis = SourceText.synopsis(vod.optString("vod_content")),
                artwork = R.drawable.photofilm_orbit,
                artworkUrl = TvBoxUrl.normalize(vod.optString("vod_pic"), allowHttp = true),
                backdropUrl = SourceArtwork.backdrop(vod, allowHttp = true),
                spiderVodId = id)
        }
    }

    fun detail(json: String, film: Film): Film {
        val list = JSONObject(json).optJSONArray("list") ?: run {
            RuntimeDiagnostics.record("DETAIL", "SPIDER_DETAIL_LIST_MISSING")
            error("Spider 详情缺少 list")
        }
        val items = (0 until list.length()).mapNotNull { list.optJSONObject(it) }
        // Listing trims boundary whitespace before signing. Apply the same
        // normalization on the response, without changing opaque IDs or case.
        val item = items.firstOrNull { it.optString("vod_id").trim() == film.spiderVodId }
            ?: items.singleOrNull()?.takeIf { it.optString("vod_id").isBlank() }
            ?: run {
                RuntimeDiagnostics.record("DETAIL", if (items.isEmpty()) "SPIDER_DETAIL_EMPTY"
                    else "SPIDER_DETAIL_ID_MISMATCH", "ROWS" to items.size.toLong())
                error("Spider 详情未返回所选原始 vod_id")
            }
        val flags = item.optString("vod_play_from").split("$$$").take(12)
        val episodes = linkedMapOf<Int, MutableList<PlaybackLine>>()
        val episodeTitles = linkedMapOf<Int, String>()
        item.optString("vod_play_url").split("$$$").take(12).forEachIndexed { lineIndex, playlist ->
            val flag = flags.getOrNull(lineIndex).orEmpty().ifBlank { "线路 ${lineIndex + 1}" }.take(80)
            playlist.split('#').take(300).forEachIndexed { index, entry ->
                val separator = entry.indexOf('$')
                val episodeName = if (separator >= 0) entry.substring(0, separator).trim() else ""
                val opaqueId = (if (separator >= 0) entry.substring(separator + 1) else entry).trim()
                if (opaqueId.isNotEmpty() && opaqueId.length <= 2_048) {
                    val title = episodeName.replace(Regex("<[^>]*>"), " ").trim().take(80)
                        .ifBlank { "第 ${index + 1} 集" }
                    episodeTitles.putIfAbsent(index + 1, title)
                    episodes.getOrPut(index + 1) { mutableListOf() }.add(
                        PlaybackLine("spider-$lineIndex", flag, opaqueId, episodeTitle = title))
                }
            }
        }
        val playback = episodes.map { (number, lines) ->
            PlaybackEpisode(number, episodeTitles[number]?.takeIf { it.isNotBlank() }
                ?: "第 $number 集", lines)
        }
        val detailedCategory = item.optString("type_name").trim()
        return film.copy(
            synopsis = SourceText.synopsis(item.optString("vod_content"))
                .ifBlank { film.synopsis },
            year = item.optString("vod_year").trim().take(10).ifBlank { film.year },
            subtitle = item.optString("vod_remarks").trim().take(80).ifBlank { film.subtitle },
            providerCategoryMissing = film.providerCategoryMissing && TvBoxCategories.missing(detailedCategory),
            category = if (!TvBoxCategories.missing(detailedCategory)) TvBoxCategories.topLevel(detailedCategory)
                else film.category,
            artworkUrl = TvBoxUrl.normalize(item.optString("vod_pic"), allowHttp = true)
                ?: film.artworkUrl,
            backdropUrl = SourceArtwork.backdrop(item, allowHttp = true) ?: film.backdropUrl,
            episodes = maxOf(1, playback.size), playbackEpisodes = playback)
    }

    fun player(json: String, allowHttp: Boolean,
               siteHeaders: Map<String, String> = emptyMap()): PlaybackResult {
        val data = JSONObject(json)
        val options = playerUrls(data.opt("url")).mapNotNull { choice ->
            TvBoxUrl.media(choice.uri, allowHttp)?.let { choice.copy(uri = it) }
        }.distinctBy(PlayerUrl::uri).take(16)
        val needsWebParser = data.optInt("parse", 0) != 0 || data.optInt("jx", 0) != 0
        val declaredMime = PlaybackFormatRetry.declaredMime(data.optString("format"))
        // Spider may mark parse=1 for a signed extensionless *media* endpoint.
        // Accept that URL only when Spider explicitly declares a Media3 media
        // format. Without that evidence, a JX webpage is not a direct stream.
        val candidates = if (!needsWebParser) options else options.filterIndexed { index, choice ->
            val url = choice.uri
            val path = url.substringBefore('?').lowercase(java.util.Locale.ROOT)
            listOf(".m3u8", ".mp4", ".mpd", ".mkv", ".webm", ".m2ts", ".ts").any(path::endsWith) ||
                NativeFongMiRoute.isNativeProxy(url) ||
                (index == 0 && declaredMime != null)
        }
        if (needsWebParser && candidates.isEmpty())
            return PlaybackResult.Unavailable("PARSE_WEB_REQUIRED：此线路需要网页解析器，请切换返回直链的授权线路")
        val preferred = candidates.firstOrNull()
            ?: return PlaybackResult.Unavailable("PARSE_NO_MEDIA_URL：Spider 没有返回本次授权的 HTTP(S) 直链")
        val responseHeaders = TvBoxHeaderCodec.decode(
            data.optJSONObject("header") ?: data.optString("header").trim().takeIf { it.startsWith("{") }
                ?.let { runCatching { JSONObject(it) }.getOrNull() } ?: data.optJSONObject("headers"))
        // FongMi Result.headers() returns the Site.header fallback only when
        // the player result supplies no explicit headers. Avoid key-by-key
        // merging: it could accidentally forward stale authentication values.
        val headers = responseHeaders.ifEmpty { siteHeaders }
        val originBound = hasOriginBoundHeaders(headers)
        val best = if (needsWebParser) preferred else bestQuality(candidates, preferred, originBound)
        val uri = best.uri
        val alternatives = candidates.filter { it.uri != uri && (!originBound || sameMediaOrigin(uri, it.uri)) }
            .map(PlayerUrl::uri)
        options.forEachIndexed { index, option ->
            RuntimeDiagnostics.record("PLAYBACK", "SPIDER_MEDIA_CANDIDATE", "ORDINAL" to index.toLong(),
                "HEIGHT_CLAIM" to (option.height ?: -1).toLong(), "ELIGIBLE" to if (option in candidates) 1L else 0L,
                "SELECTED" to if (option == best) 1L else 0L, "ORIGIN_BOUND_HEADERS" to if (originBound) 1L else 0L,
                "AUTHORIZATION_HEADER" to if (headers.keys.any { it.equals("Authorization", true) }) 1L else 0L,
                "COOKIE_HEADER" to if (headers.keys.any { it.equals("Cookie", true) }) 1L else 0L,
                "REFERER_HEADER" to if (headers.keys.any { it.equals("Referer", true) }) 1L else 0L,
                "USER_AGENT_HEADER" to if (headers.keys.any { it.equals("User-Agent", true) }) 1L else 0L,
                evidence = JSONObject().put("reason", when {
                    option !in candidates -> "UNSUPPORTED_DIRECT_FORMAT"
                    option == best -> "SELECTED"
                    originBound && !sameMediaOrigin(preferred.uri, option.uri) -> "ORIGIN_BOUND_CREDENTIALS"
                    needsWebParser -> "PARSER_ORDER"
                    option.height == null -> "NO_EXPLICIT_QUALITY"
                    preferred.height == null && option.height < 720 -> "PREVIEW_CANNOT_REPLACE_UNKNOWN"
                    else -> "LOWER_OR_EQUAL_QUALITY"
                }))
        }
        SpiderPlaybackEvidence.quality(candidates.size, best.height)
        val mediaKind = when {
            NativeFongMiRoute.isNativeProxy(uri) -> "PROXY"
            uri.substringBefore('?').lowercase(java.util.Locale.ROOT).endsWith(".m3u8") ||
                declaredMime == PlaybackFormatRetry.HLS -> "HLS"
            uri.substringBefore('?').lowercase(java.util.Locale.ROOT).endsWith(".mpd") ||
                declaredMime == PlaybackFormatRetry.DASH -> "DASH"
            else -> "DIRECT"
        }
        RuntimeDiagnostics.record("PLAYBACK", "SPIDER_MEDIA_SELECTED",
            "CANDIDATE_COUNT" to candidates.size.toLong(),
            "CLAIMED_HEIGHT" to (best.height ?: -1).toLong(),
            "HAS_COOKIE" to if (headers.keys.any { it.equals("Cookie", true) }) 1L else 0L,
            "HAS_REFERER" to if (headers.keys.any { it.equals("Referer", true) }) 1L else 0L,
            evidence = JSONObject().put("mediaKind", mediaKind))
        val subtitles = subtitles(data, allowHttp)
        // These URLs are explicitly supplied by this approved player's result.
        // If no origin-specific headers are required, a dead 404/410 primary
        // must not prevent Media3 trying the next authorized backup address.
        // Authenticated results and HTTP 401/403/429 remain non-fallback.
        val safeNotFoundFallback = alternatives.isNotEmpty() && headers.isEmpty()
        return PlaybackResult.Ready(PlaybackMedia(uri, headers, subtitles,
            alternateUris = alternatives, allowHttpRedirects = allowHttp,
            declaredMime = declaredMime,
            safeNotFoundFallback = safeNotFoundFallback,
            danmakuSources = DanmakuProtocol.decodeSources(data.opt("danmaku"))))
    }

    /** Shared by direct playerContent and ParseJob success; parsing must not discard subtitles. */
    fun subtitles(data: JSONObject, allowHttp: Boolean): List<AuthorizedSubtitle> {
        val tracks = data.optJSONArray("subs") ?: return emptyList()
        return (0 until minOf(tracks.length(), 6)).mapNotNull { index ->
            val track = tracks.optJSONObject(index) ?: return@mapNotNull null
            val subtitleUrl = TvBoxUrl.media(track.optString("url"), allowHttp) ?: return@mapNotNull null
            val format = FongMiSubtitleFormats.supportedMime(subtitleUrl, track.optString("format"))
                ?: return@mapNotNull null
            val lang = track.optString("lang").trim().lowercase().ifBlank { "und" }
            if (!lang.matches(Regex("[a-z]{2,3}(-[a-z0-9]{2,8})*"))) return@mapNotNull null
            val name = track.optString("name").trim().take(64).ifBlank { "字幕 ${index + 1}" }
            AuthorizedSubtitle(lang, name, subtitleUrl,
                FongMiSubtitleFormats.selectionFlag(track.optInt("flag")), format)
        }
    }

    private data class PlayerUrl(val uri: String, val height: Int? = null)
    private fun bestQuality(candidates: List<PlayerUrl>, preferred: PlayerUrl, hasHeaders: Boolean): PlayerUrl {
        val best = candidates.asSequence().filter {
            it.height != null && (!hasHeaders || sameMediaOrigin(preferred.uri, it.uri))
        }.maxByOrNull { it.height ?: 0 } ?: return preferred
        // An opaque provider default may already be the full stream. Only a
        // clearly labelled higher-quality offer can displace it.
        if (preferred.height == null && (best.height ?: 0) < 720) return preferred
        return if ((best.height ?: 0) > (preferred.height ?: 0)) best else preferred
    }

    // Explicit variants may use different CDN origins. Neutral User-Agent and Referer
    // are portable across CDN edges; Cookie, Authorization, and custom auth headers stay origin-bound.
    fun hasOriginBoundHeaders(headers: Map<String, String>): Boolean =
        headers.keys.any {
            !it.equals("User-Agent", ignoreCase = true) &&
                !it.equals("Referer", ignoreCase = true) &&
                !it.equals("Accept", ignoreCase = true) &&
                !it.equals("Accept-Language", ignoreCase = true)
        }

    fun parsedUrls(container: Any?, fallback: String, allowHttp: Boolean, hasHeaders: Boolean): List<String> {
        val options = playerUrls(container).mapNotNull { choice ->
            TvBoxUrl.media(choice.uri, allowHttp)?.let { choice.copy(uri = it) }
        }.distinctBy(PlayerUrl::uri).take(16)
        val preferred = options.firstOrNull() ?: return listOfNotNull(TvBoxUrl.media(fallback, allowHttp))
        val best = bestQuality(options, preferred, hasHeaders)
        SpiderPlaybackEvidence.quality(options.size, best.height)
        return listOf(best.uri) + options.filter { it != best && (!hasHeaders || sameMediaOrigin(best.uri, it.uri)) }
            .map(PlayerUrl::uri)
    }
    private val explicitHeight = Regex("""(?i)(?<!\d)(\d{3,4})p(?!\d)""")
    private fun quality(label: String): Int? {
        explicitHeight.find(label)?.groupValues?.get(1)?.toIntOrNull()?.takeIf { it in 100..4320 }?.let { return it }
        HerrinFilmIdentityMatch.resolutionClaim(label)?.let { return it }
        val normalized = label.trim().lowercase(java.util.Locale.ROOT)
        if (normalized.isEmpty()) return null
        return when {
            "原画" in normalized || "原始" in normalized || "original" in normalized ||
                "source" in normalized || "remux" in normalized -> 4320
            "8k" in normalized || "4320" in normalized -> 4320
            "4k" in normalized || "2160" in normalized || "uhd" in normalized || "极清" in normalized -> 2160
            "2k" in normalized || "1440" in normalized || "qhd" in normalized -> 1440
            "蓝光" in normalized || "bluray" in normalized || "超清" in normalized ||
                "fhd" in normalized || "1080" in normalized -> 1080
            "高清" in normalized || "hd" in normalized || "720" in normalized -> 720
            "标清" in normalized || "sd" in normalized || "480" in normalized || "普清" in normalized -> 480
            "流畅" in normalized || "极速" in normalized || "省流" in normalized ||
                "preview" in normalized || "预览" in normalized || "低画质" in normalized ||
                "低清" in normalized || "260" in normalized || "200" in normalized -> 260
            else -> null
        }
    }

    private fun sameMediaOrigin(first: String, second: String): Boolean = runCatching {
        val primary = java.net.URI(first)
        val candidate = java.net.URI(second)
        primary.scheme.equals(candidate.scheme, true) &&
            primary.rawAuthority.equals(candidate.rawAuthority, true)
    }.getOrDefault(false)

    /** FongMi CatVod permits a URL string, alternating label/URL pairs, or Url.values. */
    private fun playerUrls(raw: Any?): List<PlayerUrl> = when (raw) {
        is String -> listOf(PlayerUrl(raw))
        is JSONArray -> (0 until minOf(raw.length(), 32)).map { index ->
            val previous = raw.optString(index - 1)
            // An unlabelled URL array is also valid. Never interpret a quality
            // marker in the preceding URL's path/query as this URL's label.
            val label = previous.takeUnless { it.contains("://") || it.startsWith("//") }
            PlayerUrl(raw.optString(index), label?.let(::quality))
        }
        is JSONObject -> {
            val choices = raw.optJSONArray("values") ?: JSONArray()
            val urls = (0 until minOf(choices.length(), 20)).map { index ->
                choices.optJSONObject(index)?.let { PlayerUrl(it.optString("v"), quality(it.optString("n"))) }
            }
            val selected = raw.optInt("position", 0)
            (listOfNotNull(urls.getOrNull(selected)) + urls.filterIndexed { i, _ -> i != selected }.filterNotNull())
        }
        else -> emptyList()
    }
}

/** A bounded catalog fallback for plugins whose home page has categories but no films. */
internal object SpiderCatalogBrowser {
    private const val MAX_CATEGORIES = 6

    fun browse(site: TvBoxSite, home: (Boolean) -> String, homeVideos: () -> String,
               category: (String) -> String): List<Film> {
        val failures = mutableListOf<String>()
        val categories = linkedMapOf<String, String>()
        var completedResponse = false

        fun attempt(label: String, block: () -> String): List<Film> {
            val payload = try { block() }
            catch (error: Exception) {
                failures += "$label：${SpiderFailureDetails.message(error).take(90)}"
                return emptyList()
            } catch (error: LinkageError) {
                failures += "$label：${SpiderFailureDetails.message(error).take(90)}"
                return emptyList()
            }
            if (payload.isBlank()) {
                completedResponse = true // Optional Spider home methods default to an empty string.
                return emptyList()
            }
            return try {
                val root = JSONObject(payload)
                completedResponse = true
                val groups = root.optJSONArray("class")
                if (groups != null) for (index in 0 until minOf(groups.length(), 80)) {
                    val group = groups.optJSONObject(index) ?: continue
                    val id = group.optString("type_id").trim().take(128)
                    if (id.isNotBlank()) categories.putIfAbsent(id,
                        group.optString("type_name").take(80))
                }
                SpiderVodCodec.listing(payload, site)
            } catch (error: Exception) {
                failures += "$label：返回内容不是有效影视 JSON"
                emptyList()
            }
        }

        // Pinned FongMi SiteApi always calls BOTH, in this order. The video
        // call can establish provider state even when home already has films.
        val homeFilms = attempt("首页", { home(true) })
        val videoFilms = attempt("首页推荐", homeVideos)
        videoFilms.takeIf { it.isNotEmpty() }?.let { return it }
        homeFilms.takeIf { it.isNotEmpty() }?.let { return it }
        // TVBox plugins differ on whether a filtered home call exposes a catalog.
        attempt("首页无筛选", { home(false) }).takeIf { it.isNotEmpty() }?.let { return it }

        val preferred = listOf("电影", "剧", "动漫", "综艺", "影视", "短剧")
        val ordered = categories.entries.sortedBy { entry ->
            if (preferred.any { entry.value.contains(it) }) 0 else 1
        }
        for ((id, name) in ordered.take(MAX_CATEGORIES)) {
            attempt("分类 ${name.ifBlank { id }.take(24)}", { category(id) })
                .takeIf { it.isNotEmpty() }?.let { return it }
        }
        // init has already succeeded. An optional, empty catalog must publish
        // that same runtime so search/login can continue without losing state.
        if (completedResponse) return emptyList()
        val reason = failures.take(3).joinToString("；").take(250)
        error(if (reason.isNotEmpty()) "Spider 无影片；$reason" else
            "Spider 首页及 ${minOf(categories.size, MAX_CATEGORIES)} 个分类均无影片")
    }
}

internal object SpiderNativeLibraryPlan {
    fun assetForAbi(abi: String): String? = when {
        abi.startsWith("arm64") -> "assets/ftyguard_v8.so"
        abi.startsWith("armeabi") -> "assets/ftyguard_v7.so"
        else -> null
    }

    // DexClassLoader's native library lookup requires the lib*.so basename.
    fun filenameForAsset(asset: String): String = "lib${asset.substringAfterLast('/')}"
}

/** Verifies the remote DEX container's declared MD5 before any class loading. */
internal object SpiderJarCache {
    private const val MAX_JAR_BYTES = 16 * 1024 * 1024
    private val md5Pattern = Regex("[0-9a-fA-F]{32}")
    private data class VerifiedJar(val file: File, val length: Long, val lastModified: Long, val md5: String)
    private data class VerifiedNative(val jarLength: Long, val jarLastModified: Long, val target: File?, val targetLength: Long)
    private val jarMemo = java.util.concurrent.ConcurrentHashMap<String, VerifiedJar>()
    private val nativeMemo = java.util.concurrent.ConcurrentHashMap<String, VerifiedNative>()

    fun obtain(context: Context, spec: String): File {
        val fragments = spec.split(";md5;", limit = 2)
        require(fragments.size == 2 && fragments[1].trim().matches(md5Pattern)) {
            "安全校验：此 Spider 源必须提供 ;md5; 加 32 位校验值"
        }
        val url = TvBoxUrl.normalize(fragments[0].trim())
            ?: error("Spider JAR 必须由 HTTPS 下载")
        val md5 = fragments[1].trim().lowercase()
        val folder = File(context.codeCacheDir, "herrin-spider")
        check(folder.isDirectory || folder.mkdirs()) { "无法创建 Spider 缓存目录" }
        val destination = File(folder, "$md5.jar")
        jarMemo[md5]?.let { cached ->
            if (cached.file.absolutePath == destination.absolutePath &&
                destination.isFile &&
                destination.length() == cached.length &&
                destination.lastModified() == cached.lastModified &&
                cached.md5 == md5) {
                return destination
            }
            jarMemo.remove(md5)
        }
        if (destination.isFile && validJar(destination, md5)) {
            check(destination.setReadOnly()) { "无法保护 Spider 缓存文件" }
            jarMemo[md5] = VerifiedJar(destination, destination.length(), destination.lastModified(), md5)
            return destination
        }
        val temporary = File(folder, "$md5.download")
        if (temporary.exists() && !temporary.delete()) error("无法清理旧下载")
        val connection = (URL(url).openConnection() as HttpURLConnection).apply {
            instanceFollowRedirects = false
            connectTimeout = 10_000
            readTimeout = 15_000
            setRequestProperty("Accept-Encoding", "identity")
        }
        try {
            check(connection.responseCode == 200) { "Spider 下载返回 HTTP ${connection.responseCode}" }
            check(connection.contentLengthLong <= MAX_JAR_BYTES) { "Spider 超过 16 MB 限制" }
            val md = MessageDigest.getInstance("MD5")
            var bytes = 0
            temporary.outputStream().use { output ->
                connection.inputStream.use { input ->
                    val buffer = ByteArray(8192)
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        bytes += read
                        check(bytes <= MAX_JAR_BYTES) { "Spider 下载超过 16 MB 限制" }
                        md.update(buffer, 0, read)
                        output.write(buffer, 0, read)
                    }
                }
            }
            check(bytes > 0 && md.digest().joinToString("") { "%02x".format(it) } == md5) {
                "Spider 文件 MD5 不一致，已拒绝加载"
            }
            check(isDexArchive(temporary)) { "Spider 文件不是包含 classes.dex 的 ZIP/APK" }
            if (destination.exists() && !destination.delete()) error("无法替换旧 Spider 缓存")
            check(temporary.renameTo(destination)) { "无法保存 Spider 缓存" }
            check(destination.setReadOnly()) { "无法保护 Spider 缓存文件" }
            jarMemo[md5] = VerifiedJar(destination, destination.length(), destination.lastModified(), md5)
            return destination
        } finally {
            connection.disconnect()
            if (temporary.exists()) temporary.delete()
        }
    }

    private fun validJar(file: File, expectedMd5: String): Boolean {
        if (file.length() !in 1..MAX_JAR_BYTES.toLong() || !isDexArchive(file)) return false
        val digest = MessageDigest.getInstance("MD5")
        file.inputStream().use { input ->
            val chunk = ByteArray(8192)
            while (true) {
                val read = input.read(chunk)
                if (read < 0) break
                digest.update(chunk, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) } == expectedMd5
    }

    private fun isDexArchive(file: File): Boolean = runCatching {
        ZipFile(file).use { it.getEntry("classes.dex") != null }
    }.getOrDefault(false)

    /** Some older protected CatVod packs ship JNI under assets rather than lib/<abi>. */
    fun nativeLibrary(context: Context, jar: File): File? {
        val abi = SpiderRuntimeCompat.processAbi().orEmpty()
        val entryName = SpiderNativeLibraryPlan.assetForAbi(abi)
            ?: return null // Never feed ARM machine code to an x86 emulator.
        val memoKey = "${jar.absolutePath}:$abi"
        nativeMemo[memoKey]?.let { cached ->
            if (jar.isFile && jar.length() == cached.jarLength && jar.lastModified() == cached.jarLastModified) {
                val target = cached.target
                if (target == null || (target.isFile && target.length() == cached.targetLength && target.canRead())) {
                    return target
                }
            }
            nativeMemo.remove(memoKey)
        }
        return ZipFile(jar).use { zip ->
            val entry = zip.getEntry(entryName) ?: run {
                nativeMemo[memoKey] = VerifiedNative(jar.length(), jar.lastModified(), null, 0L)
                return@use null
            }
            require(entry.size in 1..(512 * 1024L)) { "Spider native library size invalid" }
            val folder = File(context.codeCacheDir, "herrin-spider-native/${jar.nameWithoutExtension}")
            check(folder.isDirectory || folder.mkdirs()) { "无法创建 Spider native 缓存" }
            val target = File(folder, SpiderNativeLibraryPlan.filenameForAsset(entryName))
            // An equal-size stale/corrupted cache must not bypass the verified JAR.
            val expectedHash = zip.getInputStream(entry).use(::sha256)
            if (target.length() == entry.size && target.canRead() &&
                target.inputStream().use(::sha256).contentEquals(expectedHash)) {
                nativeMemo[memoKey] = VerifiedNative(jar.length(), jar.lastModified(), target, target.length())
                return@use target
            }
            val tmp = File(folder, "${target.name}.tmp")
            zip.getInputStream(entry).use { input ->
                FileOutputStream(tmp).use { output ->
                    val count = input.copyTo(output, 8192)
                    check(count == entry.size) { "Spider native library incomplete" }
                    output.fd.sync()
                }
            }
            if (target.exists()) check(target.delete()) { "无法更新 Spider native 缓存" }
            check(tmp.renameTo(target)) { "无法保存 Spider native library" }
            check(target.setReadOnly()) { "无法锁定 Spider native library" }
            check(target.inputStream().use(::sha256).contentEquals(expectedHash)) {
                "Spider native library integrity mismatch"
            }
            nativeMemo[memoKey] = VerifiedNative(jar.length(), jar.lastModified(), target, target.length())
            target
        }
    }

    private fun sha256(input: java.io.InputStream): ByteArray {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(8192)
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            digest.update(buffer, 0, count)
        }
        return digest.digest()
    }
}

internal object SpiderFailureDetails {
    /** Reflection wrappers must not hide the actual failing native/JNI dependency. */
    fun message(error: Throwable): String {
        return SpiderRuntimeCompat.failure(error)
    }
}

/** FongMi JarLoader.initDex: only a missing optional Init class is ignored. */
internal object SpiderInitPolicy {
    fun blocking(error: Throwable): Throwable? {
        if (error is ClassNotFoundException) return null
        return (error as? InvocationTargetException)?.targetException ?: error
    }
}

internal class SpiderInitializationFailure(cause: Throwable) :
    IllegalStateException("Spider 初始化失败", cause)

/**
 * FongMi/TV JarLoader/BaseLoader lifecycle and proxy dispatch, GPL-3.0, upstream
 * 5e191aaced194e5cac5668cc91908ecb65336222; HERRIN process/session adapters.
 * Modified 2026-11-01: Init error propagation, server-before-bootstrap ordering,
 * static dispatch, and ParseJob connection. Attribution: docs/m467/spider-proxy.md.
 * Modified 2026-11-05: pinned 305dff233cde512e2c83f71529b7c3ecfd61fefc
 * SpiderLoader.checkOpen/cacheSpider semantics for late worker initialization.
 * Worker epochs own resources, independently of the facade's source approval.
 */
internal class TvBoxSpiderWorker(private val context: Context) {
    var lastSearchCounts = 0 to 0
        private set
    var lastSearchQuick = false
        private set
    private val lifecycle = Any()
    private var epoch = 0L
    private var initializingProxy: NativeFongMiProxy? = null
    private var activeAuthority: SpiderFilmAuthority? = null
    private var activeGrant: String? = null
    private var localOriginSecret = java.util.UUID.randomUUID().toString()
    private data class JarRuntime(val jar: String, val secret: String, val loader: DexClassLoader,
        val staticOrigins: List<NativeFongMiProxy.StaticOrigin>, val sharedProxy: NativeFongMiProxy?)
    private var jarRuntime: JarRuntime? = null
    private val warmPool = SpiderWarmPool()
    private var active: Spider? = null
    private var activeKey: String? = null
    private var activeSiteKey: String? = null
    private var activeVipFlags: List<String> = emptyList()
    private var activeJsonParsers: List<TvBoxJsonParse> = emptyList()
    private var activePlaybackParsers: List<TvBoxPlaybackParser> = emptyList()
    private var activeDexLoader: DexClassLoader? = null
    private var activeScriptRuntime: FongMiScriptRuntimes? = null
    private var activeSiteHeaders: Map<String, String> = emptyMap()
    private var activeSiteClick: String = ""
    private var activeHttpHost: SpiderHttpSessionHost? = null
    private var activeNativeProxy: NativeFongMiProxy? = null
    private var activeNetworkTrace: AutoCloseable? = null

    private data class RetiredResources(
        val slots: List<SpiderWarmPool.SiteSlot>,
        val fallbackSpider: Spider?,
        val fallbackHttp: SpiderHttpSessionHost?,
        val fallbackRuntime: FongMiScriptRuntimes?,
        val proxies: List<NativeFongMiProxy>,
        val fallbackTrace: AutoCloseable?
    ) {
        fun release() {
            val tasks = mutableListOf<() -> Unit>()
            proxies.forEach { proxy -> tasks += { proxy.close() } }
            val slotSpiders = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<Spider, Boolean>())
            slots.forEach { slot ->
                slotSpiders.add(slot.spider)
                tasks += { SpiderRuntimeCompat.dispose(slot.spider) }
                tasks += { slot.scriptRuntime?.close(); Unit }
                tasks += { slot.httpHost.clear(); Unit }
                tasks += { slot.networkTrace?.close(); Unit }
            }
            if (fallbackSpider != null && fallbackSpider !in slotSpiders) {
                tasks += { SpiderRuntimeCompat.dispose(fallbackSpider) }
            }
            if (slots.none { it.scriptRuntime === fallbackRuntime }) tasks += { fallbackRuntime?.close(); Unit }
            if (slots.none { it.httpHost === fallbackHttp }) tasks += { fallbackHttp?.clear(); Unit }
            if (slots.none { it.networkTrace === fallbackTrace }) tasks += { fallbackTrace?.close(); Unit }
            SpiderRuntimeCompat.cleanup(tasks)
        }
    }

    private fun checkOpen(ticket: Long) = synchronized(lifecycle) {
        check(ticket == epoch) { "Spider 会话已关闭，请重新应用站点" }
        if (Thread.currentThread().isInterrupted) throw CancellationException("Spider 操作已取消")
    }

    private fun installProxy(ticket: Long, proxy: NativeFongMiProxy, initializing: Boolean = true) = synchronized(lifecycle) {
        checkOpen(ticket)
        proxy.setDiagnostic(object : NativeFongMiProxy.Diagnostic {
            override fun httpResponse(status: Int, range: Boolean) {
                SpiderProxyDiagnostics.response(context, status, range)
                HerrinPlaybackDiagnosticJournal.record("PROXY", "HTTP_RESPONSE", "STATUS=$status")
                if (range) HerrinPlaybackDiagnosticJournal.record("PROXY", "RANGE_REQUEST")
            }
            override fun failure(code: String) {
                HerrinPlaybackDiagnosticJournal.record("PROXY", code)
                SpiderProxyDiagnostics.failure(context, code)
            }
        })
        proxy.setManifestResolver(SpiderManifestReference(diagnostic = { code -> SpiderProxyDiagnostics.failure(context, code) }))
        if (initializing) initializingProxy = proxy
        CatVodProxy.set(proxy.port(), proxy.sessionToken())
    }

    private fun publishSlotLocked(slot: SpiderWarmPool.SiteSlot) {
        active = slot.spider
        activeKey = slot.key.sessionKey
        activeSiteKey = slot.site.key
        activeHttpHost = slot.httpHost
        activeNativeProxy = slot.proxy
        activeDexLoader = slot.loader
        activeScriptRuntime = slot.scriptRuntime
        activeNetworkTrace = slot.networkTrace
        activeVipFlags = slot.vipFlags
        activeJsonParsers = slot.jsonParsers
        activePlaybackParsers = slot.playbackParsers
        activeSiteHeaders = slot.siteHeaders
        activeSiteClick = slot.siteClick
        activeAuthority = slot.authority
        activeGrant = slot.key.originSecret
        initializingProxy = null
        CatVodProxy.set(slot.proxy.port(), slot.proxy.sessionToken())
    }

    private fun sameSiteConfig(a: TvBoxSite, b: TvBoxSite): Boolean =
        a.key == b.key && a.spiderApi == b.spiderApi && a.scriptApi == b.scriptApi &&
            a.jar == b.jar && a.extension == b.extension && a.headers == b.headers && a.click == b.click

    fun hasWarmSite(siteKey: String): Boolean = synchronized(lifecycle) {
        val grant = activeGrant ?: localOriginSecret
        warmPool.findBySite(siteKey, grant) != null
    }

    fun activateWarmSiteForIpc(siteKey: String): Boolean = synchronized(lifecycle) {
        val grant = activeGrant ?: localOriginSecret
        val slot = warmPool.findBySite(siteKey, grant) ?: return@synchronized false
        publishSlotLocked(slot)
        RuntimeDiagnostics.record("SPIDER", "SPIDER_RUNTIME_REUSED", identity = siteKey,
            evidence = JSONObject().put("poolSize", warmPool.size()))
        true
    }

    internal data class SearchExecutionResult(
        val films: List<Film>,
        val rawCount: Int,
        val quick: Boolean
    )

    /**
     * Executes searchContent directly against a site's warmed Spider slot without
     * mutating the global active slot, enabling safe bounded concurrent searches.
     */
    fun searchWarmSiteBlocking(site: TvBoxSite, query: String): SpiderResult<SearchExecutionResult> {
        val keyword = query.trim().take(120)
        if (keyword.length < 2) return SpiderResult.Failure("搜索关键词太短")
        val slot = synchronized(lifecycle) {
            val grant = activeGrant ?: localOriginSecret
            warmPool.findBySite(site.key, grant)
        } ?: return SpiderResult.Failure("Spider 站点尚未就绪")
        return try {
            val invocation = SpiderSearchInvocation.execute(site.quickSearch == 1 && site.searchable != 0) { quick ->
                SpiderOwnedMedia.concurrentSearch { slot.spider.searchContent(keyword, quick) }
            }
            val response = invocation.body
            SpiderSearchTrace.record(context, slot.spider, site, keyword.length, invocation)
            val root = SpiderVodCodec.searchRoot(response)
            val films = SpiderVodCodec.listing(response, site).map(slot.authority::sign)
            val rawCount = root.getJSONArray("list").length()
            DiscoveryProtocolTrace.record(
                site.key,
                if (invocation.quick) "SPIDER_SEARCH_QUICK" else "SPIDER_SEARCH_FALSE",
                rawCount,
                films.size,
                keyword
            )
            SpiderResult.Ready(SearchExecutionResult(films, rawCount, invocation.quick))
        } catch (exception: Exception) {
            SpiderResult.Failure("Spider 站点执行失败：" + SpiderFailureDetails.message(exception))
        } catch (error: LinkageError) {
            SpiderResult.Failure("Spider 插件不兼容：" + SpiderFailureDetails.message(error))
        }
    }

    /** A late factory owns its locals, never a newer session's global bridge. */
    private fun discardProxy(proxy: NativeFongMiProxy, closeProxy: Boolean = true) {
        synchronized(lifecycle) {
            // A failed first site can leave an initialized JAR but no listener.
            // Reuse its loader (including JNI), never the disposed HTTP server.
            if (closeProxy && jarRuntime?.sharedProxy === proxy) {
                jarRuntime = jarRuntime?.copy(sharedProxy = null)
            }
            if (initializingProxy === proxy) {
                initializingProxy = null
                if (closeProxy) CatVodProxy.set(-1, "")
            }
        }
        if (closeProxy) proxy.close()
    }

    private suspend fun <T> attempt(boot: Boolean = false, block: () -> T): SpiderResult<T> = try {
        withTimeoutOrNull(150_000) {
            SpiderResult.Ready(runInterruptible(Dispatchers.IO) { block() })
        } ?: run {
            close()
            SpiderResult.Failure("Spider 操作超时，请重新应用站点")
        }
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (exception: SpiderInitializationFailure) {
        SpiderFailureTrace.record(context, exception)
        SpiderResult.Failure("Spider 初始化失败（SOURCE_SPIDER_INITIALIZATION）：${SpiderFailureDetails.message(exception)}",
            bootFault = if (boot) SpiderBootFault.from(exception,SpiderStartupTrace.currentStage) else null)
    } catch (exception: Exception) {
        SpiderFailureTrace.record(context, exception)
        SpiderResult.Failure("Spider ${SpiderFailureDetails.message(exception)}",
            bootFault = if (boot) SpiderBootFault.from(exception,SpiderStartupTrace.currentStage) else null)
    } catch (error: LinkageError) {
        SpiderFailureTrace.record(context, error)
        SpiderResult.Failure("Spider ${SpiderFailureDetails.message(error)}",
            bootFault = if (boot) SpiderBootFault.from(error,SpiderStartupTrace.currentStage) else null)
    }

    suspend fun browse(site: TvBoxSite, config: TvBoxConfig.Single,
            originSecret: String = localOriginSecret, loadHome: Boolean = true,
            access: SpiderActivationAccess? = null, recoveringInit: Boolean = false): SpiderResult<List<Film>> {
        // Capture before dispatching to IO: a queued old browse cannot reopen
        // the worker after close. A fresh explicit browse receives a new epoch.
        val invocation = synchronized(lifecycle) { epoch }
        return attempt(boot = true) {
            fun load() = browseInSession(invocation, site, config, originSecret, loadHome, recoveringInit)
            if (access == null) load() else {
                // Hold the JVM lock entirely on this interruptible worker thread.
                // The service mutex still serializes every BROWSE/DETAILS/PLAY.
                val append = !loadHome && !SpiderRuntimeCompat.requiresExclusiveListenerCapture(site) && synchronized(lifecycle) {
                    val runtime = jarRuntime ?: return@synchronized false
                    val proxy = runtime.sharedProxy ?: return@synchronized false
                    val jar = site.jar ?: config.spiderJar ?: return@synchronized false
                    site.spiderApi != null && site.scriptApi == null && site.key.isNotBlank() &&
                        runtime.jar == jar && runtime.secret == originSecret && activeGrant == originSecret &&
                        runtime.loader === activeDexLoader && activeNativeProxy === proxy &&
                        proxy.isAlive && proxy.port() > 0 && !proxy.hasSite(site.key) &&
                        warmPool.permitsSibling(site, jar, originSecret, proxy)
                }
                access.run(append, ::load)
            }
        }
    }

    private fun browseInSession(invocation: Long, site: TvBoxSite,
            config: TvBoxConfig.Single, originSecret: String, loadHome: Boolean, recoveringInit: Boolean): List<Film> {
        val spiderApi = site.spiderApi
        val scriptApi = site.scriptApi
        if (spiderApi == null && scriptApi == null) error("站点没有可执行的 CatVod API")
        val jar = site.jar ?: config.spiderJar
        if (spiderApi != null && jar == null) error("配置没有 Spider JAR")
        val key = SpiderRuntimeCompat.sessionKey(jar.orEmpty(), site)
        val slotKey = SpiderWarmPool.SlotKey(key, originSecret)
        val (ticket, reused, retired) = synchronized(lifecycle) {
            checkOpen(invocation)
            val grantChanged = activeGrant != null && activeGrant != originSecret
            if (grantChanged) {
                val previous = detachLocked()
                return@synchronized Triple(epoch, null, previous)
            }
            if (scriptApi != null || jarRuntime?.jar != jar || jarRuntime?.secret != originSecret) {
                jarRuntime = null
            }
            if (key == activeKey && activeGrant == originSecret && active != null) {
                activeVipFlags = config.vipFlags.take(32)
                activeJsonParsers = config.jsonParsers.take(16)
                activePlaybackParsers = config.playbackParsers.take(24)
                RuntimeDiagnostics.record("SPIDER", "SPIDER_RUNTIME_REUSED", identity = site.key,
                    evidence = JSONObject().put("poolSize", warmPool.size()))
                HerrinPlaybackDiagnosticJournal.record("SPIDER", "INITIALIZE_REUSED")
                Triple(epoch, active, null)
            } else {
                val cachedSlot = warmPool.get(slotKey)?.takeIf { sameSiteConfig(it.site, site) }
                if (cachedSlot != null) {
                    cachedSlot.vipFlags = config.vipFlags.take(32)
                    cachedSlot.jsonParsers = config.jsonParsers.take(16)
                    cachedSlot.playbackParsers = config.playbackParsers.take(24)
                    cachedSlot.siteHeaders = site.headers
                    cachedSlot.siteClick = site.click
                    publishSlotLocked(cachedSlot)
                    RuntimeDiagnostics.record("SPIDER", "SPIDER_RUNTIME_REUSED", identity = site.key,
                        evidence = JSONObject().put("poolSize", warmPool.size()))
                    HerrinPlaybackDiagnosticJournal.record("SPIDER", "INITIALIZE_REUSED")
                    Triple(epoch, cachedSlot.spider, null)
                } else {
                    Triple(epoch, null, null)
                }
            }
        }
        retired?.release()
        checkOpen(ticket)
        val spider = reused ?: run {
            val networkTrace = synchronized(lifecycle) { checkOpen(ticket); SpiderNetworkTrace.start(context) }
            if (scriptApi != null) {
                Runtime.set(context.applicationContext)
                Runtime.setActivity(SpiderRuntimeActivityHost::activity)
                val host = SpiderHttpSessionHost()
                val runtime = FongMiScriptRuntimes(context)
                try {
                    val created = runtime.create(site, host)
                    val localProxy = NativeFongMiProxy(site.key, { params ->
                        synchronized(created) { created.proxy(params) }
                    }, null)
                    var evicted: SpiderWarmPool.SiteSlot? = null
                    try {
                        installProxy(ticket, localProxy, initializing = true)
                        checkOpen(ticket)
                        initialize { created.init(context, site.extension) }
                        val slot = SpiderWarmPool.SiteSlot(
                            key = slotKey,
                            site = site,
                            jar = null,
                            spider = created,
                            authority = SpiderFilmAuthority(site.key, key, originSecret),
                            httpHost = host,
                            proxy = localProxy,
                            ownsProxy = true,
                            scriptRuntime = runtime,
                            networkTrace = networkTrace,
                            vipFlags = config.vipFlags.take(32),
                            jsonParsers = config.jsonParsers.take(16),
                            playbackParsers = config.playbackParsers.take(24),
                            siteHeaders = site.headers,
                            siteClick = site.click
                        )
                        synchronized(lifecycle) {
                            checkOpen(ticket)
                            evicted = warmPool.put(slot)
                            publishSlotLocked(slot)
                        }
                        evicted?.let(warmPool::releaseEvicted)
                        RuntimeDiagnostics.record("SPIDER", "SPIDER_RUNTIME_INIT", identity = site.key,
                            evidence = JSONObject().put("poolSize", warmPool.size()))
                        created
                    } catch (error: Throwable) {
                        SpiderRuntimeCompat.cleanup(listOf(
                            { discardProxy(localProxy, closeProxy = true) }, { SpiderRuntimeCompat.dispose(created) }))
                        throw error
                    }
                } catch (error: Throwable) {
                    runtime.close()
                    host.clear()
                    networkTrace?.close()
                    throw error
                }
            } else {
            SpiderStartupTrace.mark(context, SpiderStartupTrace.Stage.DOWNLOAD)
            val jar = requireNotNull(jar)
            // An already loaded JAR holds its verified code and JNI libraries.
            // No archive scan or separate loader for another site in this grant.
            val cached = synchronized(lifecycle) {
                checkOpen(ticket)
                jarRuntime?.takeIf { it.jar == jar && it.secret == originSecret }
                    ?: warmPool.loadedJar(jar, originSecret)?.let { slot ->
                        JarRuntime(jar,originSecret,requireNotNull(slot.loader),slot.proxy.staticOrigins(),slot.proxy)
                    }
            }
            val httpHost = SpiderHttpSessionHost()
            Runtime.set(context.applicationContext)
            Runtime.setActivity(SpiderRuntimeActivityHost::activity)
            val loader = cached?.loader ?: run {
                val file = SpiderJarCache.obtain(context, jar)
                checkOpen(ticket)
                SpiderStartupTrace.mark(context, SpiderStartupTrace.Stage.NATIVE)
                val native = SpiderJarCache.nativeLibrary(context, file)
                val nativeFolder = SpiderRuntimeCompat.nativeDirectory(context, file) ?: native?.parentFile
                SpiderStartupTrace.mark(context, SpiderStartupTrace.Stage.LOADER)
                DexClassLoader(file.absolutePath, file.parentFile!!.absolutePath,
                    nativeFolder?.absolutePath ?: file.parentFile!!.absolutePath,
                    RuntimeModule.getSpiderClassLoader())
            }
            val created = java.util.concurrent.atomic.AtomicReference<Spider>()
            val callback = NativeFongMiProxy.SpiderCallback { params ->
                SpiderProxyDiagnostics.observe(context) { created.get()?.proxy(params) }
            }
            val sharedFromCache = cached?.sharedProxy?.takeIf { it.port() > 0 && it.isAlive }
            val ownsProxy = sharedFromCache == null
            val localProxy = sharedFromCache ?: run {
                val staticProxyMethod = runCatching {
                    loader.loadClass("com.github.catvod.spider.Proxy").getMethod("proxy", Map::class.java)
                }.getOrNull()?.takeIf { java.lang.reflect.Modifier.isStatic(it.modifiers) }
                val staticCallback = staticProxyMethod?.let { method ->
                    NativeFongMiProxy.SpiderCallback { params ->
                        SpiderProxyDiagnostics.observe(context) { method.invoke(null, params) as? Array<Any?> }
                    }
                }
                NativeFongMiProxy(site.key, callback, staticCallback).also { host ->
                    if (cached != null && host.hasStaticHandler()) host.inheritStaticOrigins(cached.staticOrigins)
                    host.ownedMedia = SpiderOwnedMedia(host, SpiderPlaybackEvidence::routeShape)
                }
            }
            try {
                if (sharedFromCache != null) {
                    sharedFromCache.registerSite(site.key, callback)
                }
                installProxy(ticket, localProxy, initializing = ownsProxy)
                val privateMedia = localProxy.ownedMedia as SpiderOwnedMedia
                SpiderStartupTrace.mark(context, SpiderStartupTrace.Stage.INITIALIZER)
                val initFailure = if (cached != null) null else runCatching {
                    privateMedia.captureAllowingAsyncBind(null) {
                        val initializer = loader.loadClass("com.github.catvod.spider.Init")
                        SpiderRuntimeCompat.withLoader(loader) {
                            initializer.getMethod("init", Context::class.java).invoke(null, context)
                        }
                    }
                }.exceptionOrNull()
                // A dead cold worker can leave posted initialization behind. Only on
                // recovery, give a new JAR one bounded looper turn before constructing
                // the first site. Do not extend the listener ownership window.
                if (cached == null && initFailure == null && recoveringInit) {
                    val barrier = java.util.concurrent.CountDownLatch(1)
                    val main = android.os.Handler(android.os.Looper.getMainLooper())
                    main.postDelayed({ barrier.countDown() }, 1_200L)
                    check(barrier.await(2, java.util.concurrent.TimeUnit.SECONDS)) { "Spider 初始化未完成" }
                    RuntimeDiagnostics.record("DETAIL", "SPIDER_INIT_SETTLED")
                }
                initFailure?.let { SpiderInitPolicy.blocking(it)?.let { cause ->
                    initialize { throw cause }
                } }
                checkOpen(ticket)
                synchronized(lifecycle) {
                    checkOpen(ticket)
                    if (jarRuntime?.sharedProxy !== localProxy) {
                        jarRuntime = JarRuntime(jar, originSecret, loader, localProxy.staticOrigins(), localProxy)
                    }
                }
                SpiderStartupTrace.mark(context, SpiderStartupTrace.Stage.CONSTRUCT)
                val spiderClass = loader.loadClass("com.github.catvod.spider.${spiderApi!!.removePrefix("csp_")}")
                fun createSpider(): Spider {
                    val instance = initialize { spiderClass.getDeclaredConstructor().newInstance() as Spider }
                    created.set(instance)
                    instance.siteKey = site.key
                    instance.net = Net(httpHost, site.key)
                    instance.local = Local(site.key)
                    SpiderStartupTrace.mark(context, SpiderStartupTrace.Stage.SPIDER_INIT)
                    checkOpen(ticket)
                    initialize { instance.init(context, site.extension) }
                    return instance
                }
                val spiderInstance = SpiderRuntimeCompat.withLoader(loader) {
                    if (SpiderRuntimeCompat.requiresExclusiveListenerCapture(site))
                        privateMedia.captureAllowingAsyncBind(site.key, ::createSpider)
                    else privateMedia.capture(site.key, ::createSpider)
                }
                val slot = SpiderWarmPool.SiteSlot(
                    key = slotKey,
                    site = site,
                    jar = jar,
                    spider = spiderInstance,
                    authority = SpiderFilmAuthority(site.key, key, originSecret),
                    httpHost = httpHost,
                    proxy = localProxy,
                    ownsProxy = ownsProxy,
                    loader = loader,
                    networkTrace = networkTrace,
                    vipFlags = config.vipFlags.take(32),
                    jsonParsers = config.jsonParsers.take(16),
                    playbackParsers = config.playbackParsers.take(24),
                    siteHeaders = site.headers,
                    siteClick = site.click
                )
                var evicted: SpiderWarmPool.SiteSlot? = null
                synchronized(lifecycle) {
                    checkOpen(ticket)
                    evicted = warmPool.put(slot)
                    publishSlotLocked(slot)
                }
                evicted?.let(warmPool::releaseEvicted)
                RuntimeDiagnostics.record("SPIDER", "SPIDER_RUNTIME_INIT", identity = site.key,
                    evidence = JSONObject().put("poolSize", warmPool.size()))
                spiderInstance
            } catch (error: Throwable) {
                if (sharedFromCache != null) sharedFromCache.unregisterSite(site.key)
                SpiderRuntimeCompat.cleanup(listOf({ discardProxy(localProxy, closeProxy = ownsProxy) },
                    { SpiderRuntimeCompat.dispose(created.get()) }, { httpHost.clear() }, { networkTrace?.close(); Unit }))
                throw error
            }
            }
        }
        // FongMi sends the root config's global VIP flags to playerContent.
        // Passing emptyList() prevented some plugins from generating the same
        // playable result as TVBox for an otherwise identical episode ID.
        synchronized(lifecycle) {
            checkOpen(ticket)
            activeVipFlags = config.vipFlags.take(32)
            activeJsonParsers = config.jsonParsers.take(16)
            activePlaybackParsers = config.playbackParsers.take(24)
            activeSiteHeaders = site.headers
            activeSiteClick = site.click
            activeAuthority = SpiderFilmAuthority(site.key, key, originSecret)
            activeGrant = originSecret
        }
        if (loadHome) SpiderStartupTrace.mark(context, SpiderStartupTrace.Stage.HOME)
        val films = if (!loadHome) emptyList() else SpiderCatalogBrowser.browse(site, { filter ->
            HerrinPlaybackDiagnosticJournal.record("SPIDER", if (filter) "HOME_FILTER" else "HOME_NO_FILTER")
            spider.homeContent(filter)
        }, {
            HerrinPlaybackDiagnosticJournal.record("SPIDER", "HOME_VIDEO")
            spider.homeVideoContent()
        }) { id ->
            HerrinPlaybackDiagnosticJournal.record("SPIDER", "HOME_CATEGORY")
            spider.categoryContent(id, "1", false, hashMapOf())
        }
        checkOpen(ticket)
        SpiderStartupTrace.mark(context, SpiderStartupTrace.Stage.READY)
        return synchronized(lifecycle) { checkOpen(ticket); activeAuthority!!.let { owner -> films.map(owner::sign) } }
    }

    /** Search only an active, explicitly user-approved Spider site. */
    suspend fun search(site: TvBoxSite, query: String): SpiderResult<List<Film>> = attempt {
        val keyword = query.trim().take(120)
        require(keyword.length >= 2) { "搜索关键词太短" }
        val spider = active ?: error("Spider 尚未由用户应用")
        require(site.key.isNotBlank() && site.key == activeSiteKey) {
            "拒绝在未应用的 Spider 站点自动检索"
        }
        val owner = activeAuthority ?: error("Spider 来源授权已失效")
        val invocation = SpiderSearchInvocation.execute(site.quickSearch == 1 && site.searchable != 0) { quick ->
            spider.searchContent(keyword, quick)
        }
        lastSearchQuick = invocation.quick
        val response = invocation.body
        SpiderSearchTrace.record(context, spider, site, keyword.length, invocation)
        val root = SpiderVodCodec.searchRoot(response)
        SpiderVodCodec.listing(response, site).map(owner::sign).also { films ->
            lastSearchCounts = root.getJSONArray("list").length() to films.size
            DiscoveryProtocolTrace.record(site.key, if(invocation.quick) "SPIDER_SEARCH_QUICK" else "SPIDER_SEARCH_FALSE", lastSearchCounts.first, films.size, keyword)
        }
    }

    suspend fun details(
        film: Film, access: SpiderActivationAccess? = null, activateSite: (() -> Unit)? = null
    ): SpiderResult<Film> = attempt {
        fun <T> exclusive(block: () -> T): T = if (access == null) block() else access.run(addOnly = false, block = block)
        exclusive {
            activateSite?.invoke()
            SpiderStartupTrace.mark(context, SpiderStartupTrace.Stage.DETAILS)
            val spider = active ?: error("站点 Spider 尚未加载")
            val owner = activeAuthority ?: error("Spider 来源授权已失效")
            owner.requireFilm(film)
            val vodId = film.spiderVodId ?: error("该影片不属于 Spider 站点")
            // A freshly rebound provider can open its media server while loading
            // the signed detail, before the first playerContent call.
            val local = activeNativeProxy?.ownedMedia as? SpiderOwnedMedia
            val site = requireNotNull(activeSiteKey)
            fun detail(): Film {
                val raw = try {
                    spider.detailContent(listOf(vodId))
                } catch (e: Exception) {
                    RuntimeDiagnostics.record("DETAIL", "SPIDER_DETAIL_CALL_FAILED", identity = site)
                    throw e
                }
                if (raw.isNullOrBlank()) {
                    RuntimeDiagnostics.record("DETAIL", "SPIDER_DETAIL_NO_BODY", identity = site)
                    error("Spider 详情未返回内容")
                }
                return try {
                    owner.sign(SpiderVodCodec.detail(raw, film))
                } catch (e: org.json.JSONException) {
                    RuntimeDiagnostics.record("DETAIL", "SPIDER_DETAIL_INVALID_JSON", identity = site)
                    throw e
                }
            }
            (if (local == null) detail() else local.capture(site, ::detail)).also {
                SpiderStartupTrace.mark(context, SpiderStartupTrace.Stage.READY)
            }
        }
    }

    /**
     * ParseJob and WebView resolution are suspending operations. Never nest
     * runBlocking inside the Spider worker's interruptible thread: cancellation
     * must reach ParseJob.stop() and browser teardown when a line is switched.
     */
    private suspend fun <T> attemptPlayback(foreground: Boolean, block: suspend () -> T): SpiderResult<T> = try {
        // The foreground service supervises the parsing and authorization phases
        // separately. An ordinary playback deadline must not revoke an active QR.
        if (foreground) SpiderResult.Ready(withContext(Dispatchers.IO) { block() })
        else withTimeoutOrNull(150_000L) {
            SpiderResult.Ready(withContext(Dispatchers.IO) { block() })
        } ?: run {
            close()
            SpiderResult.Failure("Spider 播放解析超时，请重新应用站点")
        }
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (exception: Exception) {
        SpiderPlaybackEvidence.workerFailure(exception)
        SpiderResult.Failure("Spider ${SpiderFailureDetails.message(exception)}")
    } catch (error: LinkageError) {
        SpiderPlaybackEvidence.workerFailure(error)
        SpiderResult.Failure("Spider ${SpiderFailureDetails.message(error)}")
    }

    private suspend fun resolvePlayerRaw(
        raw: String?, spider: Spider, selected: PlaybackLine,
        siteKey: String, localProxy: NativeFongMiProxy, allowHttp: Boolean
    ): PlaybackResult {
        SpiderPlaybackEvidence.structure(raw.orEmpty())
        HerrinPlaybackDiagnosticJournal.record("SPIDER", "PLAYER_CONTENT_RECEIVED", "EMPTY=${if (raw.isNullOrBlank()) 1 else 0}")
        if (raw.isNullOrBlank()) {
            return PlaybackResult.Unavailable("PARSE_NO_MEDIA_URL：Spider 没有返回本次授权的 HTTP(S) 直链")
        }
        // Pass the original CatVod proxy operation to the selected site's
        // authorized Java Spider. No old do= whitelist or second loopback.
        val nativeContent = NativeFongMiRoute.playerContent(raw, siteKey, localProxy)
            ?: run {
                val reason = NativeFongMiRoute.rejection(raw, siteKey, localProxy)
                SpiderPlaybackEvidence.rejection(reason)
                SpiderPlaybackEvidence.routeShape(NativeFongMiRoute.routeShape(raw, localProxy))
                return PlaybackResult.Unavailable(when (reason) {
                    "INVALID_JSON" -> "PARSE_INVALID_JSON：Spider 播放结果格式错误"
                    "NO_MEDIA" -> "PARSE_NO_MEDIA_URL：该版本未返回播放地址，请核对来源授权"
                    "INVALID_SHAPE" -> "PARSE_INVALID_RESULT：播放结果结构无效"
                    "UNSUPPORTED_URL", "URL_LIMIT" -> "PARSE_INVALID_URL：播放地址格式无效"
                    else -> "NATIVE_PROXY_ROUTE_REJECTED：本机代理无法接受本次线路（$reason）"
                })
            }
        val shape = NativeFongMiRoute.routeShape(raw, localProxy)
        if (shape.endsWith("_PROXY_SUFFIX") || shape == "ENCODED" || shape.endsWith("_UNSET_PROXY") ||
            shape.endsWith("_PLACEHOLDER_PROXY") || shape.startsWith("ARRAY_"))
            SpiderPlaybackEvidence.routeShape("BOUND_$shape")
        val resolved = PlaybackDiagnosticSession.stage("SPIDER", "PARSE_JOB") { FongMiParsePlayback.resolve(
                context = context,
                playerContent = nativeContent,
                flag = selected.title,
                jsonParsers = activeJsonParsers,
                allowHttp = allowHttp,
                siteHeaders = activeSiteHeaders,
                playbackParsers = activePlaybackParsers,
                loader = activeDexLoader,
                siteClick = activeSiteClick,
                vipFlags = activeVipFlags,
                videoCheck = if (spider.manualVideoCheck()) spider::isVideoFormat else null,
                normalizeMedia = { url ->
                    NativeFongMiRoute.url(url, siteKey, localProxy)
                }) }
        return when (resolved) {
            is PlaybackResult.Ready -> {
                val primary = NativeFongMiRoute.url(resolved.media.uri, siteKey, localProxy)
                if (primary == null) PlaybackResult.Unavailable(
                    "FongMi 解析后的媒体代理不属于已授权站点（NATIVE_PROXY_ROUTE_REJECTED）")
                else {
                    val alternates = resolved.media.alternateUris.mapNotNull {
                        NativeFongMiRoute.url(it, siteKey, localProxy)
                    }.filter { it != primary }.distinct()
                    PlaybackResult.Ready(resolved.media.copy(
                        uri = primary, alternateUris = alternates))
                }
            }
            is PlaybackResult.Unavailable -> resolved
        }
    }

    suspend fun play(film: Film, episode: Int, line: String, allowHttp: Boolean,
                     foregroundPlayback: Boolean = false,
                     access: SpiderActivationAccess? = null,
                     activateSite: (() -> Unit)? = null): PlaybackResult {
        val attemptResult = attemptPlayback(foregroundPlayback) {
            fun <T> exclusive(block: () -> T): T = if (access == null) block() else access.run(addOnly = false, block = block)
            val (spider, owner, selected, siteKey, localProxy) = runInterruptible(Dispatchers.IO) {
                exclusive {
                    activateSite?.invoke()
                    SpiderStartupTrace.mark(context, SpiderStartupTrace.Stage.PLAYER)
                    val s = active ?: error("站点 Spider 尚未加载")
                    val o = activeAuthority ?: error("Spider 来源授权已失效")
                    o.requireFilm(film)
                    val sel = film.playbackEpisodes.firstOrNull { it.number == episode }
                        ?.lines?.firstOrNull { it.id == line } ?: error("未找到 Spider 播放线路")
                    val sk = activeSiteKey.orEmpty()
                    val lp = activeNativeProxy
                    listOf(s, o, sel, sk, lp)
                }
            }.let { tuple ->
                val lp = tuple[4] as? NativeFongMiProxy
                    ?: return@attemptPlayback PlaybackResult.Unavailable(
                        "FongMi 原生 Spider 代理未启动（NATIVE_PROXY_NOT_RUNNING）")
                @Suppress("UNCHECKED_CAST")
                PlayContext(tuple[0] as Spider, tuple[1] as SpiderFilmAuthority, tuple[2] as PlaybackLine, tuple[3] as String, lp)
            }
            // CatVod Spider.playerContent is synchronous and may block in network
            // or plugin code. Keep it interruptible without wrapping the later
            // suspending ParseJob in runBlocking (which breaks cancellation).
            val localMedia = localProxy.ownedMedia as? SpiderOwnedMedia
            suspend fun invokePlayerContent(): Pair<String?, SpiderOwnedMedia.CaptureToken?> = PlaybackDiagnosticSession.stage("SPIDER", "PLAYER_CONTENT") {
                runInterruptible(Dispatchers.IO) {
                    exclusive {
                        // Legacy providers may call getActivity from their own main-thread
                        // callback. Attach the real host before entering playerContent, but
                        // only for explicitly admitted foreground playback.
                        if (foregroundPlayback && SpiderRuntimeActivityHost.activity() == null)
                            error("播放授权窗口无法打开，请重试")
                        SpiderNetworkTrace.event("PLAYER_CONTENT_ENTERED")
                        HerrinPlaybackDiagnosticJournal.record("SPIDER", "PLAYER_CONTENT_STARTED")
                        SpiderPlaybackEvidence.enteringContent()
                        val token = localMedia?.beginCapture()
                        val raw = spider.playerContent(selected.title, selected.uri, activeVipFlags)
                        localMedia?.finishCapture(token, siteKey)
                        raw to token
                    }
                }
            }
            suspend fun resolveWithCapture(raw: String?, token: SpiderOwnedMedia.CaptureToken?): PlaybackResult {
                // Capture any listener bound by a provider worker thread just after playerContent returned.
                if (localMedia != null && token != null) {
                    runInterruptible(Dispatchers.IO) { exclusive { localMedia.finishCapture(token, siteKey) } }
                }
                val initial = resolvePlayerRaw(raw, spider, selected, siteKey, localProxy, allowHttp)
                if (initial is PlaybackResult.Unavailable && token != null && localMedia != null &&
                    initial.reason.contains("NATIVE_PROXY_ROUTE_REJECTED")) {
                    for (delayMs in longArrayOf(60L, 100L, 140L)) {
                        kotlinx.coroutines.delay(delayMs)
                        val captured = runInterruptible(Dispatchers.IO) { exclusive { localMedia.finishCapture(token, siteKey) } }
                        if (captured) {
                            return resolvePlayerRaw(raw, spider, selected, siteKey, localProxy, allowHttp)
                        }
                    }
                }
                return initial
            }
            val (firstRaw, firstToken) = invokePlayerContent()
            var healthy = resolveWithCapture(firstRaw, firstToken)
            if (foregroundPlayback && healthy is PlaybackResult.Unavailable) {
                val dialogCompleted = runInterruptible(Dispatchers.IO) {
                    exclusive {
                        val token = localMedia?.beginCapture()
                        val shown = SpiderRuntimeActivityHost.awaitLegacyDialogIfShown()
                        if (shown) localMedia?.finishCapture(token, siteKey)
                        shown
                    }
                }
                if (dialogCompleted) {
                    val (secondRaw, secondToken) = invokePlayerContent()
                    healthy = resolveWithCapture(secondRaw, secondToken)
                }
            }
            SpiderStartupTrace.mark(context, SpiderStartupTrace.Stage.READY)
            if (healthy is PlaybackResult.Ready) healthy.copy(media = healthy.media.copy(
                mediaId = owner.mediaId(film, episode, line))) else healthy
        }
        return when (attemptResult) {
            is SpiderResult.Ready -> attemptResult.value
            is SpiderResult.Failure -> PlaybackResult.Unavailable(attemptResult.message)
        }
    }

    private data class PlayContext(
        val spider: Spider,
        val owner: SpiderFilmAuthority,
        val selected: PlaybackLine,
        val siteKey: String,
        val localProxy: NativeFongMiProxy
    )

    /** Revoke the outgoing media capability without disposing the authorized source. */
    fun releasePlayback() = synchronized(lifecycle) {
        activeNativeProxy?.let { proxy ->
            CatVodProxy.set(proxy.port(), proxy.renewPlaybackCapability())
            HerrinPlaybackDiagnosticJournal.record("PROXY", "SESSION_ROTATED")
        }
    }

    fun close() = synchronized(lifecycle) {
        jarRuntime = null
        localOriginSecret = java.util.UUID.randomUUID().toString()
        detachLocked()
    }.release()

    /** Detach atomically; never hold the lifecycle monitor across plugin code. */
    private fun detachLocked(): RetiredResources {
        epoch++
        val slots = warmPool.drainAll()
        val allProxies = (listOfNotNull(activeNativeProxy, initializingProxy, jarRuntime?.sharedProxy) +
            slots.map { it.proxy }).distinct()
        val retired = RetiredResources(slots, active, activeHttpHost, activeScriptRuntime,
            allProxies, activeNetworkTrace)
        jarRuntime = null
        initializingProxy = null
        activeNetworkTrace = null
        activeNativeProxy = null
        CatVodProxy.set(-1, "")
        active = null
        activeAuthority = null
        activeGrant = null
        activeKey = null
        activeSiteKey = null
        activeVipFlags = emptyList()
        activeJsonParsers = emptyList()
        activePlaybackParsers = emptyList()
        activeDexLoader = null
        activeScriptRuntime = null
        activeSiteHeaders = emptyMap()
        activeSiteClick = ""
        activeHttpHost = null
        return retired
    }

    private fun proxyErrorStatus(error: Throwable): Int =
        if (RuntimeModule.MissingException.find(error) != null) 503 else 502

    private inline fun <T> initialize(block: () -> T): T = try { block() }
    catch (error: Throwable) {
        if (error is CancellationException || error is VirtualMachineError || error is ThreadDeath) throw error
        throw SpiderInitializationFailure(error)
    }
}
