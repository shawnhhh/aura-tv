package tv.herrin.app

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.IDN
import java.net.URI
import java.net.URL
import java.io.File
import java.security.MessageDigest

/** TVBox metadata is untrusted; executable plugins require a separate, explicit opt-in. */
internal data class TvBoxWarehouse(val name: String, val url: String)
/** Explicit type=1 TVBox JSON parse endpoint from the applied warehouse. */
internal data class TvBoxJsonParse(val name: String, val prefix: String,
                                   val flags: List<String> = emptyList(),
                                   val headers: Map<String, String> = emptyMap())
/** FongMi playback-only parser configuration. No catalog or UI state. */
internal data class TvBoxPlaybackParser(
    val name: String, val type: Int, val url: String,
    val flags: List<String> = emptyList(),
    val headers: Map<String, String> = emptyMap(),
    val click: String = ""
) {
    fun asJson(): TvBoxJsonParse = TvBoxJsonParse(name, url, flags, headers)
}
internal data class TvBoxSite(val name: String, val needsAdapter: Boolean, val apiUrl: String? = null,
                              val key: String = "", val spiderApi: String? = null,
                              val extension: String = "", val jar: String? = null,
                              val scriptApi: String? = null,
                              val headers: Map<String, String> = emptyMap(),
                              val click: String = "",
                              val apiType: Int = 1,
                              val searchable: Int? = null, val quickSearch: Int? = null)
internal data class TvBoxLive(val name: String, val playlistUrl: String?,
                              val sourceUrl: String? = null, val channels: List<LiveChannel> = emptyList())

/** A one-tap apply can run a plugin; silent relaunch cannot trust a new JAR hash or source. */
internal object TvBoxSpiderPolicy {
    fun runtimeIdentity(site: TvBoxSite, config: TvBoxConfig.Single): String {
        val jar = site.jar ?: config.spiderJar
        val script = site.scriptApi ?: return jar.orEmpty()
        return "script:" + SourceHealthIndex.digest(listOf(script, jar, site.key, site.extension, site.apiType).joinToString("\u0000"))
    }

    /** Match the existing loader's URL and checksum rules before scheduling Java. */
    fun pinnedJar(runtime: String): String? {
        val parts = runtime.split(";md5;", limit = 2)
        val digest = parts.getOrNull(1)?.trim()?.lowercase()?.takeIf { it.matches(Regex("[a-f0-9]{32}")) }
            ?: return null
        val url = TvBoxUrl.normalize(parts[0], true) ?: return null
        return "$url;md5;$digest"
    }

    fun grantKey(root: String, warehouse: String, runtime: String): String? {
        val parent = TvBoxUrl.normalize(root, true) ?: return null
        val child = TvBoxUrl.normalize(warehouse, true) ?: return null
        val verified = pinnedJar(runtime) ?: runtime.takeIf { it.matches(Regex("script:[0-9a-f]{64}")) } ?: return null
        return SourceHealthIndex.digest(listOf(parent, child, verified).joinToString("\u0000"))
    }

    data class Grants(val root: String, val accepted: Set<String>, val legacyRoot: String = "", val legacyJar: String = "") {
        fun approves(warehouse: String, runtime: String): Boolean {
            val key = grantKey(root, warehouse, runtime) ?: return false
            if (key in accepted) return true
            // The legacy pair did not identify a child warehouse. Import it
            // only for the matching direct root, never for sibling URLs.
            val jar = pinnedJar(runtime) ?: return false
            return TvBoxUrl.same(root, warehouse) && TvBoxUrl.same(root, legacyRoot) && jar == pinnedJar(legacyJar)
        }
    }

    fun mayRun(userApplied: Boolean, source: String, jarSpec: String,
               trustedSource: String, trustedJarSpec: String): Boolean =
        userApplied || (source.isNotBlank() && jarSpec.isNotBlank() &&
            TvBoxUrl.same(source, trustedSource) && jarSpec == trustedJarSpec)
}

/**
 * Prefer a previously successful TVBox site on the next launch. Preference is
 * pinned to the applied root and the exact site API/JAR identity, and must NOT
 * replace the independent Spider execution approval check.
 */
internal object TvBoxAutoSites {
    fun identity(site: TvBoxSite, defaultJar: String?): String {
        val value = listOf(site.key, site.apiUrl.orEmpty(), site.spiderApi.orEmpty(),
            site.scriptApi.orEmpty(),
            if (site.spiderApi != null) site.jar ?: defaultJar.orEmpty() else "")
            .joinToString("\u0000")
        return MessageDigest.getInstance("SHA-256")
            .digest(value.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
    }

    /** Fast resume: no broad 8+12 probe loop when a warehouse is imported. */
    fun resumeOnly(config: TvBoxConfig.Single, preferredId: String): List<TvBoxSite> {
        if (preferredId.isBlank()) return emptyList()
        return listOfNotNull(config.sites.firstOrNull {
            (it.apiUrl != null || it.spiderApi != null || it.scriptApi != null) &&
                identity(it, config.spiderJar) == preferredId
        })
    }

    /** One declared/default node only, not a broad catalog or plugin probe. */
    fun initialSelection(config: TvBoxConfig.Single, preferredId: String): TvBoxSite? =
        resumeOnly(config, preferredId).firstOrNull() ?: config.sites.firstOrNull {
            it.apiUrl != null || it.spiderApi != null || it.scriptApi != null
        }

    fun candidates(config: TvBoxConfig.Single, preferredId: String): List<TvBoxSite> {
        val direct = config.sites.filter { it.apiUrl != null }.take(8)
        val spider = config.sites.filter { it.spiderApi != null || it.scriptApi != null }
            .sortedBy { site ->
                if (listOf("云盘", "片单", "预告", "音乐").any { site.name.contains(it) }) 1 else 0
            }.take(12)
        val preferred = config.sites.firstOrNull {
            (it.apiUrl != null || it.spiderApi != null) &&
                identity(it, config.spiderJar) == preferredId
        }
        return (listOfNotNull(preferred) + direct + spider)
            .distinctBy { identity(it, config.spiderJar) }
    }
}

/** Avoid leaving the TV's Apply button showing “读取中” after many dead sources. */
internal object TvBoxAutoScanPolicy {
    const val TOTAL_BUDGET_MS = 45_000L
    private const val CMS_BUDGET_WITH_SPIDER_MS = 12_000L
    private const val CMS_SINGLE_MS = 6_000L
    private const val SPIDER_SINGLE_MS = 20_000L

    /** Null means skip this candidate; the caller can continue to Spider or finish. */
    fun timeoutMs(elapsedMs: Long, cmsElapsedMs: Long, hasSpider: Boolean,
                  spider: Boolean): Long? {
        val remaining = TOTAL_BUDGET_MS - elapsedMs.coerceAtLeast(0)
        if (remaining <= 0) return null
        val cap = if (spider) SPIDER_SINGLE_MS else minOf(CMS_SINGLE_MS,
            (if (hasSpider) CMS_BUDGET_WITH_SPIDER_MS else TOTAL_BUDGET_MS) - cmsElapsedMs.coerceAtLeast(0))
        return minOf(remaining, cap).takeIf { it > 0 }
    }

    /** A dead native/plugin process should not be launched repeatedly in one scan. */
    fun isSpiderProcessCrash(message: String): Boolean =
        message.contains("Spider 子进程异常退出")
}

internal sealed interface TvBoxConfig {
    data class Warehouses(val entries: List<TvBoxWarehouse>, val ignored: Int, val fromCache: Boolean = false) : TvBoxConfig
    data class Single(val sites: List<TvBoxSite>, val lives: List<TvBoxLive>, val hasExternalEngine: Boolean,
                      val fromCache: Boolean = false, val wrappedInImage: Boolean = false,
                      val spiderJar: String? = null,
                      val vipFlags: List<String> = emptyList(),
                      val jsonParsers: List<TvBoxJsonParse> = emptyList(),
                      val playbackParsers: List<TvBoxPlaybackParser> = emptyList()) : TvBoxConfig
    data class HerrinCatalog(val address: String, val count: Int) : TvBoxConfig
    data class Error(val reason: String) : TvBoxConfig
}

internal object TvBoxUrl {
    fun same(left: String, right: String): Boolean =
        left == right || normalize(left, true)?.let { it == normalize(right, true) } == true

    /** Display fallback only for legacy data that did not retain the original input. */
    fun display(value: String): String {
        val canonical = normalize(value, true) ?: return value
        val host = URI(canonical).host ?: return value
        val unicode = IDN.toUnicode(host)
        if (unicode == host) return value
        return canonical.replaceFirst("://$host", "://$unicode").takeIf {
            normalize(it, true) == canonical
        } ?: value
    }

    fun resolve(raw: String, origin: String): String? = normalize(raw, true) ?: runCatching {
        val reference = URI(raw.trim())
        if (reference.isAbsolute || reference.rawUserInfo != null || reference.rawFragment != null || raw.isBlank()) null
        else normalize(URI(origin).resolve(reference).toString(), true)
    }.getOrNull()

    fun resolveJar(raw: String, origin: String): String? {
        if(raw.isBlank()) return null
        val target = raw.substringBefore(';')
        return resolve(target, origin)?.let { it + raw.removePrefix(target) }
    }
    /** Normalize internationalized domain names (e.g. 饭太硬.net) for HTTP(S). */
    fun normalize(raw: String, allowHttp: Boolean = false): String? = normalize(raw, allowHttp, 2048)

    // A signed player URL may contain an entire percent-encoded upstream query.
    // Never relax the warehouse, import or config limits.
    fun media(raw: String, allowHttp: Boolean): String? =
        normalize(tv.herrin.app.nativeplayback.NativeFongMiRoute.escapeQuery(raw), allowHttp, 8192)?.takeIf { it.length <= 8192 }

    private fun normalize(raw: String, allowHttp: Boolean, limit: Int): String? {
        return try {
        val trimmed = raw.trim()
        if (trimmed.length > limit || trimmed.any { it.isWhitespace() || Character.isISOControl(it) || it == '\\' }) return null
        val schemeEnd = trimmed.indexOf("://")
        if (schemeEnd <= 0) return null
        val scheme = trimmed.substring(0, schemeEnd).lowercase()
        if (scheme != "https" && !(allowHttp && scheme == "http")) return null
        val uri = URI(trimmed)
        // An explicit authority is required. Prevent credential-bearing URLs and fragments.
        if (uri.rawUserInfo != null || uri.rawFragment != null) return null
        val authority = uri.rawAuthority ?: return null
        val rawHost = authority.substringBeforeLast(':').takeIf { ':' in authority && !authority.startsWith('[') }
            ?: authority
        val host = if (uri.host != null) uri.host else rawHost.substringBefore(':')
        if (host.isBlank() || host.contains('@') || host.contains('%')) return null
        val asciiHost = IDN.toASCII(host, IDN.USE_STD3_ASCII_RULES).lowercase()
        if (asciiHost.isBlank() || asciiHost.length > 253) return null
        val port = if (uri.port != -1) uri.port else {
            val suffix = authority.removePrefix(host)
            if (suffix.startsWith(':')) suffix.drop(1).toIntOrNull() ?: return null else -1
        }
        if (port != -1 && port !in 1..65535) return null
        val path = uri.rawPath.orEmpty()
        val query = uri.rawQuery?.let { "?$it" }.orEmpty()
        URI("$scheme://$asciiHost${if (port == -1) "" else ":$port"}$path$query").toASCIIString()
        } catch (_: Exception) {
            null
        }
    }
}

internal object TvBoxConfigParser {
    private const val MAX_ENTRIES = 100

    private fun searchFlag(site: JSONObject, field: String): Int? {
        if (!site.has(field)) return null
        return when (site.opt(field)?.toString()?.trim()?.lowercase()) {
            "true" -> 1
            "false" -> 0
            else -> site.optInt(field, 0)
        }
    }

    fun parse(json: String, origin: String): TvBoxConfig {
        val root = try { JSONObject(TvBoxWrappedConfig.stripComments(json)
            .trimStart('\uFEFF', ' ', '\n', '\r', '\t')) }
        catch (_: JSONException) { return TvBoxConfig.Error("配置不是有效 JSON；可能返回了图片或网页") }

        if (root.has("urls")) {
            val urls = root.optJSONArray("urls") ?: return TvBoxConfig.Error("多仓 urls 必须是数组")
            val entries = mutableListOf<TvBoxWarehouse>()
            val seen = mutableSetOf<String>()
            var ignored = (urls.length() - MAX_ENTRIES).coerceAtLeast(0)
            for (i in 0 until minOf(urls.length(), MAX_ENTRIES)) {
                val entry = urls.optJSONObject(i)
                if (entry == null) { ignored++; continue }
                val url = TvBoxUrl.resolve(entry.optString("url"), origin)
                if (url == null || !seen.add(url)) { ignored++; continue }
                val name = entry.optString("name").trim().take(48).ifBlank { "仓库 ${entries.size + 1}" }
                entries.add(TvBoxWarehouse(name, url))
            }
            return if (entries.isEmpty()) TvBoxConfig.Error("多仓中没有可识别的 HTTP(S) 单仓地址")
                else TvBoxConfig.Warehouses(entries, ignored)
        }
        if (root.has("sites") || root.has("lives") || root.has("spider")) {
            val siteJson = root.optJSONArray("sites") ?: JSONArray()
            val liveJson = root.optJSONArray("lives") ?: JSONArray()
            val sites = (0 until minOf(siteJson.length(), 300)).mapNotNull { i ->
                siteJson.optJSONObject(i)?.let { site ->
                    val title = site.optString("name").trim().take(64)
                    if (title.isBlank()) null else {
                        val api = site.optString("api").trim()
                        val direct = if (api.startsWith("csp_") || api.startsWith("node:")) null else TvBoxUrl.resolve(api, origin)
                        // TVBox drpy/JS rules are script definitions, not JSON CMS endpoints.
                        // Fetching them with ac=detail mislabels a script as a playable catalog.
                        val script = if (api.startsWith("node:") &&
                            api.length <= 256 && api.none { it.isWhitespace() }) api
                        else direct?.takeIf { address ->
                            runCatching { URI(address).path.lowercase().let {
                                it.endsWith(".js") || it.endsWith(".py")
                            } }.getOrDefault(false)
                        }
                        val cms = direct?.takeUnless { script != null }
                        val rawExtension = site.opt("ext")?.let { if (it is String) it else it.toString() }.orEmpty()
                        val extension = if(rawExtension.startsWith("./") || rawExtension.startsWith("../") || rawExtension.startsWith('/'))
                            TvBoxUrl.resolve(rawExtension, origin) ?: rawExtension else rawExtension
                        TvBoxSite(title, api.isNotBlank() && cms == null, cms,
                            key = site.optString("key").take(90).ifBlank { "site_$i" },
                            spiderApi = api.takeIf { it.startsWith("csp_") && it.matches(Regex("csp_[A-Za-z0-9_]{1,64}")) },
                            extension = extension.take(64_000),
                            jar = TvBoxUrl.resolveJar(site.optString("jar"), origin),
                            scriptApi = script,
                            headers = TvBoxHeaderCodec.decode(site.optJSONObject("header")),
                            click = site.optString("click").take(4_096), apiType = site.optInt("type", 1),
                            searchable = searchFlag(site, "searchable"),
                            quickSearch = searchFlag(site, "quickSearch"))
                    }
                }
            }
            val lives = (0 until minOf(liveJson.length(), 100)).mapNotNull { i ->
                liveJson.optJSONObject(i)?.let { live ->
                    val title = live.optString("name").trim().take(64)
                    if (title.isBlank()) null else {
                        val address = TvBoxUrl.resolve(live.optString("url"), origin).orEmpty()
                        val playlist = TvBoxUrl.normalize(address)?.takeIf {
                            URI(it).path.lowercase().endsWith(".m3u") || URI(it).path.lowercase().endsWith(".m3u8")
                        }
                        TvBoxLive(title, playlist,
                            sourceUrl = TvBoxUrl.normalize(address, allowHttp = true),
                            channels = TvBoxLiveCodec.inlineChannels(live, allowHttp = true))
                    }
                }
            }
            val spider = TvBoxUrl.resolveJar(root.optString("spider"), origin)
            val flagsJson = root.optJSONArray("flags") ?: JSONArray()
            val flags = (0 until minOf(flagsJson.length(), 128)).mapNotNull { index ->
                flagsJson.optString(index).trim().take(80).takeIf { it.isNotBlank() }
            }.distinct().take(32)
            val parseItems = root.optJSONArray("parses") ?: JSONArray()
            val playbackParsers = (0 until minOf(24, parseItems.length())).mapNotNull { index ->
                val item = parseItems.optJSONObject(index) ?: return@mapNotNull null
                val type = item.optInt("type", 0)
                if (type !in 0..4) return@mapNotNull null
                // type 4 is an upstream supervisor with no individual URL.
                val address = TvBoxUrl.resolve(item.optString("url"), origin)
                if (type in 0..1 && address == null) return@mapNotNull null
                if (type in 2..3 && item.optString("url").isBlank()) return@mapNotNull null
                val ext = item.optJSONObject("ext")
                val flagsArray = ext?.optJSONArray("flag") ?: JSONArray()
                val flags = (0 until minOf(flagsArray.length(), 32)).mapNotNull {
                    flagsArray.optString(it).trim().take(80).takeIf(String::isNotBlank)
                }
                TvBoxPlaybackParser(
                    item.optString("name").take(64).ifBlank { "解析器 $index" },
                    type, address ?: item.optString("url").take(256), flags,
                    TvBoxHeaderCodec.decode(ext?.optJSONObject("header")),
                    item.optString("click").take(4_096))
            }
            val jsonParsers = playbackParsers.filter { it.type == 1 }
                .map { it.asJson() }.take(16)
            return TvBoxConfig.Single(sites, lives, spider != null || sites.any { it.needsAdapter },
                spiderJar = spider, vipFlags = flags, jsonParsers = jsonParsers,
                playbackParsers = playbackParsers)
        }
        if (root.optInt("version", -1) == 1 && root.optJSONArray("items") != null) {
            return TvBoxConfig.HerrinCatalog(origin, root.getJSONArray("items").length())
        }
        return TvBoxConfig.Error("未识别的配置：需要 TVBox urls / sites / lives 或 HERRIN items")
    }
}

/** TVBox Site.header is the fallback when a Spider omits Result.header entirely. */
internal object TvBoxHeaderCodec {
    fun decode(source: JSONObject?): Map<String, String> = buildMap {
        if (source == null) return@buildMap
        val names = source.keys()
        while (names.hasNext() && size < 24) {
            val name = names.next()
            val value = source.optString(name).trim()
            if (name.matches(Regex("[A-Za-z0-9-]{1,60}")) &&
                value.length in 1..2_048 && '\n' !in value && '\r' !in value)
                put(if (name.equals("ua", true)) "User-Agent" else name, value)
        }
    }
}

internal class TvBoxConfigRepository(private val context: Context? = null,
    private val onImportHttpStatus: (Int) -> Unit = {}) {
    /** Search never spends the fast budget serially refreshing every warehouse. */
    suspend fun forSearch(input:String,allowHttp:Boolean,allowNetwork:Boolean,persistFetched:Boolean=true):TvBoxConfig?=withContext(Dispatchers.IO){
        val address=TvBoxUrl.normalize(input,allowHttp)?:return@withContext null
        cached(address)?.let{return@withContext it}
        if(!allowNetwork)return@withContext null
        try{
            readSourceResponse(searchClient,okhttp3.Request.Builder().url(address).build()){response->
                if(response.code !in 200..299)throw SourceHttpFailure(response.code)
                val body=requireNotNull(response.body)
                check(body.contentLength()<=1_048_576)
                val output=ByteArrayOutputStream()
                body.byteStream().use{stream->val buf=ByteArray(8192);while(true){val n=stream.read(buf);if(n<0)break
                    check(output.size()+n<=1_048_576);output.write(buf,0,n)}}
                val data=output.toByteArray()
                val text=TvBoxWrappedConfig.stripComments(TvBoxWrappedConfig.extract(data)?:String(data,Charsets.UTF_8))
                when(val parsed=TvBoxConfigParser.parse(text,address)){
                    is TvBoxConfig.Single,is TvBoxConfig.Warehouses->{if(persistFetched)save(address,text);parsed}
                    else->null
                }
            }
        }catch(cancel:kotlinx.coroutines.CancellationException){throw cancel}catch(_:Exception){null}
    }
    private val searchClient by lazy { okhttp3.OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
        .callTimeout(1500,java.util.concurrent.TimeUnit.MILLISECONDS).build() }
    private fun cacheFile(url: String): File? {
        val directory = context?.filesDir ?: return null
        val digest = MessageDigest.getInstance("SHA-256").digest(url.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        return File(File(directory, "tvbox-config"), "$digest.json")
    }

    private fun cached(url: String): TvBoxConfig? = runCatching {
        val file = cacheFile(url) ?: return@runCatching null
        if (!file.isFile || file.length() !in 1..1_048_576) return@runCatching null
        val origin = File(file.parentFile, file.name + ".origin").takeIf { it.isFile && it.length() <= 2048 }
            ?.readText(Charsets.UTF_8)?.let { TvBoxUrl.normalize(it, true) } ?: url
        when (val parsed = TvBoxConfigParser.parse(file.readText(Charsets.UTF_8), origin)) {
            is TvBoxConfig.Single -> parsed.copy(fromCache = true)
            is TvBoxConfig.Warehouses -> parsed.copy(fromCache = true)
            else -> null
        }
    }.getOrNull()

    private fun save(url: String, text: String, origin: String = url) {
        val file = cacheFile(url) ?: return
        file.parentFile?.mkdirs()
        val temp = File(file.parentFile, "${file.name}.tmp")
        temp.writeText(text, Charsets.UTF_8)
        if (!temp.renameTo(file)) {
            file.writeText(text, Charsets.UTF_8)
            temp.delete()
        }
        File(file.parentFile, file.name + ".origin").writeText(origin, Charsets.UTF_8)
    }

    /** Explicit import from a user-controlled backup, useful when the original URL has expired. */
    suspend fun importJson(json: String, sourceUrl: String, allowHttp: Boolean): TvBoxConfig = withContext(Dispatchers.IO) {
        val url = TvBoxUrl.normalize(sourceUrl, allowHttp)
            ?: return@withContext TvBoxConfig.Error("请先填写本次允许访问的 HTTP(S) 配置地址")
        if (json.toByteArray(Charsets.UTF_8).size !in 1..1_048_576)
            return@withContext TvBoxConfig.Error("本地 JSON 必须为 1 字节至 1 MB")
        when (val parsed = TvBoxConfigParser.parse(json, url)) {
            is TvBoxConfig.Single, is TvBoxConfig.Warehouses -> {
                runCatching { save(url, TvBoxWrappedConfig.stripComments(json)) }
                parsed
            }
            else -> TvBoxConfig.Error("只能缓存有效的 TVBox 单仓或多仓 JSON")
        }
    }

    /** Explicit TV/paired-phone warehouse entry; this grants metadata transport only. */
    suspend fun loadUserWarehouse(input: String, preferCached: Boolean = false,
                                  allowCachedFallback: Boolean = true): TvBoxConfig =
        load(input, allowHttp = true, preferCached = preferCached, allowCachedFallback = allowCachedFallback)

    private val importClient by lazy { okhttp3.OkHttpClient.Builder()
        .followRedirects(true).followSslRedirects(true)
        .connectTimeout(8, java.util.concurrent.TimeUnit.SECONDS)
        .readTimeout(8, java.util.concurrent.TimeUnit.SECONDS)
        .callTimeout(16, java.util.concurrent.TimeUnit.SECONDS).build() }

    suspend fun load(input: String, allowHttp: Boolean = false,
                     preferCached: Boolean = false, allowCachedFallback: Boolean = true): TvBoxConfig = withContext(Dispatchers.IO) {
        val valid = TvBoxUrl.normalize(input, allowHttp = true)
            ?: return@withContext TvBoxConfig.Error("WAREHOUSE_URL_INVALID：影视仓 URL 格式错误；需要 HTTP(S) 地址，不能含账号或片段")
        if (!allowHttp && valid.startsWith("http://")) return@withContext TvBoxConfig.Error(
            "WAREHOUSE_HTTP_NOT_ALLOWED：HTTP 访问未获用户许可")
        if (preferCached) cached(valid)?.let { return@withContext it }
        fun fallback() = if (allowCachedFallback) cached(valid) else null
        try {
            val started = System.nanoTime()
            readSourceResponse(importClient.newBuilder().followSslRedirects(allowHttp).build(), okhttp3.Request.Builder().url(valid)
                .header("Accept", "application/json, text/plain").header("Accept-Encoding", "identity").build()) { response ->
                HerrinPlaybackDiagnosticJournal.record("CONFIG", "WAREHOUSE_RESPONSE",
                    "HTTP=${response.code} MS=${((System.nanoTime()-started)/1_000_000).coerceAtMost(99999)}")
                runCatching { onImportHttpStatus(response.code) }
                if (response.code in 300..399) {
                    return@readSourceResponse fallback()
                        ?: TvBoxConfig.Error("WAREHOUSE_REDIRECT：配置发生跳转；请检查最终地址后重新输入")
                }
                if (!response.isSuccessful) {
                    return@readSourceResponse fallback()
                        ?: TvBoxConfig.Error("WAREHOUSE_HTTP_ERROR：配置读取 HTTP ${response.code}")
                }
                val contentType = response.header("Content-Type").orEmpty().lowercase()
                if (contentType.startsWith("video/") || contentType.startsWith("text/html"))
                    return@readSourceResponse fallback() ?: TvBoxConfig.Error("WAREHOUSE_FORMAT_INVALID：地址返回网页或视频")
                val body = response.body ?: return@readSourceResponse TvBoxConfig.Error("WAREHOUSE_FORMAT_INVALID：配置为空")
                if (body.contentLength() > 1_048_576) return@readSourceResponse TvBoxConfig.Error("WAREHOUSE_SIZE_LIMIT：配置超过 1 MB")
                val bytes = ByteArrayOutputStream()
                body.byteStream().use { inputStream ->
                    val buffer = ByteArray(8192)
                    while (true) {
                        val read = inputStream.read(buffer)
                        if (read == -1) break
                        if (bytes.size() + read > 1_048_576) return@readSourceResponse TvBoxConfig.Error("WAREHOUSE_SIZE_LIMIT：配置超过 1 MB")
                        bytes.write(buffer, 0, read)
                    }
                }
                val wrapped = TvBoxWrappedConfig.extract(bytes.toByteArray())
                if (wrapped == null && contentType.startsWith("image/")) return@readSourceResponse fallback()
                    ?: TvBoxConfig.Error("WAREHOUSE_FORMAT_INVALID：图片中没有有效的影视仓配置")
                val json = TvBoxWrappedConfig.stripComments(wrapped ?: bytes.toString(Charsets.UTF_8.name()))
                val finalOrigin = response.request.url.toString()
                when (val parsed = TvBoxConfigParser.parse(json, finalOrigin)) {
                    is TvBoxConfig.Single, is TvBoxConfig.Warehouses -> {
                        runCatching { save(valid, json, finalOrigin) }
                        HerrinPlaybackDiagnosticJournal.record("CONFIG", "WAREHOUSE_PARSED",
                            "MS=${((System.nanoTime()-started)/1_000_000).coerceAtMost(99999)}")
                        if (parsed is TvBoxConfig.Single && wrapped != null) parsed.copy(wrappedInImage = true) else parsed
                    }
                    is TvBoxConfig.Error -> fallback() ?: TvBoxConfig.Error(
                        (if (runCatching { JSONObject(json).has("urls") }.getOrDefault(false))
                            "WAREHOUSE_PARSE_FAILED" else "WAREHOUSE_FORMAT_INVALID") + "：${parsed.reason}")
                    else -> parsed
                }
            }
        } catch (cancel: kotlinx.coroutines.CancellationException) { throw cancel }
        catch (_: javax.net.ssl.SSLException) { fallback() ?: TvBoxConfig.Error("WAREHOUSE_TLS_ERROR：TLS 验证或握手失败") }
        catch (_: java.net.UnknownHostException) { fallback() ?: TvBoxConfig.Error("WAREHOUSE_DNS_ERROR：域名解析失败") }
        catch (_: java.io.InterruptedIOException) { fallback() ?: TvBoxConfig.Error("WAREHOUSE_TIMEOUT：配置读取超时，可重试") }
        catch (_: Exception) { fallback() ?: TvBoxConfig.Error("WAREHOUSE_NETWORK_ERROR：配置连接或读取失败") }
    }
}
