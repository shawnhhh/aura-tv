package tv.herrin.app

import android.content.Context
import androidx.media3.common.C
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import org.mozilla.universalchardet.UniversalDetector
import java.io.ByteArrayInputStream
import java.io.File
import java.net.InetAddress
import java.net.URI
import java.net.URLEncoder
import java.nio.charset.Charset
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.zip.ZipInputStream

internal data class OnlineSubtitleCandidate(
    val id: String,
    val title: String,
    val language: String,
    val format: String,
    val downloadUrl: String,
    val sourceName: String,
    val precise: Boolean = false,
    val selectedSeason: Int? = null,
    val selectedEpisode: Int? = null,
    val providerDurationMs: Long? = null,
    val providerScore: Double? = null
) {
    // A provider's item title can differ from its linked file. A conflict
    // invalidates both, and query parameters never constitute episode evidence.
    internal fun markers(): SubtitleEpisode.Markers {
        val file = runCatching { URI(downloadUrl).path?.substringAfterLast('/') }.getOrNull().orEmpty()
        return SubtitleEpisode.read(title.take(512) + " " + file.take(512))
    }

    internal fun family(): String = SubtitleEpisode.family(title).ifBlank {
        val file = runCatching { URI(downloadUrl).path?.substringAfterLast('/') }.getOrNull().orEmpty()
        SubtitleEpisode.family(file)
    }

    val mimeType: String
        get() = when (format.lowercase(Locale.ROOT)) {
            "ass", "ssa" -> "text/x-ssa"
            "vtt", "webvtt" -> "text/vtt"
            else -> "application/x-subrip"
        }

    val displayLabel: String
        get() {
            val langTag = when {
                title.contains("双语") || title.contains("中英") || language.contains("zh-en") -> "中英"
                language.startsWith("zh", true) || language.contains("chi", true) ||
                    title.contains("中字") || title.contains("简体") || title.contains("繁体") -> "中文"
                language.startsWith("en", true) || language.contains("eng", true) -> "英语"
                else -> "在线"
            }
            val fmt = format.uppercase(Locale.ROOT).ifBlank { "SRT" }
            val cleanTitle = title.trim().take(34)
            return (if (precise) "精准 · " else "") + if (cleanTitle.isNotBlank()) "$langTag · $fmt · $cleanTitle" else "$langTag · $fmt · $sourceName"
        }
}

/**
 * No-registration aggregated online subtitle search (Xunlei Oracle + SubtitleCat public HTML).
 * Downloads subtitles into app-private cache, extracts ZIPs if needed, detects GBK/UTF-16/UTF-8
 * with juniversalchardet, and converts to UTF-8 for clean Media3 rendering.
 */
internal object OnlineSubtitleSearch {
    private const val MAX_SUBTITLE_BYTES = 5 * 1024 * 1024
    private const val USER_AGENT = "Mozilla/5.0 (Linux; Android 14; TV) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36"

    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(6, TimeUnit.SECONDS)
            .callTimeout(8, TimeUnit.SECONDS)
            .followRedirects(true)
            .build()
    }

    internal fun buildQueries(
        title: String,
        originalTitle: String = "",
        season: Int? = null,
        episode: Int? = null
    ): List<String> {
        val primary = ArtworkTitle.searchQuery(title).trim()
        val secondary = ArtworkTitle.searchQuery(originalTitle).trim()
        val se = if (season != null && episode != null && season >= 0 && episode > 0) {
            "S%02dE%02d".format(Locale.ROOT, season, episode)
        } else if (episode != null && episode > 0) {
            "E%02d".format(Locale.ROOT, episode)
        } else ""
        val out = linkedSetOf<String>()
        if (primary.isNotBlank()) {
            out += if (se.isNotBlank()) "$primary $se" else primary
        }
        if (secondary.isNotBlank() && !secondary.equals(primary, ignoreCase = true)) {
            out += if (se.isNotBlank()) "$secondary $se" else secondary
        }
        if (se.isNotBlank() && primary.isNotBlank() && season != null)
            out += "$primary 第${season}季 第${episode}集"
        return out.take(3)
    }

    suspend fun search(
        title: String,
        originalTitle: String = "",
        season: Int? = null,
        episode: Int? = null,
        xunleiEndpoint: String = "https://api-shoulei-ssl.xunlei.com/oracle/subtitle",
        subtitleCatBase: String = "https://www.subtitlecat.com",
        release: SubtitleRelease = SubtitleRelease(title, originalTitle, "", null, null, season, episode, null, null),
        provider: String? = null
    ): List<OnlineSubtitleCandidate> = withContext(Dispatchers.IO) {
        val queries = buildQueries(title, originalTitle, season, episode)
        if (queries.isEmpty()) return@withContext emptyList()
        val started = System.nanoTime()
        RuntimeDiagnostics.record("SUBTITLES", "ONLINE_SEARCH_STARTED", "QUERIES" to queries.size.toLong())
        coroutineScope {
            val failures = java.util.concurrent.atomic.AtomicInteger()
            fun query(block: () -> List<OnlineSubtitleCandidate>): List<OnlineSubtitleCandidate> = try {
                block()
            } catch (cancel: kotlinx.coroutines.CancellationException) {
                throw cancel
            } catch (failure: Exception) {
                if (failures.incrementAndGet() == 1) {
                    RuntimeDiagnostics.record("SUBTITLES", "ONLINE_PROVIDER_FAILED", level = "WARN", error = failure)
                }
                emptyList()
            }
            val xunleiJobs = queries.take(if (provider == null || provider == "xl") 3 else 0).map { q ->
                async { query { queryXunlei(q, xunleiEndpoint) } }
            }
            // SubtitleCat primarily indexes original/English titles; prefer a Latin query when available.
            val catQuery = queries.firstOrNull { q -> q.any { it in 'A'..'Z' || it in 'a'..'z' } &&
                q.none { ch -> Character.UnicodeScript.of(ch.code) == Character.UnicodeScript.HAN } }
                ?: queries.first()
            val catJob: kotlinx.coroutines.Deferred<List<OnlineSubtitleCandidate>>? = if (provider == null || provider == "sc") async {
                query { querySubtitleCat(catQuery, subtitleCatBase, season, episode) }
            } else null
            val merged = xunleiJobs.flatMap { it.await() } + catJob?.await().orEmpty()
            val ranked = rankCandidates(merged, season, episode, release)
                .distinctBy { it.downloadUrl }.distinctBy { it.id }
            ranked.firstOrNull()?.let {
                val evidence = SubtitleMatching.evaluate(release, it)
                RuntimeDiagnostics.record("SUBTITLES", "MATCH_BASIS",
                    "MATCH_MASK" to evidence.evidence.toLong(), "CONFLICT_MASK" to evidence.conflicts.toLong(),
                    "PRECISE" to if (evidence.precise) 1L else 0L,
                    "DURATION_MS" to (release.durationMs ?: -1L))
            }
            RuntimeDiagnostics.record(
                "SUBTITLES",
                "ONLINE_SEARCH_DONE",
                "RAW_COUNT" to merged.size.toLong(), "REQUEST_ERRORS" to failures.get().toLong(),
                "SEASON" to (season ?: -1).toLong(), "EPISODE" to (episode ?: -1).toLong(),
                "COUNT" to ranked.size.toLong(),
                "MS" to ((System.nanoTime() - started) / 1_000_000L).coerceAtMost(99_999L)
            )
            if (provider != null && ranked.isEmpty() && failures.get() > 0)
                throw java.io.IOException("Subtitle service request failed")
            ranked
        }
    }

    internal fun parseXunleiJson(body: String): List<OnlineSubtitleCandidate> {
        val root = runCatching { JSONObject(body) }.getOrNull() ?: return emptyList()
        val array = root.optJSONArray("data") ?: return emptyList()
        val results = mutableListOf<OnlineSubtitleCandidate>()
        for (i in 0 until minOf(array.length(), 40)) {
            val obj = array.optJSONObject(i) ?: continue
            val url = obj.optString("url").trim()
            if (!isSafePublicUrl(url)) continue
            val ext = obj.optString("ext").trim().lowercase(Locale.ROOT)
                .ifBlank { extensionFromUrl(url) }
            if (ext !in setOf("srt", "ass", "ssa", "vtt", "zip")) continue
            val primaryName = obj.optString("name").trim()
            val extraName = obj.optString("extra_name").trim()
            val name = when {
                primaryName.isNotBlank() && extraName.isNotBlank() && !primaryName.contains(extraName, true) ->
                    "$primaryName $extraName".take(200)
                primaryName.isNotBlank() -> primaryName
                extraName.isNotBlank() -> extraName
                else -> "迅雷字幕 ${i + 1}"
            }
            val langs = obj.optJSONArray("languages")?.let { arr ->
                (0 until arr.length()).mapNotNull { arr.optString(it).takeIf(String::isNotBlank) }
            }.orEmpty()
            val lang = inferLanguage(name, langs.joinToString(","))
            val id = obj.optString("cid").ifBlank { sha256Hex(url).take(12) }
            val durationMs = obj.optLong("duration", 0L).takeIf { it > 0L }
            val rating = obj.optDouble("score", Double.NaN).takeIf { it.isFinite() && it >= 0.0 }
            results += OnlineSubtitleCandidate(
                id = "xl:$id",
                title = name,
                language = lang,
                format = if (ext == "zip") "srt" else ext,
                downloadUrl = url,
                sourceName = "迅雷",
                providerDurationMs = durationMs,
                providerScore = rating
            )
        }
        return results
    }

    private fun queryXunlei(query: String, endpoint: String): List<OnlineSubtitleCandidate> {
        val encoded = URLEncoder.encode(query, "UTF-8")
        val sep = if ('?' in endpoint) "&" else "?"
        val url = "$endpoint${sep}name=$encoded"
        val req = Request.Builder().url(url).header("User-Agent", USER_AGENT).build()
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw java.io.IOException("Subtitle search failed")
            val body = resp.body?.string().orEmpty()
            if (JSONObject(body).optJSONArray("data") == null) throw java.io.IOException("Invalid subtitle response")
            return parseXunleiJson(body)
        }
    }

    internal fun parseSubtitleCatSearchHtml(html: String, baseUrl: String): List<Pair<String, String>> {
        val linkRegex = Regex("""href=["'](/subs/[^"']+\.html)["'][^>]*>([^<]{2,120})</a>""", RegexOption.IGNORE_CASE)
        val cleanBase = baseUrl.trimEnd('/')
        return linkRegex.findAll(html).map { m ->
            "$cleanBase${m.groupValues[1]}" to m.groupValues[2].trim()
        }.distinctBy { it.first }.take(4).toList()
    }

    internal fun parseSubtitleCatDetailHtml(html: String, baseUrl: String, pageTitle: String): List<OnlineSubtitleCandidate> {
        val downloadRegex = Regex("""href=["'](/subs/[^"']+\.(?:srt|vtt|ass))["']""", RegexOption.IGNORE_CASE)
        val cleanBase = baseUrl.trimEnd('/')
        val results = mutableListOf<OnlineSubtitleCandidate>()
        for (match in downloadRegex.findAll(html)) {
            val path = match.groupValues[1]
            val lower = path.lowercase(Locale.ROOT)
            val isChinese = lower.contains("-zh") || lower.contains("zh-cn") || lower.contains("zh-tw") || lower.contains("chi")
            val isEnglish = lower.contains("-en") || lower.contains("orig")
            if (!isChinese && !isEnglish) continue
            val fullUrl = "$cleanBase$path"
            if (!isSafePublicUrl(fullUrl)) continue
            val ext = extensionFromUrl(fullUrl).ifBlank { "srt" }
            val lang = if (isChinese) "zh" else "en"
            results += OnlineSubtitleCandidate(
                id = "sc:${sha256Hex(fullUrl).take(12)}",
                title = pageTitle,
                language = lang,
                format = ext,
                downloadUrl = fullUrl,
                sourceName = "SubtitleCat"
            )
            if (results.size >= 4) break
        }
        return results
    }

    private fun querySubtitleCat(query: String, baseUrl: String, season: Int?, episode: Int?): List<OnlineSubtitleCandidate> {
        val encoded = URLEncoder.encode(query, "UTF-8")
        val searchUrl = "${baseUrl.trimEnd('/')}/index.php?search=$encoded"
        val req = Request.Builder().url(searchUrl).header("User-Agent", USER_AGENT).build()
        val pages = client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw java.io.IOException("Subtitle search failed")
            parseSubtitleCatSearchHtml(resp.body?.string().orEmpty(), baseUrl)
        }
        val out = mutableListOf<OnlineSubtitleCandidate>()
        var detailFailed = false
        for ((pageUrl, pageTitle) in pages.filter { (_, label) ->
            if (episode == null) true else {
                val hint = SubtitleEpisode.read(label)
                !hint.multiple && (hint.season == null || hint.season == season) &&
                    (hint.episode == null || hint.episode == episode)
            }
        }.take(3)) {
            if (!isSafePublicUrl(pageUrl)) continue
            val detailReq = Request.Builder().url(pageUrl)
                .header("User-Agent", USER_AGENT)
                .header("Referer", "${baseUrl.trimEnd('/')}/")
                .build()
            runCatching {
                client.newCall(detailReq).execute().use { resp ->
                    if (!resp.isSuccessful) detailFailed = true else {
                        out += parseSubtitleCatDetailHtml(resp.body?.string().orEmpty(), baseUrl, pageTitle)
                            .filter { episode == null || it.markers().matches(season, episode) }
                    }
                }
            }.onFailure { detailFailed = true }
            if (out.size >= 6) break
        }
        if (detailFailed && out.isEmpty()) throw java.io.IOException("Subtitle detail failed")
        return out
    }

    internal fun rankCandidates(
        items: List<OnlineSubtitleCandidate>,
        season: Int?,
        episode: Int?,
        release: SubtitleRelease = SubtitleRelease("", "", "", null, null, season, episode, null, null)
    ): List<OnlineSubtitleCandidate> = items
        .filter { episode == null || it.markers().matches(season, episode) }
        .map { it to SubtitleMatching.evaluate(release, it) }
        .filterNot { (_, match) -> match.conflicts and SubtitleMatching.CONFLICT_WRONG_SHOW != 0 }
        .sortedWith(compareByDescending<Pair<OnlineSubtitleCandidate, SubtitleMatching.Match>> { it.second.precise }
            .thenByDescending { it.second.evidence and 1 != 0 }
            .thenByDescending { it.second.score })
        .map { (item, match) -> item.copy(precise = match.precise,
            selectedSeason = season, selectedEpisode = episode) }

    internal fun detectContentFormat(utf8Bytes: ByteArray, fallbackExt: String): String? {
        if (utf8Bytes.isEmpty()) return null
        val sample = String(utf8Bytes, 0, minOf(utf8Bytes.size, 4096), StandardCharsets.UTF_8)
            .trimStart('\uFEFF', ' ', '\t', '\r', '\n')
        if (sample.isEmpty()) return null
        val lower = sample.lowercase(Locale.ROOT)
        if (lower.startsWith("<!doctype") || lower.startsWith("<html") ||
            lower.startsWith("<head") || lower.contains("<body") ||
            (lower.startsWith("{") && lower.contains("\"error\""))) {
            return null
        }
        return when {
            lower.startsWith("webvtt") -> "vtt"
            lower.contains("[script info]") || lower.contains("dialogue:") -> "ass"
            sample.contains("-->") -> if (fallbackExt.equals("vtt", true)) "vtt" else "srt"
            fallbackExt.lowercase(Locale.ROOT) in setOf("srt", "ass", "ssa", "vtt") &&
                sample.count { it == '\u0000' } == 0 -> fallbackExt.lowercase(Locale.ROOT)
            else -> null
        }
    }

    internal fun canonicalFileUri(file: File): String {
        val raw = file.toURI().toString()
        return if (raw.startsWith("file:/") && !raw.startsWith("file:///")) {
            "file:///" + raw.removePrefix("file:/")
        } else raw
    }

    suspend fun downloadToCache(
        context: Context,
        candidate: OnlineSubtitleCandidate,
        allowLoopbackForTest: Boolean = false
    ): AuthorizedSubtitle? = withContext(Dispatchers.IO) {
        if (!allowLoopbackForTest && !isSafePublicUrl(candidate.downloadUrl)) {
            RuntimeDiagnostics.record("SUBTITLES", "ONLINE_DOWNLOAD_FAILED", "REASON" to 1L)
            return@withContext null
        }
        val reqBuilder = Request.Builder().url(candidate.downloadUrl).header("User-Agent", USER_AGENT)
        if (candidate.downloadUrl.contains("subtitlecat.com", ignoreCase = true)) {
            reqBuilder.header("Referer", "https://www.subtitlecat.com/")
        }
        val rawBytes = client.newCall(reqBuilder.build()).execute().use { resp ->
            if (!resp.isSuccessful) {
                RuntimeDiagnostics.record("SUBTITLES", "ONLINE_DOWNLOAD_FAILED", "HTTP" to resp.code.toLong())
                return@withContext null
            }
            val stream = resp.body?.byteStream() ?: return@withContext null
            readBounded(stream, MAX_SUBTITLE_BYTES) ?: return@withContext null
        }
        if (rawBytes.isEmpty()) {
            RuntimeDiagnostics.record("SUBTITLES", "ONLINE_DOWNLOAD_FAILED", "REASON" to 2L)
            return@withContext null
        }
        val (contentBytes, resolvedExt) = extractIfZip(rawBytes, candidate.format,
            candidate.selectedSeason, candidate.selectedEpisode) ?: run {
            RuntimeDiagnostics.record("SUBTITLES", "ONLINE_DOWNLOAD_FAILED", "REASON" to 3L)
            return@withContext null
        }
        val utf8Bytes = normalizeToUtf8(contentBytes)
        val ext = detectContentFormat(utf8Bytes, resolvedExt) ?: run {
            RuntimeDiagnostics.record("SUBTITLES", "ONLINE_DOWNLOAD_FAILED", "REASON" to 4L)
            return@withContext null
        }
        val dir = File(context.cacheDir, "online-subtitles").apply { mkdirs() }
        pruneCache(dir)
        val cacheKey = candidate.downloadUrl + "|" + candidate.selectedSeason + "|" + candidate.selectedEpisode
        val outFile = File(dir, "${sha256Hex(cacheKey).take(20)}.$ext")
        outFile.writeBytes(utf8Bytes)
        val mime = when (ext) {
            "ass", "ssa" -> "text/x-ssa"
            "vtt" -> "text/vtt"
            else -> "application/x-subrip"
        }
        RuntimeDiagnostics.record(
            "SUBTITLES",
            "ONLINE_DOWNLOAD_OK",
            "BYTES" to utf8Bytes.size.toLong(),
            evidence = JSONObject().put("format", ext)
        )
        AuthorizedSubtitle(
            language = candidate.language.ifBlank { "zh" },
            title = candidate.displayLabel,
            uri = canonicalFileUri(outFile),
            rawFlag = C.SELECTION_FLAG_DEFAULT,
            mimeType = mime
        )
    }

    internal fun extractIfZip(bytes: ByteArray, defaultExt: String, season: Int? = null,
                              episode: Int? = null): Pair<ByteArray, String>? {
        val isZip = bytes.size >= 4 && bytes[0] == 0x50.toByte() && bytes[1] == 0x4B.toByte() &&
            bytes[2] == 0x03.toByte() && bytes[3] == 0x04.toByte()
        if (!isZip) return bytes to defaultExt.ifBlank { "srt" }
        var bestBytes: ByteArray? = null
        var bestExt = "srt"
        var bestScore = Int.MIN_VALUE
        var files = 0
        var exact = false
        ZipInputStream(ByteArrayInputStream(bytes)).use { zis ->
            var entry = zis.nextEntry
            while (entry != null) {
                if (!entry.isDirectory) {
                    val name = entry.name.lowercase(Locale.ROOT)
                    val ext = name.substringAfterLast('.', "")
                    if (ext in setOf("ass", "ssa", "srt", "vtt")) {
                        files++
                        val marker = if (episode == null) null else SubtitleEpisode.read(name)
                        val matches = marker?.matches(season, episode) == true
                        val anonymous = marker != null && !marker.multiple && marker.episodes.isEmpty() &&
                            (marker.season == null || marker.season == season)
                        if (episode != null && !matches && !anonymous) {
                            zis.closeEntry()
                            entry = zis.nextEntry
                            continue
                        }
                        val extracted = readBounded(zis, MAX_SUBTITLE_BYTES)
                        if (extracted != null && extracted.isNotEmpty()) {
                            var score = if (matches) 100 else 0
                            if (name.contains("chs") || name.contains("zh") || name.contains("简") || name.contains("双语")) score += 30
                            if (ext == "ass" || ext == "srt") score += 10
                            if (score > bestScore) {
                                bestScore = score
                                exact = matches
                                bestBytes = extracted
                                bestExt = ext
                            }
                        }
                    }
                }
                zis.closeEntry()
                entry = zis.nextEntry
            }
        }
        // Only a single unlabeled file can inherit an exact outer label.
        if (episode != null && !exact && files != 1) return null
        return bestBytes?.let { it to bestExt }
    }

    internal fun normalizeToUtf8(bytes: ByteArray): ByteArray {
        if (bytes.size >= 3 && bytes[0] == 0xEF.toByte() && bytes[1] == 0xBB.toByte() && bytes[2] == 0xBF.toByte()) {
            return bytes.copyOfRange(3, bytes.size)
        }
        if (bytes.size >= 2 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte()) {
            return String(bytes, 2, bytes.size - 2, StandardCharsets.UTF_16LE).toByteArray(StandardCharsets.UTF_8)
        }
        if (bytes.size >= 2 && bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte()) {
            return String(bytes, 2, bytes.size - 2, StandardCharsets.UTF_16BE).toByteArray(StandardCharsets.UTF_8)
        }
        val detector = UniversalDetector(null)
        detector.handleData(bytes, 0, minOf(bytes.size, 65_536))
        detector.dataEnd()
        val detected = detector.detectedCharset
        if (detected == null || detected.equals("UTF-8", ignoreCase = true) || detected.equals("US-ASCII", ignoreCase = true)) {
            return bytes
        }
        val charset = runCatching {
            val mapped = if (detected.equals("GB2312", true) || detected.equals("GBK", true)) "GB18030" else detected
            Charset.forName(mapped)
        }.getOrNull() ?: return bytes
        return String(bytes, charset).toByteArray(StandardCharsets.UTF_8)
    }

    private fun readBounded(stream: java.io.InputStream, maxBytes: Int): ByteArray? {
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(8192)
        var total = 0
        while (true) {
            val n = stream.read(buf)
            if (n <= 0) break
            total += n
            if (total > maxBytes) return null
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    private fun pruneCache(dir: File) {
        val files = dir.listFiles()?.sortedByDescending { it.lastModified() }.orEmpty()
        files.drop(24).forEach { runCatching { it.delete() } }
    }

    private fun inferLanguage(name: String, hint: String): String {
        val combined = "$name $hint".lowercase(Locale.ROOT)
        val zh = Regex("""(?<![a-z])(chi|zho|zh|chs|cht|chinese|sc|tc)(?![a-z])|中[文英字双]|简[体中英]|繁[体中英]|双语""").containsMatchIn(combined)
        val en = Regex("""(?<![a-z])(eng|en|english)(?![a-z])|英文|英语|中英|简英|繁英|双语""").containsMatchIn(combined)
        return when {
            zh && en || "中英" in combined || "双语" in combined || "简英" in combined || "繁英" in combined -> "zh-en"
            zh -> "zh"
            en -> "en"
            else -> "und"
        }
    }

    private fun extensionFromUrl(url: String): String {
        val path = runCatching { URI(url).path }.getOrNull().orEmpty()
        return path.substringAfterLast('.', "").lowercase(Locale.ROOT)
    }

    internal fun isSafePublicUrl(raw: String): Boolean {
        val uri = runCatching { URI(raw.trim()) }.getOrNull() ?: return false
        val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: return false
        if (scheme != "https" && scheme != "http") return false
        val host = uri.host?.lowercase(Locale.ROOT) ?: return false
        if (host.isBlank() || host == "localhost" || host.endsWith(".local")) return false
        val addr = runCatching { InetAddress.getByName(host) }.getOrNull()
        if (addr != null && (addr.isAnyLocalAddress || addr.isLoopbackAddress ||
                addr.isLinkLocalAddress || addr.isSiteLocalAddress)) return false
        return true
    }

    private fun sha256Hex(value: String): String =
        MessageDigest.getInstance("SHA-256").digest(value.toByteArray(StandardCharsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
}
