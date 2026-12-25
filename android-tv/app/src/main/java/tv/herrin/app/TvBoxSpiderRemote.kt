package tv.herrin.app

import com.github.catvod.Runtime as CatVodRuntime
import tv.herrin.app.nativeplayback.NativeFongMiRoute
import tv.herrin.app.nativeplayback.NativeFongMiProxy

import android.app.ActivityManager
import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Wire format for same-app IPC; only bounded JSON values cross Binder. */
internal object SpiderIpc {
    val requestIds=AtomicInteger()
    const val BROWSE = 1
    const val DETAILS = 2
    const val SEARCH = 4
    const val PLAY = 3
    const val PROXY_SELF_TEST = 20
    const val RELEASE_PLAYBACK = 21
    const val CANCEL_REQUEST = 22
    const val AUTH_SHOW = 10
    const val AUTH_ACTION = 11
    const val AUTH_CLOSE = 12
    const val ACTIVITY_REQUEST = 13
    const val ACTIVITY_DENIED = 14
    const val ACTIVITY_SELF_TEST = 23
    const val WAIT_FOR_SEARCHES = 24
    const val MAX_RESPONSE_CHARS = 450_000
    const val MAX_REQUEST_CHARS = 400_000

    fun site(site: TvBoxSite): JSONObject = JSONObject()
        .put("name", site.name).put("key", site.key)
        .put("spiderApi", site.spiderApi ?: "").put("scriptApi", site.scriptApi ?: "")
        .put("ext", site.extension).put("apiType", site.apiType)
        .put("searchable", site.searchable).put("quickSearch", site.quickSearch)
        .put("jar", site.jar ?: "").put("click", site.click)
        .put("header", JSONObject(site.headers))

    fun readSite(obj: JSONObject): TvBoxSite = TvBoxSite(
        name = obj.optString("name").take(64),
        needsAdapter = true,
        key = obj.optString("key").take(90),
        spiderApi = obj.optString("spiderApi").takeIf { it.startsWith("csp_") },
        scriptApi = obj.optString("scriptApi").takeIf { api ->
            (api.startsWith("node:") && api.length <= 256) ||
                (TvBoxUrl.normalize(api, true) != null && (
                    api.substringBefore('?').endsWith(".js", true) ||
                    api.substringBefore('?').endsWith(".py", true)))
        },
        extension = obj.optString("ext").take(64_000),
        searchable = obj.takeIf { it.has("searchable") }?.optInt("searchable"),
        quickSearch = obj.takeIf { it.has("quickSearch") }?.optInt("quickSearch"),
        click = obj.optString("click").take(4096), apiType = obj.optInt("apiType",1),
        jar = obj.optString("jar").takeIf { it.isNotBlank() },
        headers = TvBoxHeaderCodec.decode(obj.optJSONObject("header")))

    fun jsonParsers(parsers: List<TvBoxJsonParse>): JSONArray = JSONArray().apply {
        parsers.take(16).forEach { parser ->
            put(JSONObject().put("name", parser.name).put("prefix", parser.prefix)
                .put("flags", JSONArray(parser.flags.take(32)))
                .put("headers", JSONObject(parser.headers)))
        }
    }

    fun readJsonParsers(values: JSONArray?): List<TvBoxJsonParse> {
        if (values == null) return emptyList()
        return (0 until minOf(values.length(), 16)).mapNotNull { index ->
            val obj = values.optJSONObject(index) ?: return@mapNotNull null
            val prefix = TvBoxUrl.normalize(obj.optString("prefix"), true)
                ?: return@mapNotNull null
            val array = obj.optJSONArray("flags") ?: JSONArray()
            val flags = (0 until minOf(array.length(), 32)).mapNotNull {
                array.optString(it).trim().take(80).takeIf(String::isNotBlank)
            }
            TvBoxJsonParse(obj.optString("name").take(64), prefix,
                flags, TvBoxHeaderCodec.decode(obj.optJSONObject("headers")))
        }
    }

    fun playbackParsers(parsers: List<TvBoxPlaybackParser>): JSONArray = JSONArray().apply {
        parsers.take(24).forEach { parser ->
            put(JSONObject().put("name", parser.name).put("type", parser.type)
                .put("url", parser.url).put("flags", JSONArray(parser.flags.take(32)))
                .put("headers", JSONObject(parser.headers))
                .put("click", parser.click))
        }
    }

    fun readPlaybackParsers(array: JSONArray?): List<TvBoxPlaybackParser> {
        if (array == null) return emptyList()
        return (0 until minOf(array.length(), 24)).mapNotNull { i ->
            val obj = array.optJSONObject(i) ?: return@mapNotNull null
            val type = obj.optInt("type", -1)
            if (type !in 0..4) return@mapNotNull null
            val raw = obj.optString("url").take(2048)
            val url = if (type in 0..1) TvBoxUrl.normalize(raw, true)
                ?: return@mapNotNull null else raw
            val flags = obj.optJSONArray("flags") ?: JSONArray()
            TvBoxPlaybackParser(obj.optString("name").take(64), type, url,
                (0 until minOf(flags.length(), 32)).mapNotNull {
                    flags.optString(it).trim().take(80).takeIf(String::isNotBlank)
                }, TvBoxHeaderCodec.decode(obj.optJSONObject("headers")),
                obj.optString("click").take(4_096))
        }
    }

    fun film(film: Film): JSONObject {
        val episodes = JSONArray()
        var episodeChars = 0
        for (ep in film.playbackEpisodes.take(300)) {
            val lines = JSONArray()
            ep.lines.take(12).forEach { line ->
                lines.put(JSONObject().put("id", line.id).put("title", line.title).put("uri", line.uri)
                    .put("episodeTitle", line.episodeTitle)
                    .put("proof", line.spiderProof?.value))
            }
            val encoded = JSONObject().put("number", ep.number).put("title", ep.title).put("lines", lines)
            val length = encoded.toString().length
            // Binder replies have a bounded payload. Keep full normal-length
            // seasons (not just the first 99) without dropping the whole detail
            // response when one provider supplies exceptionally long IDs.
            if (episodeChars + length > 350_000) break
            episodeChars += length
            episodes.put(encoded)
        }
        return JSONObject().put("id", film.id).put("title", film.title)
            .put("subtitle", film.subtitle).put("category", film.category)
            .put("categoryMissing", film.providerCategoryMissing)
            .put("year", film.year).put("synopsis", film.synopsis)
            .put("artworkUrl", film.artworkUrl ?: "")
            .put("backdropUrl", film.backdropUrl ?: "").put("episodes", film.episodes)
            .put("vodId", film.spiderVodId ?: "").put("playback", episodes)
            .put("origin", film.spiderOrigin?.let {
                JSONObject().put("site", it.site).put("runtime", it.runtime).put("proof", it.proof)
            })
    }

    fun readFilm(obj: JSONObject): Film {
        val array = obj.optJSONArray("playback") ?: JSONArray()
        val episodes = (0 until minOf(array.length(), 300)).mapNotNull { index ->
            val ep = array.optJSONObject(index) ?: return@mapNotNull null
            val linesArray = ep.optJSONArray("lines") ?: JSONArray()
            val lines = (0 until minOf(linesArray.length(), 12)).mapNotNull { i ->
                val line = linesArray.optJSONObject(i) ?: return@mapNotNull null
                PlaybackLine(line.optString("id"), line.optString("title"), line.optString("uri"),
                    spiderProof = line.optString("proof").takeIf { it.length == 64 }?.let(::SpiderRouteProof),
                    episodeTitle = line.optString("episodeTitle").takeIf(String::isNotBlank))
            }
            PlaybackEpisode(ep.optInt("number", 1), ep.optString("title"), lines)
        }
        return Film(
            id = obj.optString("id"), title = obj.optString("title"),
            subtitle = obj.optString("subtitle"), category = obj.optString("category"),
            providerCategoryMissing = obj.optBoolean("categoryMissing"),
            year = obj.optString("year"), synopsis = obj.optString("synopsis"),
            artwork = R.drawable.photofilm_orbit,
            episodes = obj.optInt("episodes", 1),
            artworkUrl = obj.optString("artworkUrl").takeIf { it.isNotBlank() },
            backdropUrl = obj.optString("backdropUrl").takeIf { it.isNotBlank() },
            playbackEpisodes = episodes,
            spiderVodId = obj.optString("vodId").takeIf { it.isNotBlank() },
            spiderOrigin = obj.optJSONObject("origin")?.let {
                SpiderFilmOrigin(it.optString("site").take(128), it.optString("runtime").take(64),
                    it.optString("proof").take(64))
            })
    }

    fun error(message: String): JSONObject = JSONObject()
        .put("ok", false).put("message", message.take(250))

    fun playback(media: PlaybackMedia): JSONObject = JSONObject().put("ok", true)
        .put("uri", media.uri)
        .put("mediaId", media.mediaId).put("diagnosticSession", PlaybackDiagnosticSession.id())
        .put("alternates", JSONArray(media.alternateUris.take(7)))
        .put("allowHttpRedirects", media.allowHttpRedirects)
        // Without this field, a working header-free VOD backup loses its
        // HTTP 404/410 failover permission between :spider and the player.
        .put("safeNotFoundFallback", media.safeNotFoundFallback &&
            media.alternateUris.isNotEmpty() && media.headers.isEmpty())
        .put("declaredMime", media.declaredMime ?: "")
        .put("danmaku", DanmakuProtocol.encodeSources(media.danmakuSources))
        .put("headers", JSONObject(media.headers))
        .put("subs", JSONArray().apply {
            media.subtitles.take(6).forEach { subtitle ->
                put(JSONObject().put("lang", subtitle.language)
                    .put("name", subtitle.title).put("url", subtitle.uri)
                    .put("format", subtitle.mimeType ?: FongMiSubtitleFormats.supportedMime(subtitle.uri, null))
                    .put("flag", FongMiSubtitleFormats.selectionFlag(subtitle.rawFlag)))
            }
        })

    fun readPlayback(response: JSONObject, allowHttp: Boolean): PlaybackResult {
        val url = TvBoxUrl.media(response.optString("uri"), allowHttp)
            ?: return PlaybackResult.Unavailable("Spider 播放地址无效")
        val headersObj = response.optJSONObject("headers") ?: JSONObject()
        val headers = buildMap {
            val keys = headersObj.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                val value = headersObj.optString(key)
                if (key.matches(Regex("[A-Za-z0-9-]{1,60}")) && value.length <= 2_048 &&
                    !value.contains('\r') && !value.contains('\n')) put(key, value)
            }
        }
        val subs = response.optJSONArray("subs") ?: JSONArray()
        val subtitles = (0 until minOf(6, subs.length())).mapNotNull { index ->
            val track = subs.optJSONObject(index) ?: return@mapNotNull null
            val trackUrl = TvBoxUrl.media(track.optString("url"), allowHttp)
                ?: return@mapNotNull null
            val format = FongMiSubtitleFormats.supportedMime(trackUrl, track.optString("format"))
                ?: return@mapNotNull null
            val lang = track.optString("lang").trim().lowercase()
            if (!lang.matches(Regex("[a-z]{2,3}(-[a-z0-9]{2,8})*"))) return@mapNotNull null
            AuthorizedSubtitle(lang, track.optString("name").take(64), trackUrl,
                FongMiSubtitleFormats.selectionFlag(track.optInt("flag")), format)
        }
        val alternatives = response.optJSONArray("alternates") ?: JSONArray()
        val urls = (0 until minOf(alternatives.length(), 7)).mapNotNull { index ->
            TvBoxUrl.media(alternatives.optString(index), allowHttp)
        }.filter { it != url }.distinct()
        return PlaybackResult.Ready(PlaybackMedia(url, headers, subtitles, urls,
            response.optBoolean("allowHttpRedirects") && allowHttp,
            declaredMime = PlaybackFormatRetry.declaredMime(response.optString("declaredMime")),
            diagnosticSessionId = response.optString("diagnosticSession").takeIf { it.matches(Regex("[a-f0-9-]{36}")) },
            mediaId = response.optString("mediaId").takeIf { it.isNotBlank() && it.length <= 256 },
            // Re-validate in the receiving process. A malicious/forged IPC
            // flag cannot enable cross-origin fallback for authenticated
            // media or invent an absent provider-supplied backup.
            safeNotFoundFallback = response.optBoolean("safeNotFoundFallback", false) &&
                headers.isEmpty() && urls.isNotEmpty(),
            danmakuSources = DanmakuProtocol.decodeSources(response.opt("danmaku"))))
    }
}

/**
 * Runs downloaded CatVod DEX/JNI in a separate app process so a fatal
 * native crash does not normally kill the TV UI process. This is NOT a
 * permission sandbox: the service still runs under the application's UID.
 */
class TvBoxSpiderService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Mutex()
    private val runtimeRwLock = java.util.concurrent.locks.ReentrantReadWriteLock(true)
    private val watchdog = Executors.newSingleThreadScheduledExecutor()
    // Keep nominal concurrency at 3 (enforced by host Semaphore(3)), with 3 extra overflow
    // threads so one detached slow socket teardown never starves queued fast Spider sites.
    // Core threads time out when idle so normal steady-state memory overhead stays zero.
    private val searchExecutor = java.util.concurrent.ThreadPoolExecutor(
        6, 6, 30L, TimeUnit.SECONDS,
        java.util.concurrent.ArrayBlockingQueue<Runnable>(3),
        { runnable -> Thread(runnable, "herrin-spider-search").apply { isDaemon = true } }
    ).apply { allowCoreThreadTimeOut(true) }
    private val searchingSites = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private val exclusiveWaiters = java.util.concurrent.atomic.AtomicInteger(0)
    private val lingeringHungSearches = java.util.concurrent.atomic.AtomicInteger(0)

    private fun retireOnBlockedWatchdog() {
        retiring = true
        SpiderStartupTrace.mark(applicationContext, SpiderStartupTrace.Stage.WATCHDOG)
        android.os.Process.killProcess(android.os.Process.myPid())
    }

    // A cancelled Future may still be inside plugin code. Keep its read lock
    // and site reservation until it actually returns. Avoid killing the entire
    // warm Spider process for a single slow background site unless it actually
    // blocks an exclusive foreground waiter or saturates the overflow pool.
    private fun cancelSearch(future: java.util.concurrent.Future<*>, run: SpiderSearchRun) {
        run.cancelQueued()
        future.cancel(true)
        if (run.armDeadline()) watchdog.schedule({
            if (!run.done()) {
                val lingering = lingeringHungSearches.incrementAndGet()
                run.markLingering()
                if (exclusiveWaiters.get() > 0 || lingering >= 3) {
                    retireOnBlockedWatchdog()
                } else {
                    RuntimeDiagnostics.record("DETAIL", "SEARCH_DETACHED_LINGER", "LINGERING" to lingering.toLong())
                }
            }
        }, SpiderSearchRun.CANCEL_GRACE_MS, TimeUnit.MILLISECONDS)
        val cancelled = run.cancelCalls()
        if (cancelled > 0) RuntimeDiagnostics.record("DETAIL", "SEARCH_HTTP_CANCELLED", "CALLS" to cancelled.toLong())
    }

    private val worker by lazy { TvBoxSpiderWorker(applicationContext) }
    private val operations = java.util.concurrent.ConcurrentHashMap<Int, Job>()
    private data class ConcurrentSearchJob(
        val reply: Messenger,
        val future: java.util.concurrent.Future<*>,
        val lifetime: SpiderSearchRun
    )
    private val concurrentJobs = java.util.concurrent.ConcurrentHashMap<Int, ConcurrentSearchJob>()
    @Volatile private var activeOperation = -1
    @Volatile private var activeWarmup = -1
    @Volatile private var retiring = false
    // Debug-only smoke fixture, never registered as a user-configurable source.
    private var proxySelfTest: NativeFongMiProxy? = null
    @Volatile private var authCaller: Pair<Messenger, Int>? = null
    private val authorization = SpiderAuthorizationSession { dialogId, payload ->
        authCaller?.let { (caller, operationId) ->
            runCatching { caller.send(Message.obtain(null, if (payload == null) SpiderIpc.AUTH_CLOSE else SpiderIpc.AUTH_SHOW).apply {
                arg1 = operationId; arg2 = dialogId
                replyTo = incoming
                data = Bundle().apply { if (payload != null) putString("payload", payload) }
            }) }.onSuccess {
                SpiderNetworkTrace.event(if (payload == null) "AUTH_DIALOG_CLOSE_SENT" else "AUTH_DIALOG_SHOW_SENT")
            }.onFailure { SpiderNetworkTrace.event("AUTH_DIALOG_SEND_FAILED") }
        }
    }
    private val incoming: Messenger = Messenger(Handler(Looper.getMainLooper()) { message ->
        if (message.what == SpiderIpc.CANCEL_REQUEST) {
            val concurrent = concurrentJobs[message.arg1]
            if (concurrent != null && concurrent.reply == message.replyTo) {
                cancelSearch(concurrent.future, concurrent.lifetime)
                operations[message.arg1]?.cancel()
                val cancelId = message.arg1
                runCatching { concurrent.reply.send(Message.obtain(null, SpiderIpc.CANCEL_REQUEST).apply {
                    arg1 = cancelId
                    arg2 = 0
                }) }
                return@Handler true
            }
            if (message.arg2 == 1) {
                // Soft background-search cancellation must never retire the worker process
                // if the target search already finished or belonged to a non-concurrent op.
                return@Handler true
            }
            val mustRetire = activeOperation == message.arg1 && authCaller?.first == message.replyTo
            if (mustRetire && activeWarmup == message.arg1) {
                // A detached detail page no longer needs this result. Do not
                // kill a synchronous Init.init/constructor in the middle of
                // publishing a shared runtime. The existing deadline and
                // exclusive operation lock remain in force.
                runCatching { message.replyTo?.send(Message.obtain(null, SpiderIpc.CANCEL_REQUEST).apply {
                    arg1 = message.arg1; arg2 = 0
                }) }
                return@Handler true
            }
            if (mustRetire) {
                retiring = true
                SpiderStartupTrace.mark(applicationContext,SpiderStartupTrace.Stage.WATCHDOG)
                authorization.cancel()
                SpiderRuntimeActivityHost.end(message.arg1)
                // A coroutine cannot interrupt arbitrary JNI. Retire ONLY this
                // manifest-verified :spider process; the UI process is untouched.
                watchdog.schedule({ android.os.Process.killProcess(android.os.Process.myPid()) },
                    250, TimeUnit.MILLISECONDS)
            }
            operations[message.arg1]?.cancel()
            runCatching { message.replyTo?.send(Message.obtain(null,SpiderIpc.CANCEL_REQUEST).apply{
                arg1=message.arg1;arg2=if(mustRetire)1 else 0
            }) }
            return@Handler true
        }
        if (message.what == SpiderIpc.ACTIVITY_DENIED) {
            if (authCaller?.second == message.arg1 && authCaller?.first == message.replyTo)
                SpiderRuntimeActivityHost.denied(message.arg1, message.data.getString("ticket"))
            return@Handler true
        }
        if (message.what == SpiderIpc.AUTH_ACTION) {
            if (authCaller?.second == message.arg1 && authCaller?.first == message.replyTo) authorization.action(message.arg2, message.data.getString("button"))
            return@Handler true
        }
        val reply = message.replyTo
        val id = message.arg1
        val operation = message.what
        val payload = message.data.getString("payload").orEmpty()
        val messageRecovering = message.data.getBoolean("recoveringInit")
        val foregroundAuthorization = operation == SpiderIpc.PLAY && message.data.getBoolean("foregroundAuthorization")
        if (reply != null) {
            val operationBudget = message.data.getLong("operationBudgetMs", 150_000L).coerceIn(200,150_000)
            // Warmed SEARCH calls run concurrently on searchExecutor with a soft timeout so one slow
            // provider can finish cleanup before the hard deadline for stuck native calls.
            if (operation == SpiderIpc.SEARCH && payload.length <= SpiderIpc.MAX_REQUEST_CHARS) {
                val parsed = runCatching {
                    val req = JSONObject(payload)
                    SpiderIpc.readSite(req.getJSONObject("site")) to req.optString("query").trim().take(120)
                }.getOrNull()
                if (parsed != null && worker.hasWarmSite(parsed.first.key)) {
                    val (site, keyword) = parsed
                    val softLimitMs = if (operationBudget in 3_000L..30_000L) minOf(operationBudget - 1_500L, 5_500L) else operationBudget
                    val task = scope.launch(PlaybackDiagnosticSession.context(message.data.getString("diagnosticSession").orEmpty()), start = CoroutineStart.LAZY) {
                        val lifetime = SpiderSearchRun()
                        var futureRef: java.util.concurrent.Future<SpiderResult<TvBoxSpiderWorker.SearchExecutionResult>>? = null
                        val response = try {
                            if (retiring) SpiderIpc.error("Spider 会话正在回收")
                            else {
                                SpiderStartupTrace.mark(applicationContext, SpiderStartupTrace.Stage.SEARCH)
                                val future = searchExecutor.submit<SpiderResult<TvBoxSpiderWorker.SearchExecutionResult>> {
                                    var readLocked = false
                                    try {
                                        runtimeRwLock.readLock().lockInterruptibly()
                                        readLocked = true
                                        if (!lifetime.begin()) return@submit SpiderResult.Failure("检索已取消")
                                        if (!searchingSites.add(site.key)) return@submit SpiderResult.Failure("站点仍在结束上次搜索")
                                        try {
                                            SpiderNetworkTrace.inSearch(lifetime) {
                                                worker.searchWarmSiteBlocking(site, keyword)
                                            }
                                        } finally {
                                            searchingSites.remove(site.key)
                                        }
                                    } finally {
                                        if (readLocked) runtimeRwLock.readLock().unlock()
                                        if (lifetime.finishAndWasLingering()) lingeringHungSearches.decrementAndGet()
                                    }
                                }
                                futureRef = future
                                concurrentJobs[id] = ConcurrentSearchJob(reply, future, lifetime)
                                try {
                                    when (val result = future.get(softLimitMs, TimeUnit.MILLISECONDS)) {
                                        is SpiderResult.Ready -> JSONObject().put("ok", true)
                                            .put("queryIdentity", SourceHealthIndex.digest(keyword))
                                            .put("rawCount", result.value.rawCount)
                                            .put("parsedCount", result.value.films.size)
                                            .put("quick", result.value.quick)
                                            .put("films", JSONArray().apply {
                                                result.value.films.take(60).forEach { put(SpiderIpc.film(it)) }
                                            })
                                        is SpiderResult.Failure -> SpiderIpc.error(result.message)
                                    }
                                } catch (_: java.util.concurrent.TimeoutException) {
                                    cancelSearch(future, lifetime)
                                    SpiderIpc.error("站点搜索超时").put("searchTimeout", true)
                                } catch (e: java.util.concurrent.ExecutionException) {
                                    SpiderIpc.error(SpiderFailureDetails.message(e.cause ?: e))
                                }
                            }
                        } catch (cancelled: CancellationException) {
                            futureRef?.let { cancelSearch(it, lifetime) }
                            throw cancelled
                        } catch (e: Exception) {
                            SpiderFailureTrace.record(applicationContext, e)
                            SpiderIpc.error(SpiderFailureDetails.message(e))
                        } finally {
                            if (futureRef == null) lifetime.cancelQueued()
                            concurrentJobs.remove(id)
                        }
                        val bounded = if (retiring) SpiderIpc.error("授权已取消，请重试。")
                            else if (response.toString().length <= SpiderIpc.MAX_RESPONSE_CHARS) response
                            else SpiderIpc.error("Spider 返回内容超过进程通信限制")
                        val responseMessage = Message.obtain(null, operation).apply {
                            arg1 = id
                            data = Bundle().apply { putString("payload", bounded.toString()) }
                        }
                        try { reply.send(responseMessage) }
                        catch (e: android.os.RemoteException) {
                            Log.w("HerrinSpiderWorker", "Caller went away")
                        }
                    }
                    operations[id] = task
                    task.invokeOnCompletion { operations.remove(id, task) }
                    task.start()
                    return@Handler true
                }
            }
            val task = scope.launch(PlaybackDiagnosticSession.context(message.data.getString("diagnosticSession").orEmpty()), start = CoroutineStart.LAZY) {
                val response = lock.withLock {
                    if (retiring) return@withLock SpiderIpc.error("Spider 会话正在回收")
                    activeOperation = id
                    authCaller = reply to id
                    val started = android.os.SystemClock.elapsedRealtime()
                    val expiryLock = Any()
                    var finished = false
                    var terminate: java.util.concurrent.ScheduledFuture<*>? = null
                    fun armWatchdog(authorizing: Boolean) = synchronized(expiryLock) {
                        if (finished) return@synchronized
                        terminate?.cancel(false)
                        val ordinary = if (operationBudget == 150_000L) 160_000L else operationBudget + 300
                        val remaining = SpiderAuthorizationProtocol.FOREGROUND_LIMIT_MS -
                            (android.os.SystemClock.elapsedRealtime() - started)
                        val delay = if (!foregroundAuthorization) ordinary else
                            minOf(remaining, if (authorizing) SpiderAuthorizationProtocol.TIMEOUT_MS + 15_000 else ordinary)
                        terminate = watchdog.schedule({
                            SpiderStartupTrace.mark(applicationContext, SpiderStartupTrace.Stage.WATCHDOG)
                            android.os.Process.killProcess(android.os.Process.myPid())
                        }, delay.coerceAtLeast(1), TimeUnit.MILLISECONDS)
                    }
                    armWatchdog(false)
                    SpiderRuntimeActivityHost.begin(id, { ticket ->
                        reply.send(Message.obtain(null, SpiderIpc.ACTIVITY_REQUEST).apply {
                            arg1 = id; replyTo = incoming
                            data = Bundle().apply { putString("ticket", ticket) }
                        })
                    }, { cancelled ->
                        if (activeOperation == id && operation != SpiderIpc.ACTIVITY_SELF_TEST) {
                            operations[id]?.cancel()
                            runCatching { reply.send(Message.obtain(null, operation).apply {
                                arg1 = id
                                data = Bundle().apply {
                                    putString("payload", SpiderIpc.error(if (cancelled)
                                        SpiderAuthorizationProtocol.CANCELLED_RESULT else "AUTH_WINDOW_FAILED")
                                        .put("authorizationEnded", true).toString())
                                }
                            }) }
                            watchdog.schedule({
                                // A cooperative provider keeps its original signed-in Spider.
                                // Only the exact operation still stuck in plugin code is killed.
                                if (activeOperation == id) android.os.Process.killProcess(android.os.Process.myPid())
                            }, 2_500, TimeUnit.MILLISECONDS)
                        }
                    }, { waiting -> if (foregroundAuthorization) armWatchdog(waiting) })
                    try {
                        require(payload.length <= SpiderIpc.MAX_REQUEST_CHARS) { "Spider 请求超过进程通信限制" }
                        val request = JSONObject(payload)
                        when (operation) {
                            SpiderIpc.BROWSE -> {
                                if (request.optBoolean("searchOnly") && operationBudget <= 12_000L) activeWarmup = id
                                val site = SpiderIpc.readSite(request.getJSONObject("site"))
                                val warehouse = TvBoxConfig.Single(
                                    sites = listOf(site), lives = emptyList(),
                                    hasExternalEngine = true,
                                    spiderJar = request.optString("defaultJar").takeIf { it.isNotBlank() },
                                    vipFlags = request.optJSONArray("vipFlags")?.let { array ->
                                        (0 until minOf(array.length(), 32)).mapNotNull { index ->
                                            array.optString(index).trim().take(80).takeIf { it.isNotBlank() }
                                        }
                                    }.orEmpty(),
                                    jsonParsers = SpiderIpc.readJsonParsers(
                                        request.optJSONArray("jsonParsers")),
                                    playbackParsers = SpiderIpc.readPlaybackParsers(
                                        request.optJSONArray("playbackParsers")))
                                val secret = request.getString("originSecret")
                                require(secret.matches(Regex("[a-f0-9-]{36}"))) { "Spider 授权会话无效" }
                                val access = SpiderActivationAccess(runtimeRwLock)
                                val result = worker.browse(site, warehouse, secret,
                                    loadHome = !request.optBoolean("searchOnly"), access = access,
                                    recoveringInit = messageRecovering)
                                when (result) {
                                    is SpiderResult.Ready -> JSONObject().put("ok", true)
                                        .put("films", JSONArray().apply {
                                            result.value.take(80).forEach { put(SpiderIpc.film(it)) }
                                        })
                                    is SpiderResult.Failure -> SpiderIpc.error(result.message)
                                        .put("bootFault",result.bootFault?.name)
                                }.put("lockMs",access.waitMs).put("sibling",access.shared)
                            }
                            SpiderIpc.SEARCH -> {
                                SpiderStartupTrace.mark(applicationContext,SpiderStartupTrace.Stage.SEARCH)
                                val site = SpiderIpc.readSite(request.getJSONObject("site"))
                                val keyword = request.optString("query").trim().take(120)
                                worker.activateWarmSiteForIpc(site.key)
                                when (val result = worker.search(site, keyword)) {
                                    is SpiderResult.Ready -> JSONObject().put("ok", true)
                                        .put("queryIdentity", SourceHealthIndex.digest(keyword))
                                        .put("rawCount",worker.lastSearchCounts.first).put("parsedCount",worker.lastSearchCounts.second)
                                        .put("quick",worker.lastSearchQuick)
                                        .put("films", JSONArray().apply {
                                            result.value.take(60).forEach { put(SpiderIpc.film(it)) }
                                        })
                                    is SpiderResult.Failure -> SpiderIpc.error(result.message)
                                }
                            }
                            SpiderIpc.DETAILS -> {
                                val targetFilm = SpiderIpc.readFilm(request.getJSONObject("film"))
                                val exclusiveAccess = SpiderActivationAccess(runtimeRwLock)
                                when (val result = worker.details(targetFilm, access = exclusiveAccess, activateSite = {
                                    targetFilm.spiderOrigin?.site?.takeIf { it.isNotBlank() }?.let {
                                        worker.activateWarmSiteForIpc(it)
                                    }
                                })) {
                                    is SpiderResult.Ready -> JSONObject().put("ok", true)
                                        .put("film", SpiderIpc.film(result.value))
                                    is SpiderResult.Failure -> SpiderIpc.error(result.message)
                                }
                            }
                            SpiderIpc.WAIT_FOR_SEARCHES -> {
                                // Proactively cancel active background searches so foreground
                                // playback acquires the exclusive runtime lock promptly.
                                for (job in concurrentJobs.values.toList()) {
                                    cancelSearch(job.future, job.lifetime)
                                }
                                // Never enter a provider or receive any film, URL or credentials.
                                // A timed-out search still holds its read lock until it exits.
                                val access = SpiderActivationAccess(runtimeRwLock)
                                val acquired = java.util.concurrent.atomic.AtomicBoolean(false)
                                exclusiveWaiters.incrementAndGet()
                                val waiterWatchdog = if (lingeringHungSearches.get() > 0) {
                                    watchdog.schedule({
                                        if (!acquired.get()) retireOnBlockedWatchdog()
                                    }, 1_500L, TimeUnit.MILLISECONDS)
                                } else null
                                try {
                                    kotlinx.coroutines.runInterruptible(Dispatchers.IO) {
                                        access.run(addOnly = false) { acquired.set(true) }
                                    }
                                } finally {
                                    waiterWatchdog?.cancel(false)
                                    exclusiveWaiters.decrementAndGet()
                                }
                                JSONObject().put("ok", true).put("lockMs", access.waitMs)
                            }
                            SpiderIpc.RELEASE_PLAYBACK -> {
                                proxySelfTest?.close()
                                proxySelfTest = null
                                worker.releasePlayback()
                                JSONObject().put("ok", true)
                            }
                            SpiderIpc.ACTIVITY_SELF_TEST -> {
                                check((applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0)
                                val host = CatVodRuntime.activity()
                                val mainHost = withContext(Dispatchers.Main.immediate) { CatVodRuntime.activity() }
                                JSONObject().put("ok", true).put("probe_only", true).put("host_ready", host is SpiderRuntimeActivity)
                                    .put("pid", android.os.Process.myPid())
                                    .put("main_has_same_window", host != null && mainHost === host)
                                    .put("secure", host?.window?.attributes?.flags?.and(android.view.WindowManager.LayoutParams.FLAG_SECURE) != 0 && host != null)
                                    .put("window_attached", host?.window?.decorView?.windowToken != null)
                            }
                            SpiderIpc.PROXY_SELF_TEST -> {
                                check((applicationInfo.flags and
                                    android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0) {
                                    "Proxy smoke endpoint disabled in production"
                                }
                                val active = proxySelfTest ?: NativeFongMiProxy("ci-proxy", { _ ->
                                    arrayOf(200, "video/mp4",
                                        java.io.ByteArrayInputStream(byteArrayOf(8, 9, 10)))
                                }, null).also { proxySelfTest = it }
                                JSONObject().put("ok", true)
                                    .put("uri", active.siteUrl() + "&part=probe")
                            }
                            SpiderIpc.PLAY -> {
                                SpiderPlaybackEvidence.clear()
                                val targetFilm = SpiderIpc.readFilm(request.getJSONObject("film"))
                                val exclusiveAccess = SpiderActivationAccess(runtimeRwLock)
                                val result = worker.play(targetFilm,
                                    request.optInt("episode"), request.optString("line"),
                                    request.optBoolean("allowHttp"),
                                    foregroundPlayback = request.optBoolean("foregroundPlayback"),
                                    access = exclusiveAccess,
                                    activateSite = {
                                        targetFilm.spiderOrigin?.site?.takeIf { it.isNotBlank() }?.let {
                                            worker.activateWarmSiteForIpc(it)
                                        }
                                    })
                                when (result) {
                                    is PlaybackResult.Ready -> SpiderIpc.playback(result.media)
                                    is PlaybackResult.Unavailable -> SpiderIpc.error(result.reason)
                                }.put("playbackEvidence", SpiderPlaybackEvidence.snapshot())
                            }
                            else -> SpiderIpc.error("不支持的插件操作")
                        }
                    } catch (cancel: CancellationException) {
                        throw cancel
                    } catch (e: Exception) {
                        SpiderFailureTrace.record(applicationContext, e)
                        Log.e("HerrinSpiderWorker", "Spider operation failed: ${e.javaClass.simpleName}")
                        SpiderIpc.error(SpiderFailureDetails.message(e))
                    } catch (e: LinkageError) {
                        SpiderFailureTrace.record(applicationContext, e)
                        Log.e("HerrinSpiderWorker", "Spider linkage failed: ${e.javaClass.simpleName}")
                        SpiderIpc.error(SpiderFailureDetails.message(e))
                    } finally {
                        SpiderRuntimeActivityHost.end(id)
                        activeWarmup = -1
                        activeOperation = -1
                        authorization.cancel()
                        authCaller = null
                        synchronized(expiryLock) {
                            finished = true
                            terminate?.cancel(false)
                        }
                    }
                }
                val bounded = if (retiring) SpiderIpc.error("授权已取消，请重试。")
                    else if (response.toString().length <= SpiderIpc.MAX_RESPONSE_CHARS) response
                    else SpiderIpc.error("Spider 返回内容超过进程通信限制")
                val responseMessage = Message.obtain(null, operation).apply {
                    arg1 = id
                    data = Bundle().apply { putString("payload", bounded.toString()) }
                }
                try { reply.send(responseMessage) }
                catch (e: android.os.RemoteException) {
                    Log.w("HerrinSpiderWorker", "Caller went away")
                }
            }
            operations[id] = task
            task.invokeOnCompletion { operations.remove(id, task) }
            task.start()
        }
        true
    })

    override fun onCreate() {
        super.onCreate()
        val previousHandler=Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            SpiderFailureTrace.uncaught(applicationContext, error)
            SpiderFailureTrace.record(applicationContext,error)
            previousHandler?.uncaughtException(thread,error)
        }
        // Chromium browser parser lives only in the :spider process.
        if (android.os.Build.VERSION.SDK_INT >= 28) {
            runCatching { android.webkit.WebView.setDataDirectorySuffix("herrin-spider") }
        }
        val process = (getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager)
            .runningAppProcesses?.firstOrNull { it.pid == android.os.Process.myPid() }?.processName
        check(process == "$packageName:spider") { "Spider must run in its dedicated process" }
        CatVodRuntime.setActivity(SpiderRuntimeActivityHost::activity)
        CatVodRuntime.setToast {
            RuntimeDiagnostics.record("AUTHORIZATION", "PLUGIN_NOTIFICATION_SUPPRESSED")
            SpiderNetworkTrace.event("PLUGIN_NOTIFICATION")
        }
        CatVodRuntime.setDialog { options, callback ->
            SpiderNetworkTrace.event("AUTH_ORIGINAL_DIALOG_REQUESTED")
            SpiderRuntimeActivityHost.dialog(options, callback)
        }
    }

    override fun onBind(intent: Intent?): IBinder = incoming.binder

    override fun onDestroy() {
        authorization.cancel()
        SpiderRuntimeActivityHost.end()
        CatVodRuntime.setActivity(null)
        CatVodRuntime.setToast(null)
        CatVodRuntime.setDialog(null)
        proxySelfTest?.close()
        proxySelfTest = null
        scope.cancel()
        // A plugin's destroy can also hang; the deadline runs off the main looper.
        val terminate = watchdog.schedule({
            android.os.Process.killProcess(android.os.Process.myPid())
        }, 5, TimeUnit.SECONDS)
        try { worker.close() }
        finally {
            terminate.cancel(false)
            searchExecutor.shutdownNow()
            // Keep an in-flight operation's deadline alive if cancellation was
            // ignored in JNI. Normal cancellation completes and stops the timer.
            scope.coroutineContext[Job]?.invokeOnCompletion { if(!retiring)watchdog.shutdownNow() }
            super.onDestroy()
        }
    }
}

/** Main-process facade: a plugin crash becomes a failure, not a TV UI crash.
 * HERRIN 2026-11-05: source-intent epochs extend the pinned FongMi
 * 305dff233cde512e2c83f71529b7c3ecfd61fefc closed-loader publication contract
 * across Binder suspension, explicit revocation and source switching.
 */
internal class TvBoxSpiderBridge(context: Context) {
    private val app = context.applicationContext
    private val concurrentSearchSlots = kotlinx.coroutines.sync.Semaphore(3)
    private val foregroundActivity = java.lang.ref.WeakReference(run {
        var candidate = context
        while (candidate is android.content.ContextWrapper && candidate !is android.app.Activity && candidate.baseContext !== candidate)
            candidate = candidate.baseContext
        candidate as? android.app.Activity
    })
    private val kernelPages = HerrinKernelRuntime.find()?.pages
    internal fun configureKernelWarehouse(root: String, allowHttp: Boolean) { kernelPages?.warehouse(root, allowHttp) }
    internal fun kernelOwns(film: Film): Boolean = kernelPages?.owns(film) == true
    internal fun kernelPlaybackLease(): String? = kernelPages?.playbackLease()
    private val pending = mutableMapOf<Int, CompletableDeferred<String>>()
    private val cooperativeCancels = mutableMapOf<Int, CompletableDeferred<Boolean>>()
    private val searchRequests=mutableSetOf<Int>()
    private val concurrentSearchRequestIds = mutableSetOf<Int>()
    private val waitingForBind = mutableListOf<CompletableDeferred<Messenger>>()
    private val nextId = SpiderIpc.requestIds
    @Volatile private var remote: Messenger? = null
    private var bound = false
    private var closed = false
    private val closeRequested = java.util.concurrent.atomic.AtomicBoolean(false)
    private val requests = Mutex()
    private val cleanupScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var cleanupJob: Job? = null
    private var retiredUntil = 0L
    private var retiringBinder:IBinder?=null
    private var retirementDeath:CompletableDeferred<Unit>?=null
    private var retirementDeathRecipient:IBinder.DeathRecipient?=null
    private var retirement:CompletableDeferred<Boolean>?=null
    private var retirementId=-1
    private var retirementReaper:Job?=null
    internal fun pendingSearchRequests(): Int = pending.size

    /** Cooperatively cancel in-flight concurrent background Spider searches so foreground playback starts promptly without killing :spider. */
    fun cancelBackgroundSearches() {
        cleanupScope.launch {
            val server = remote ?: return@launch
            val ids = concurrentSearchRequestIds.toList()
            for (id in ids) {
                runCatching {
                    server.send(Message.obtain(null, SpiderIpc.CANCEL_REQUEST).apply {
                        arg1 = id
                        arg2 = 1 // soft cancel concurrent SEARCH only; never trigger mustRetire kill
                        replyTo = responses
                    })
                }
            }
        }
    }
    @Volatile private var generation = 0
    @Volatile private var hydratedGeneration = -1
    private val sourceSession = SpiderSourceSession()
    private val warmDescriptors = object : LinkedHashMap<String, String>(48, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?): Boolean = size > 48
    }
    private val configurationEpoch=java.util.concurrent.atomic.AtomicLong()
    private val explicitBrowseEpoch = java.util.concurrent.atomic.AtomicLong()
    internal fun configurationTicket()=configurationEpoch.get()
    private val lastBrowse: String? get() = sourceSession.descriptor()
    /** A read-only hint, not execution authorization; worker verifies identity. */
    fun approvedActiveSiteKey(): String? = if (kernelPages != null) kernelPages.activeSite() else lastBrowse?.let { payload ->
        runCatching { JSONObject(payload).getJSONObject("site").optString("key")
            .takeIf(String::isNotBlank) }.getOrNull()
    }

    // Only host-observed Binder/transport events authorize a single replay.
    // Provider messages, authentication denials and initialization errors do not.
    private enum class TransportFault { PROCESS_EXITED, DISCONNECTED, TIMEOUT }
    @Volatile private var lastTransportFault: TransportFault? = null
    private val workerDeaths = java.util.concurrent.atomic.AtomicLong()
    private val bindingRecovery = SpiderBindingRecovery { android.os.SystemClock.elapsedRealtime() }
    @Volatile private var playingLease = -1L
    private val activationRecovery = SpiderActivationRecovery { android.os.SystemClock.elapsedRealtime() }

    private fun recordExitDiagnosticsAsync(event: String) {
        val observedAt = System.currentTimeMillis()
        RuntimeDiagnostics.record("DETAIL", event, level = "WARN")
        cleanupScope.launch(Dispatchers.IO) {
            // Read the old breadcrumb first, before a replacement worker can overwrite it.
            val stage = SpiderStartupTrace.recent(app)
            val uncaught = SpiderFailureTrace.recentUncaught(app, observedAt)
            val lowMemory = runCatching {
                val info = ActivityManager.MemoryInfo()
                (app.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager).getMemoryInfo(info)
                if (info.lowMemory) 1L else 0L
            }.getOrDefault(-1L)
            delay(250)
            val meta = SpiderExitDiagnostics.recentMetadata(app, observedAt - 15_000L)
            if (meta != null || stage != null || uncaught != 0 || lowMemory >= 0) {
                RuntimeDiagnostics.record(
                    "DETAIL",
                    "SPIDER_EXIT_DIAGNOSIS",
                    "UNCAUGHT_KIND" to uncaught.toLong(), "LOW_MEMORY" to lowMemory,
                    "REASON_CODE" to (meta?.get("reason_code") ?: -1L),
                    "EXIT_STATUS" to (meta?.get("exit_status") ?: -1L),
                    level = "WARN",
                    evidence = JSONObject().apply {
                        if (stage != null) put("stage", stage)
                    }
                )
            }
        }
    }

    private val responses: Messenger = Messenger(Handler(Looper.getMainLooper()) { message ->
        if(message.what==SpiderIpc.CANCEL_REQUEST){
            cooperativeCancels.remove(message.arg1)?.complete(message.arg2==1)
            if(message.arg1==retirementId)retirement?.complete(message.arg2==1)
            return@Handler true
        }
        if (message.what == SpiderIpc.ACTIVITY_REQUEST) {
            val operation = message.arg1
            val ticket = message.data.getString("ticket")
            val server = message.replyTo
            val activity = foregroundActivity.get()
            val current = pending.containsKey(operation) && operation !in searchRequests &&
                server?.binder == remote?.binder &&
                ticket?.matches(Regex("[a-f0-9-]{36}")) == true && activity != null &&
                !activity.isFinishing && !activity.isDestroyed &&
                (activity !is androidx.lifecycle.LifecycleOwner || activity.lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED)) &&
                (activity !is MainActivity || activity.canPresentSourceWindow())
            var launched = false
            if (current) try {
                requireNotNull(activity).startActivity(Intent(activity, SpiderRuntimeActivity::class.java)
                    .putExtra(SpiderRuntimeActivity.EXTRA_TICKET, ticket))
                launched = true
                HerrinPlaybackDiagnosticJournal.record("SPIDER", "ACTIVITY_FOREGROUND_LAUNCH")
            } catch (_: RuntimeException) {
                HerrinPlaybackDiagnosticJournal.record("SPIDER", "ACTIVITY_LAUNCH_FAILED")
            }
            if (!launched) runCatching { server?.send(Message.obtain(null, SpiderIpc.ACTIVITY_DENIED).apply {
                arg1 = operation; replyTo = responses
                data = Bundle().apply { putString("ticket", ticket) }
            }) }
            return@Handler true
        }
        if (message.what == SpiderIpc.AUTH_SHOW || message.what == SpiderIpc.AUTH_CLOSE) {
            // Android recycles Message immediately after this Handler returns.
            // UI actions happen later: capture values, never the pooled Message.
            val operationId = message.arg1
            val dialogId = message.arg2
            val server = message.replyTo
            val respond: (String?) -> Unit = { button ->
                runCatching { server?.send(Message.obtain(null, SpiderIpc.AUTH_ACTION).apply {
                    arg1 = operationId; arg2 = dialogId
                    replyTo = responses
                    data = Bundle().apply { if (button != null) putString("button", button) }
                }) }
                Unit
            }
            if (pending.containsKey(message.arg1)) {
                HerrinPlaybackDiagnosticJournal.record("SPIDER",
                    if (message.what == SpiderIpc.AUTH_CLOSE) "AUTH_DIALOG_CLOSE_RECEIVED" else "AUTH_DIALOG_SHOW_RECEIVED")
                SpiderAuthorizationUi.receive(this, message.arg1, message.arg2,
                    if (message.what == SpiderIpc.AUTH_CLOSE) null else message.data.getString("payload"), respond)
            } else {
                HerrinPlaybackDiagnosticJournal.record("SPIDER", "AUTH_DIALOG_EXPIRED_OPERATION")
                respond(null)
            }
            return@Handler true
        }
        val deferred = pending.remove(message.arg1)
        deferred?.complete(message.data.getString("payload").orEmpty())
        true
    })
    private var connection: ServiceConnection? = null

    private fun newConnection(epoch: Int) = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            if (epoch != generation || connection !== this) return
            if (binder == null) {
                invalidate("Spider 服务未提供 Binder")
                return
            }
            val messenger = Messenger(binder)
            remote = messenger
            waitingForBind.takeWaiters().forEach { it.complete(messenger) }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            if (epoch != generation || connection !== this) return
            // Invalidate IMMEDIATELY so the next user action can bind a fresh
            // service; never hold dead Messenger references while waiting for
            // the OS to publish a diagnostic record.
            // HistoricalProcessExitReasons is a Binder query and recent()
            // reads disk. Playback enriches this diagnosis asynchronously;
            // neither belongs in the main-thread service-death callback.
            recordExitDiagnosticsAsync("SPIDER_PROCESS_EXITED")
            invalidate("Spider 子进程异常退出；可换一条直链或重新应用站点", TransportFault.PROCESS_EXITED)
        }

        override fun onBindingDied(name: ComponentName?) {
            if (epoch != generation || connection !== this) return
            recordExitDiagnosticsAsync("SPIDER_BINDING_DIED")
            invalidate("Spider 服务连接失效，请重试", TransportFault.DISCONNECTED)
        }

        override fun onNullBinding(name: ComponentName?) {
            if (epoch != generation || connection !== this) return
            invalidate("Spider 服务未提供 Binder")
        }
    }

    /** Main-thread only: release dead registrations and reject every outstanding caller. */
    private fun invalidate(reason: String, fault: TransportFault? = null, revokeSession: Boolean = true) {
        lastTransportFault = fault
        if (fault == TransportFault.PROCESS_EXITED || fault == TransportFault.DISCONNECTED)
            workerDeaths.incrementAndGet()
        if (revokeSession && (pending.keys.any { it in searchRequests } || cooperativeCancels.isNotEmpty()))
            sourceSession.revoke()
        synchronized(warmDescriptors) { warmDescriptors.clear() }
        SpiderAuthorizationUi.clear(this)
        generation++
        hydratedGeneration = -1
        remote = null
        val registration = connection
        connection = null
        if (bound && registration != null) runCatching { app.unbindService(registration) }
        bound = false
        // Detach every collection before waking any coroutine. On the main
        // looper a completion can immediately remove itself or start a new bind.
        val waiters = waitingForBind.takeWaiters()
        val cancellations = cooperativeCancels.takeWaiters()
        val responses = pending.takeWaiters()
        playingLease = -1L
        waiters.forEach { it.completeExceptionally(IllegalStateException(reason)) }
        cancellations.forEach { it.complete(true) }
        val failure = SpiderIpc.error(reason).toString()
        responses.forEach { it.complete(failure) }
    }

    private suspend fun service(): Messenger {
        check(kernelPages == null) { "Legacy Spider execution is disabled in whole-kernel mode" }
        flushPendingCloseOnMain()
        check(!closed) { "Spider 执行服务已关闭" }
        val remaining = retiredUntil - android.os.SystemClock.uptimeMillis()
        if (remaining > 0) delay(remaining)
        val old=retiringBinder
        if(old!=null){
            val signal=retirement
            fun gone()=retirementDeath?.isCompleted==true ||!old.isBinderAlive
            withTimeoutOrNull(600){while(signal?.isCompleted!=true &&!gone())delay(20)}
            val retired=if(signal?.isCompleted==true)signal.await() else null
            if(retired!=false){
                withTimeoutOrNull(800){while(!gone())delay(20)}
                check(gone()){"Spider 子进程仍在回收，未复用旧执行会话"}
            }
            retirementDeathRecipient?.let { runCatching { old.unlinkToDeath(it,0) } }
            retirementDeathRecipient=null;retirementDeath=null
            retiringBinder=null;retirement=null
            retirementReaper?.cancel();retirementReaper=null
        }
        remote?.let { return it }
        val waiter = CompletableDeferred<Messenger>()
        waitingForBind += waiter
        try {
            if (!bound) {
                val registration = newConnection(generation)
                connection = registration
                bound = app.bindService(Intent(app, TvBoxSpiderService::class.java),
                    registration, Context.BIND_AUTO_CREATE)
                check(bound) { "系统拒绝启动 Spider 子进程" }
            }
            return withTimeout(10_000) { waiter.await() }
        } catch (timeout: TimeoutCancellationException) {
            invalidate("Spider 服务启动超时，请重试", TransportFault.TIMEOUT)
            throw timeout
        } finally {
            waitingForBind.remove(waiter)
            waiter.cancel()
        }
    }

    // Serialize source changes and media calls. A Binder death can be observed
    // during playerContent, so rehydrate the exact approved source before one
    // replay. Never replay a failed browse or an authentication/provider error.
    private suspend fun request(operation: Int, payload: JSONObject,
        invocation: Long = sourceSession.snapshot()): SpiderResult<JSONObject> {
        // Warmed SEARCH requests run concurrently across independent sites without
        // blocking the exclusive lifecycle mutex used for browse/details/playback.
        if (operation == SpiderIpc.SEARCH) {
            val authority = kotlinx.coroutines.currentCoroutineContext()[SpiderSearchAuthority]
            if (authority != null && authority.configuration != configurationEpoch.get())
                return SpiderResult.Failure("来源配置已改变，已取消旧检索")
            val siteKey = runCatching { payload.getJSONObject("site").optString("key") }.getOrNull().orEmpty()
            val canRunConcurrently = siteKey.isNotBlank() && withContext(Dispatchers.Main.immediate) {
                flushPendingCloseOnMain()
                val activeRemote = remote
                activeRemote != null && activeRemote.binder.isBinderAlive &&
                    hydratedGeneration == generation &&
                    sourceSession.isCurrent(invocation) &&
                    synchronized(warmDescriptors) { warmDescriptors.containsKey(siteKey) }
            }
            if (canRunConcurrently) {
                return concurrentSearchSlots.withPermit {
                    SpiderDiscoveryTurn.beforeRequest()
                    if (!sourceSession.isCurrent(invocation))
                        return@withPermit SpiderResult.Failure("Spider 会话已结束或变化，已取消操作")
                    sendRequest(operation, payload, invocation, cooperativeCancel = true)
                }
            }
        }
        // Capture the intent before waiting for another loader operation.
        // An explicit close/source change must retire queued work as well.
        val startExplicitBrowse = explicitBrowseEpoch.get()
        return requests.withLock {
            // Another operation may have held this queue since before the click.
            // Yield before changing epochs or submitting any background IPC.
            SpiderDiscoveryTurn.beforeRequest()
            val authority=kotlinx.coroutines.currentCoroutineContext()[SpiderSearchAuthority]
            if(authority!=null &&authority.configuration!=configurationEpoch.get())
                return@withLock SpiderResult.Failure("来源配置已改变，已取消旧检索")
            // Process death is observable before onServiceDisconnected arrives.
            // Retire its registration before taking the new operation's generation.
            withContext(Dispatchers.Main.immediate) {
                flushPendingCloseOnMain()
                if (remote?.binder?.isBinderAlive == false)
                    invalidate("Spider 子进程异常退出；正在恢复站点", TransportFault.PROCESS_EXITED)
            }
            if (operation == SpiderIpc.BROWSE) {
                val requestSiteKey = runCatching { payload.getJSONObject("site").optString("key") }.getOrNull().orEmpty()
                val isSearchOnly = payload.optBoolean("searchOnly")
                val runtimeKey = if (isSearchOnly && authority != null) {
                    val jar = payload.optJSONObject("site")?.optString("jar").orEmpty()
                        .ifBlank { payload.optString("defaultJar") }
                    jar.takeIf { it.isNotBlank() }?.let { authority.configuration.toString() + ":" + SourceHealthIndex.digest(it) }
                } else null
                suspend fun initialize(ticket: Long): SpiderResult<JSONObject> {
                    if (runtimeKey == null) return sendRequest(operation, payload, ticket)
                    val wait = activationRecovery.delayBefore(runtimeKey)
                    if (wait == null) {
                        RuntimeDiagnostics.record("DETAIL","SPIDER_WARMUP_COOLDOWN")
                        return SpiderResult.Failure("Spider 正在恢复，请稍后重试", workerLost = true)
                    }
                    if (wait > 0L) delay(wait)
                    if (authority?.configuration != configurationEpoch.get() || !sourceSession.isCurrent(ticket))
                        return SpiderResult.Failure("来源配置已改变，已取消旧检索")
                    val before = workerDeaths.get()
                    val outcome = sendRequest(operation, payload, ticket, cooperativeCancel = true,
                        recoveringInit = activationRecovery.recovering(runtimeKey))
                    if (outcome is SpiderResult.Failure && workerDeaths.get() != before && !outcome.authorizationEnded) {
                        val retry = activationRecovery.lost(runtimeKey)
                        RuntimeDiagnostics.record("DETAIL","SPIDER_WARMUP_LOST","RETRY" to if (retry) 1L else 0L)
                        return outcome.copy(workerLost = true, retryWarmup = retry)
                    }
                    if (outcome is SpiderResult.Ready) {
                        activationRecovery.healthy(runtimeKey)
                        bindingRecovery.healthy(runtimeKey)
                    } else if (outcome is SpiderResult.Failure) {
                        val fault = if (outcome.authorizationEnded) SpiderBootFault.DENIED
                            else outcome.bootFault ?: SpiderBootFault.OTHER
                        val reset = bindingRecovery.shouldRebind(runtimeKey,requestSiteKey,fault)
                        if (reset && !outcome.authorizationEnded) {
                            val detached = withContext(Dispatchers.Main.immediate) {
                                if (authority?.configuration != configurationEpoch.get() ||
                                    !sourceSession.isCurrent(ticket) || remote == null ||
                                    pending.isNotEmpty() || cooperativeCancels.isNotEmpty() ||
                                    playingLease != -1L) false
                                else {
                                    // Keep the user's configuration. Clear only the failed
                                    // service binding, exactly as for a manual re-selection.
                                    sourceSession.revoke()
                                    invalidate("Spider 初始化连续失败，重新连接执行服务")
                                    retiredUntil = android.os.SystemClock.uptimeMillis() + 250L
                                    true
                                }
                            }
                            if (detached) {
                                bindingRecovery.rebound(runtimeKey)
                                RuntimeDiagnostics.record("DETAIL","SPIDER_WARMUP_REBIND",
                                    evidence = JSONObject().put("category",fault.name))
                                // Only bootstrap, never a site's own init or an auth callback, may replay.
                                return outcome.copy(workerLost = true, retryWarmup = fault != SpiderBootFault.SITE_INIT)
                            }
                        }
                        if (fault.shared) return outcome.copy(workerLost = true)
                    }
                    return outcome
                }
                // Concurrent discovery coroutines wait on requests.withLock; refreshing the
                // live session ticket & originSecret inside the lock (still fenced by
                // SpiderSearchAuthority configurationEpoch) prevents sibling sites from failing
                // solely because the first site bumped sourceSession.epoch during cold hydration.
                val effectiveInvocation = if (isSearchOnly) {
                    withContext(Dispatchers.Main.immediate) {
                        if (authority != null && authority.configuration != configurationEpoch.get()) return@withContext null
                        val live = sourceSession.snapshot()
                        val secret = sourceSession.filmSecret(live) ?: return@withContext null
                        payload.put("originSecret", secret)
                        live
                    } ?: return@withLock SpiderResult.Failure("来源配置已改变，已取消旧检索")
                } else invocation
                if (isSearchOnly && sourceSession.isCurrent(effectiveInvocation) &&
                    withContext(Dispatchers.Main.immediate) {
                        val stored = if (requestSiteKey.isNotBlank()) {
                            synchronized(warmDescriptors) { warmDescriptors[requestSiteKey] } ?: lastBrowse
                        } else lastBrowse
                        remote != null && hydratedGeneration == generation &&
                            sourceSession.isCurrent(effectiveInvocation) &&
                            (authority == null || authority.configuration == configurationEpoch.get()) &&
                            stored?.let { previous ->
                                val applied = JSONObject(previous).apply { remove("searchOnly") }
                                val requested = JSONObject(payload.toString()).apply { remove("searchOnly") }
                                applied.toString() == requested.toString()
                            } == true
                    }) {
                    runtimeKey?.let(bindingRecovery::healthy)
                    HerrinPlaybackDiagnosticJournal.record("SPIDER", "INITIALIZE_REUSED")
                    return@withLock SpiderResult.Ready(JSONObject().put("films", JSONArray()))
                }
                // Warming another site for searchOnly within an already-hydrated warehouse session
                // must not bump sourceSession.epoch, or concurrent searches on sibling sites would cancel.
                val warmAdd = isSearchOnly && withContext(Dispatchers.Main.immediate) {
                    (authority == null || authority.configuration == configurationEpoch.get()) &&
                        remote != null && hydratedGeneration == generation &&
                        lastBrowse != null && sourceSession.isCurrent(effectiveInvocation)
                }
                if (warmAdd) {
                    val startGen = withContext(Dispatchers.Main.immediate) { generation }
                    val result = initialize(effectiveInvocation)
                    if (result !is SpiderResult.Ready) return@withLock result
                    return@withLock withContext(Dispatchers.Main.immediate) {
                        if (startGen != generation || !sourceSession.isCurrent(effectiveInvocation)) {
                            SpiderResult.Failure("Spider 会话已结束或变化，已取消应用")
                        } else {
                            if (requestSiteKey.isNotBlank()) synchronized(warmDescriptors) {
                                warmDescriptors[requestSiteKey] = payload.toString()
                            }
                            result
                        }
                    }
                }
                val started = withContext(Dispatchers.Main.immediate) {
                    if(authority!=null &&authority.configuration!=configurationEpoch.get())return@withContext null
                    sourceSession.beginBrowse(effectiveInvocation)?.let { ticket ->
                        if (!isSearchOnly) explicitBrowseEpoch.incrementAndGet()
                        hydratedGeneration = -1
                        ticket to generation
                    }
                } ?: return@withLock SpiderResult.Failure("Spider 会话已结束或变化，已取消应用")
                val result = initialize(started.first)
                if (result !is SpiderResult.Ready) return@withLock result
                return@withLock withContext(Dispatchers.Main.immediate) {
                    // Publish together with the binding generation on the same
                    // dispatcher as invalidate(), never after a stale success.
                    if (started.second != generation ||
                        !sourceSession.publish(started.first, payload.toString())) {
                        SpiderResult.Failure("Spider 会话已结束或变化，已取消应用")
                    } else {
                        if (requestSiteKey.isNotBlank()) synchronized(warmDescriptors) {
                            warmDescriptors[requestSiteKey] = payload.toString()
                        }
                        hydratedGeneration = generation
                        result
                    }
                }
            }
            val effectiveInvocation = if (sourceSession.isCurrent(invocation)) invocation
            else if ((operation == SpiderIpc.DETAILS || operation == SpiderIpc.PLAY) &&
                explicitBrowseEpoch.get() == startExplicitBrowse &&
                (authority == null || authority.configuration == configurationEpoch.get())) {
                // Sibling searchOnly cold hydration bumps epoch without rotating filmSecret
                // or explicitBrowseEpoch. Re-verify full film ownership against the live session;
                // revoked, reconfigured, or explicitly switched sessions still fail explicitly.
                withContext(Dispatchers.Main.immediate) {
                    val live = sourceSession.snapshot()
                    val filmJson = payload.optJSONObject("film")
                    val film = filmJson?.let { runCatching { SpiderIpc.readFilm(it) }.getOrNull() }
                    if (film != null && ownsFilm(film, live)) live else null
                } ?: return@withLock SpiderResult.Failure("Spider 会话已结束或变化，已取消操作",
                    expiredBeforePlay = operation == SpiderIpc.PLAY)
            } else {
                return@withLock SpiderResult.Failure("Spider 会话已结束或变化，已取消操作",
                    expiredBeforePlay = operation == SpiderIpc.PLAY)
            }
            val remembered = lastBrowse
                ?: return@withLock SpiderResult.Failure("Spider 站点尚未就绪，请重新应用站点",
                    expiredBeforePlay = operation == SpiderIpc.PLAY)
            for (attempt in 0..1) {
                if (!sourceSession.isCurrent(effectiveInvocation))
                    return@withLock SpiderResult.Failure("Spider 会话已结束或变化，已取消恢复")
                val startedGeneration = generation
                if (hydratedGeneration != generation) {
                    when (val restored = sendRequest(SpiderIpc.BROWSE, JSONObject(remembered), effectiveInvocation)) {
                        is SpiderResult.Failure -> return@withLock restored
                        is SpiderResult.Ready -> {
                            val current = withContext(Dispatchers.Main.immediate) {
                                if (startedGeneration != generation || !sourceSession.isCurrent(effectiveInvocation)) false
                                else { hydratedGeneration = generation; true }
                            }
                            if (!current)
                                return@withLock SpiderResult.Failure("Spider 会话已变化，请重试")
                        }
                    }
                }
                if (operation == SpiderIpc.PLAY && payload.optBoolean("foregroundPlayback")) {
                    // A search watchdog can retire the worker while PLAY would be
                    // blocked on its exclusive lock. Wait *before* dispatch so that
                    // only a provably unstarted selection can be rebound once.
                    val before = workerDeaths.get()
                    val gate = withContext(SpiderRequestBudget(10_500L)) {
                        sendRequest(SpiderIpc.WAIT_FOR_SEARCHES, JSONObject(), effectiveInvocation)
                    }
                    if (gate is SpiderResult.Failure || generation != startedGeneration ||
                        !sourceSession.isCurrent(effectiveInvocation) || explicitBrowseEpoch.get() != startExplicitBrowse) {
                        val canRenew = workerDeaths.get() != before && explicitBrowseEpoch.get() == startExplicitBrowse &&
                            (gate as? SpiderResult.Failure)?.authorizationEnded != true
                        RuntimeDiagnostics.record("PLAYBACK", "BEFORE_PLAY_INTERRUPTED",
                            "CAN_RENEW" to if (canRenew) 1L else 0L)
                        return@withLock SpiderResult.Failure("播放前来源会话已变化，请重试", expiredBeforePlay = canRenew)
                    }
                }
                val result = sendRequest(operation, payload, effectiveInvocation)
                // The worker may exit immediately after the denial. That
                // transport change cannot reopen an explicitly ended dialog.
                if (result is SpiderResult.Failure && result.authorizationEnded) return@withLock result
                if (!sourceSession.isCurrent(effectiveInvocation))
                    return@withLock SpiderResult.Failure("Spider 会话已结束或变化，已取消操作")
                if (startedGeneration == generation) return@withLock result
                if (result is SpiderResult.Ready)
                    return@withLock SpiderResult.Failure("Spider 会话已变化，请重试")
                if (operation == SpiderIpc.PLAY || attempt == 1 || lastTransportFault == null ||
                    kotlinx.coroutines.currentCoroutineContext()[SpiderRequestBudget] != null)
                    return@withLock result
                delay(400L) // Cancellation propagates; leaving playback never rebinds later.
                if (lastBrowse != remembered || closed || lastTransportFault == null)
                    return@withLock SpiderResult.Failure("Spider 会话已结束或变化，已取消恢复")
            }
            error("Unreachable bounded Spider recovery")
        }
    }

    private suspend fun sendRequest(operation: Int, payload: JSONObject,
        sourceEpoch: Long? = null, cooperativeCancel: Boolean = false, recoveringInit: Boolean = false): SpiderResult<JSONObject> = try {
        val diagnosticStart = System.nanoTime()
        val diagnosticEvent = when(operation) {
            SpiderIpc.BROWSE -> "INITIALIZE"; SpiderIpc.SEARCH -> "SEARCH"
            SpiderIpc.DETAILS -> "DETAILS_EPISODES"; SpiderIpc.PLAY -> "RESOLVE"
            SpiderIpc.WAIT_FOR_SEARCHES -> "BEFORE_PLAY"
            else -> "RESOURCE_RELEASE"
        }
        HerrinPlaybackDiagnosticJournal.record("SPIDER", diagnosticEvent + "_STARTED")
        val response = withContext(Dispatchers.Main.immediate) {
            check(sourceEpoch == null || sourceSession.isCurrent(sourceEpoch)) { "Spider 会话已结束或变化" }
            val encoded = payload.toString()
            require(encoded.length <= SpiderIpc.MAX_REQUEST_CHARS) { "Spider 请求超过进程通信限制" }
            val server = service()
            check(sourceEpoch == null || sourceSession.isCurrent(sourceEpoch)) { "Spider 会话已结束或变化" }
            val id = nextId.incrementAndGet()
            val deferred = CompletableDeferred<String>()
            val budget = kotlinx.coroutines.currentCoroutineContext()[SpiderRequestBudget]?.milliseconds
                ?.coerceIn(200,150_000) ?: 150_000L
            val foregroundAuthorization = operation == SpiderIpc.PLAY && payload.optBoolean("foregroundPlayback")
            pending[id] = deferred
            if (kotlinx.coroutines.currentCoroutineContext()[SpiderRequestBudget] != null) {
                searchRequests.add(id)
                if (operation == SpiderIpc.SEARCH) concurrentSearchRequestIds.add(id)
            }
            try {
                server.send(Message.obtain(null, operation).apply {
                    arg1 = id
                    replyTo = responses
                    data = Bundle().apply {
                        putString("payload", encoded)
                        putLong("operationBudgetMs", budget)
                        putBoolean("recoveringInit", recoveringInit)
                        putBoolean("foregroundAuthorization", foregroundAuthorization)
                        putString("diagnosticSession", PlaybackDiagnosticSession.id())
                    }
                })
                val responseMs = when {
                    foregroundAuthorization -> SpiderAuthorizationProtocol.FOREGROUND_LIMIT_MS + 5_000
                    budget == 150_000L -> 165_000L
                    else -> budget + 800
                }
                withTimeout(responseMs) { deferred.await() }
            } catch (cancel: CancellationException) {
                // A parent node budget also throws TimeoutCancellationException.
                // Give a warmed SEARCH the same cancellation handshake in both cases.
                if (cooperativeCancel && (operation == SpiderIpc.SEARCH || cancel !is TimeoutCancellationException)) {
                    val reply = CompletableDeferred<Boolean>()
                    cooperativeCancels[id] = reply
                    val sent = runCatching {
                        server.send(Message.obtain(null, SpiderIpc.CANCEL_REQUEST).apply {
                            arg1 = id; replyTo = responses
                        })
                    }.isSuccess
                    if (!sent) {
                        cooperativeCancels.remove(id)
                        retire(server, id)
                        retiredUntil = android.os.SystemClock.uptimeMillis() + 450
                        sourceSession.revoke()
                        invalidate("Spider 旧请求已取消，正在回收执行会话")
                    } else {
                        val expectedGen = generation
                        cleanupScope.launch {
                            val mustRetire = withTimeoutOrNull(700) { reply.await() } ?: true
                            cooperativeCancels.remove(id)
                            if (mustRetire && expectedGen == generation && remote?.binder === server.binder) {
                                retire(server, id)
                                retiredUntil = android.os.SystemClock.uptimeMillis() + 450
                                sourceSession.revoke()
                                invalidate("Spider 旧请求未响应取消，正在回收执行会话")
                            }
                        }
                    }
                } else {
                    retire(server,id)
                    retiredUntil = android.os.SystemClock.uptimeMillis() + 450
                    if (operation != SpiderIpc.PLAY) sourceSession.revoke()
                    if (cancel is TimeoutCancellationException) {
                        invalidate("Spider 操作超时，请重新应用站点", TransportFault.TIMEOUT)
                    } else invalidate("Spider 旧请求已取消，正在回收执行会话")
                }
                throw cancel
            } catch (error: android.os.RemoteException) {
                invalidate("Spider 服务已断开，请重试", TransportFault.DISCONNECTED)
                throw error
            } finally {
                pending.remove(id)
                searchRequests.remove(id)
                concurrentSearchRequestIds.remove(id)
                SpiderAuthorizationUi.clear(this@TvBoxSpiderBridge)
            }
        }
        HerrinPlaybackDiagnosticJournal.record("SPIDER", diagnosticEvent + "_RETURNED",
            "MS=" + ((System.nanoTime()-diagnosticStart)/1_000_000).coerceAtMost(99999))
        require(response.length <= SpiderIpc.MAX_RESPONSE_CHARS) { "Spider 返回内容超过进程通信限制" }
        val result = withContext(Dispatchers.Default){JSONObject(response)}
        if (operation == SpiderIpc.BROWSE && result.has("lockMs")) {
            val wait = result.optLong("lockMs").coerceIn(0, 150_000)
            if (wait >= 250L || result.optBoolean("sibling")) RuntimeDiagnostics.record("DETAIL",
                "NODE_RUNTIME_ACCESS", "WAIT_MS" to wait, "SHARED" to if (result.optBoolean("sibling")) 1L else 0L)
        } else if (operation == SpiderIpc.SEARCH && result.optBoolean("searchTimeout")) {
            RuntimeDiagnostics.record("DETAIL", "NODE_SEARCH_DEADLINE")
        }
        if (operation == SpiderIpc.PLAY) {
            val evidence = result.optJSONArray("playbackEvidence")
            if (!result.optBoolean("ok") && (evidence == null || evidence.length() == 0))
                HerrinPlaybackDiagnosticJournal.record("SPIDER", "PLAY_REPLY_WITHOUT_EVIDENCE")
            SpiderPlaybackEvidence.replay(evidence)
        }
        if (result.optBoolean("ok")) SpiderResult.Ready(result)
        else {
            val failureMessage = result.optString("message").ifBlank { "Spider 返回错误" }
            val boot = if (operation == SpiderIpc.BROWSE)
                SpiderBootFault.entries.firstOrNull { it.name == result.optString("bootFault") } else null
            if (operation == SpiderIpc.BROWSE) {
                val category = when {
                    boot != null -> "BOOT_" + boot.name
                    failureMessage.contains("异常退出") -> "PROCESS_EXITED"
                    failureMessage.contains("超时") -> "TIMEOUT"
                    failureMessage.contains("会话") || failureMessage.contains("配置") -> "SESSION_CHANGED"
                    failureMessage.contains("断开") || failureMessage.contains("失效") -> "DISCONNECTED"
                    else -> "PLUGIN_ERROR"
                }
                RuntimeDiagnostics.record("DETAIL", "SPIDER_BROWSE_FAILED",
                    evidence = JSONObject().put("category", category))
            }
            SpiderResult.Failure(failureMessage, authorizationEnded = result.optBoolean("authorizationEnded"),
                bootFault = boot, searchDeadline = operation == SpiderIpc.SEARCH && result.optBoolean("searchTimeout"))
        }
    } catch (timeout: TimeoutCancellationException) {
        kotlinx.coroutines.currentCoroutineContext().let { context -> context[Job]?.ensureActive() }
        SpiderResult.Failure("Spider 服务响应超时，请重新应用站点")
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (error: Exception) {
        if (operation == SpiderIpc.BROWSE) {
            RuntimeDiagnostics.record("DETAIL", "SPIDER_BROWSE_FAILED",
                evidence = JSONObject().put("category", error.javaClass.simpleName))
        }
        SpiderResult.Failure("Spider 服务错误：" + SpiderFailureDetails.message(error))
    }

    private fun retire(server:Messenger,id:Int){
        val old=server.binder
        val signal=CompletableDeferred<Boolean>()
        val previous=retiringBinder
        retirementDeathRecipient?.let { recipient->runCatching{previous?.unlinkToDeath(recipient,0)} }
        // isBinderAlive is only the last known state. After unbind, no service
        // callback is guaranteed; explicitly observe this exact Binder's death
        // before releasing its authority and binding a fresh child.
        val died=CompletableDeferred<Unit>()
        val deathRecipient=IBinder.DeathRecipient { died.complete(Unit) }
        retirementDeath=died;retirementDeathRecipient=deathRecipient
        try{old.linkToDeath(deathRecipient,0)}catch(_:android.os.RemoteException){died.complete(Unit)}
        retiringBinder=old;retirementId=id;retirement=signal
        runCatching { server.send(Message.obtain(null,SpiderIpc.CANCEL_REQUEST).apply{arg1=id;replyTo=responses}) }
        retirementReaper?.cancel()
        retirementReaper=cleanupScope.launch {
            // Give cooperative cancellation and the child's own 250ms reaper priority.
            delay(650)
            // A local test/host Binder must never authorize process retirement.
            if(old is android.os.Binder ||retiringBinder!==old ||died.isCompleted ||!old.isBinderAlive)return@launch
            if(signal.isCompleted &&!signal.await())return@launch
            val pid=withContext(Dispatchers.IO){
                runCatching {
                    val manager=app.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
                    ownedSpiderPid(android.os.Process.myPid(),android.os.Process.myUid(),app.packageName,
                        manager.runningAppProcesses.orEmpty().mapNotNull{info->info.processName?.let{
                            OwnedSpiderProcess(info.pid,info.uid,it)}})
                }.getOrNull()
            }
            // Recheck the exact retired Binder after the IO query. A new binding
            // or completed cancellation must not be killed by an old watchdog.
            if(pid!=null &&retiringBinder===old &&!died.isCompleted &&old.isBinderAlive &&
                !(signal.isCompleted &&!signal.await())) {
                SpiderHostRetirement.requests.incrementAndGet()
                android.os.Process.killProcess(pid)
            }
        }
    }

    suspend fun browse(site: TvBoxSite, config: TvBoxConfig.Single, searchOnly: Boolean = false,
        warehouse: String? = null, constructorWarmup: TvBoxSite? = null): SpiderResult<List<Film>> {
        kernelPages?.let {
            val authority = kotlinx.coroutines.currentCoroutineContext()[SpiderSearchAuthority]
            if (authority != null && authority.configuration != configurationEpoch.get())
                return SpiderResult.Failure("来源配置已改变，已取消旧检索")
            if (!searchOnly) configurationEpoch.incrementAndGet()
            return it.browse(site, config, searchOnly = searchOnly, origin = warehouse)
        }
        val invocation = sourceSession.snapshot()
        val payload = JSONObject().put("site", SpiderIpc.site(site))
            .put("searchOnly", searchOnly)
            .put("originSecret", sourceSession.filmSecret(invocation)
                ?: return SpiderResult.Failure("Spider 会话已变化"))
            .put("defaultJar", config.spiderJar ?: "")
            .put("vipFlags", JSONArray(config.vipFlags.take(32)))
            .put("jsonParsers", SpiderIpc.jsonParsers(config.jsonParsers))
            .put("playbackParsers", SpiderIpc.playbackParsers(config.playbackParsers))
        var response = request(SpiderIpc.BROWSE, payload, invocation)
        if (searchOnly && response is SpiderResult.Failure && response.retryWarmup &&
            kotlinx.coroutines.currentCoroutineContext()[SpiderSearchAuthority]?.configuration == configurationEpoch.get()) {
            val warmup = constructorWarmup?.let {
                SpiderRuntimeCompat.constructorSibling(site, config, listOf(it))
            }
            if (warmup != null && withContext(Dispatchers.IO) {
                    SpiderStartupTrace.recent(app) == SpiderStartupTrace.Stage.CONSTRUCT.display
                }) {
                // Only the caller's approved sibling in the same configuration
                // can initialize this JAR. This has no search or playback payload.
                val bootstrap = JSONObject(payload.toString()).put("site", SpiderIpc.site(warmup))
                val warmed = withContext(SpiderRequestBudget(2_800L)) {
                    request(SpiderIpc.BROWSE, bootstrap, sourceSession.snapshot())
                }
                RuntimeDiagnostics.record("DETAIL", "SPIDER_CONSTRUCTOR_WARMUP",
                    "OK" to if (warmed is SpiderResult.Ready) 1L else 0L)
                if (warmed is SpiderResult.Failure && warmed.authorizationEnded) return warmed
            }
            // Reacquire the current ticket under requests.withLock. No obsolete film or source proof survives.
            response = request(SpiderIpc.BROWSE, payload, sourceSession.snapshot())
            if (response is SpiderResult.Ready) RuntimeDiagnostics.record("DETAIL", "SPIDER_WARMUP_RECOVERED")
        }
        return when (response) {
            is SpiderResult.Failure -> response
            is SpiderResult.Ready -> {
                try {
                    val array = response.value.getJSONArray("films")
                    SpiderResult.Ready((0 until array.length()).map { SpiderIpc.readFilm(array.getJSONObject(it)) })
                } catch (error: Exception) {
                    SpiderResult.Failure("Spider 影片数据无效：" + SpiderFailureDetails.message(error))
                }
            }
        }
    }

    /** Search ONLY the previously user-applied active Spider site. */
    suspend fun search(site: TvBoxSite, query: String): SpiderResult<List<Film>> {
        kernelPages?.let { return it.search(site, query) }
        val invocation = sourceSession.snapshot()
        val keyword = query.trim().take(120)
        if (keyword.length < 2) return SpiderResult.Failure("搜索片名太短")
        val payload = JSONObject().put("site", SpiderIpc.site(site)).put("query", keyword)
        val deaths = workerDeaths.get()
        return when (val response = request(SpiderIpc.SEARCH, payload, invocation)) {
            is SpiderResult.Failure -> if (!response.authorizationEnded && workerDeaths.get() != deaths)
                response.copy(workerLost = true) else response
            is SpiderResult.Ready -> try {
                if (response.value.optString("queryIdentity") != SourceHealthIndex.digest(keyword))
                    return SpiderResult.Failure("SEARCH_QUERY_IDENTITY_MISMATCH：站点搜索查询身份已变化")
                val array = response.value.getJSONArray("films")
                DiscoveryProtocolTrace.record(site.key,if(response.value.optBoolean("quick")) "SPIDER_SEARCH_QUICK" else "SPIDER_SEARCH_FALSE",
                    response.value.optInt("rawCount",array.length()),array.length(),keyword)
                SpiderResult.Ready((0 until minOf(60, array.length())).map {
                    SpiderIpc.readFilm(array.getJSONObject(it))
                })
            } catch (_: Exception) {
                SpiderResult.Failure("Spider 搜索结果无效")
            }
        }
    }

    suspend fun details(film: Film): SpiderResult<Film> {
        kernelPages?.let { return it.details(film) }
        val invocation = sourceSession.snapshot()
        if (!ownsFilm(film, invocation)) return SpiderResult.Failure("Spider 影片来源已失效，请重新查找片源")
        val deaths = workerDeaths.get()
        return when (val response = request(SpiderIpc.DETAILS,
            JSONObject().put("film", SpiderIpc.film(film)), invocation)) {
            is SpiderResult.Failure -> if (!response.authorizationEnded && workerDeaths.get() != deaths)
                response.copy(workerLost = true) else response
            is SpiderResult.Ready -> try {
                val detail = SpiderIpc.readFilm(response.value.getJSONObject("film"))
                HerrinPlaybackDiagnosticJournal.record("SPIDER", "DETAILS_RETURNED", "COUNT=${detail.playbackEpisodes.size.coerceAtMost(99999)}")
                HerrinPlaybackDiagnosticJournal.record("SPIDER", "DETAIL_LINES_RETURNED", "COUNT=${detail.playbackEpisodes.firstOrNull()?.lines?.size?.coerceAtMost(99999) ?: 0}")
                SpiderResult.Ready(detail)
            } catch (error: Exception) {
                SpiderResult.Failure("Spider 详情无效：" + SpiderFailureDetails.message(error))
            }
        }
    }

    suspend fun play(film: Film, episode: Int, line: String, allowHttp: Boolean,
                     foregroundPlayback: Boolean = false): PlaybackResult {
        kernelPages?.let { return it.media(film, episode, line) }
        val lease = playbackLease.incrementAndGet()
        val startExplicitBrowse = explicitBrowseEpoch.get()
        val invocation = sourceSession.snapshot()
        if (!ownsFilm(film, invocation)) {
            HerrinPlaybackDiagnosticJournal.record("SPIDER","PLAY_SOURCE_PROOF_EXPIRED")
            return PlaybackResult.Unavailable("Spider 影片或选集来源已失效，请重新查找片源", expiredBeforePlay = true)
        }
        val payload = JSONObject().put("film", SpiderIpc.film(film))
            .put("episode", episode).put("line", line).put("allowHttp", allowHttp)
            .put("foregroundPlayback", foregroundPlayback &&
                kotlinx.coroutines.currentCoroutineContext()[SpiderRequestBudget] == null)
        return when (val response = request(SpiderIpc.PLAY, payload, invocation)) {
            is SpiderResult.Failure -> {
                HerrinPlaybackDiagnosticJournal.record("SPIDER", when {
                    response.authorizationEnded -> "PLAY_AUTH_ENDED"
                    response.expiredBeforePlay -> "PLAY_SOURCE_EXPIRED_IN_QUEUE"
                    !sourceSession.isCurrent(invocation) -> "PLAY_SESSION_CHANGED"
                    else -> "PLAY_RESOLVE_FAILED"
                })
                PlaybackResult.Unavailable(response.message,expiredBeforePlay = response.expiredBeforePlay)
            }
            is SpiderResult.Ready -> try {
                val ready = SpiderIpc.readPlayback(response.value, allowHttp)
                val authorizedSiteKey = film.spiderOrigin?.site?.takeIf { it.isNotBlank() } ?: runCatching {
                    lastBrowse?.let { SpiderIpc.readSite(JSONObject(it).getJSONObject("site")).key }
                }.getOrNull().orEmpty()
                val verifiedInvocation = if (sourceSession.isCurrent(invocation)) invocation
                else if (explicitBrowseEpoch.get() == startExplicitBrowse) {
                    sourceSession.snapshot().takeIf { ownsFilm(film, it) } ?: invocation
                } else invocation
                if (ready is PlaybackResult.Ready) {
                    if (playbackLease.get() == lease &&
                        sessionStillOwns(verifiedInvocation, film, startExplicitBrowse)) playingLease = lease
                    HerrinPlaybackDiagnosticJournal.record("SPIDER", "PLAYER_CONTENT_RETURNED")
                    val headers = ready.media.headers.keys
                    HerrinPlaybackDiagnosticJournal.record("SOURCE",
                        if (NativeFongMiRoute.isNativeProxy(ready.media.uri)) "FINAL_PROXY_MEDIA" else "FINAL_REMOTE_MEDIA",
                        "URL_COUNT=${1 + ready.media.alternateUris.size} " +
                            "UA=${if (headers.any { it.equals("User-Agent", true) }) 1 else 0} " +
                            "REFERER=${if (headers.any { it.equals("Referer", true) }) 1 else 0} " +
                            "CREDENTIAL=${if (headers.any { it.equals("Cookie", true) || it.equals("Authorization", true) }) 1 else 0}")
                }
                if (ready is PlaybackResult.Ready &&
                    NativeFongMiRoute.isNativeProxy(ready.media.uri)) {
                    val health = probePlayback(ready.media.uri, authorizedSiteKey, verifiedInvocation, film, startExplicitBrowse)
                        ?: return PlaybackResult.Unavailable("Spider 会话已结束或变化，已取消健康检查结果")
                    if (health == NativeFongMiRoute.Health.READY) ready
                    else PlaybackResult.Unavailable("本机 Spider 代理健康检查失败（PROXY_${health.name}）")
                } else ready
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Exception) {
                PlaybackResult.Unavailable("Spider 播放信息无效：" + SpiderFailureDetails.message(error))
            }
        }
    }

    private fun sessionStillOwns(invocation: Long, film: Film, startExplicitBrowse: Long): Boolean =
        sourceSession.isCurrent(invocation) ||
            (explicitBrowseEpoch.get() == startExplicitBrowse && ownsFilm(film, sourceSession.snapshot()))

    private suspend fun probePlayback(
        uri: String,
        site: String,
        invocation: Long,
        film: Film,
        startExplicitBrowse: Long
    ): NativeFongMiRoute.Health? {
        val transport = generation
        if (!sessionStillOwns(invocation, film, startExplicitBrowse)) return null
        HerrinPlaybackDiagnosticJournal.record("PROXY", "HEALTH_STARTED")
        // Binder resumes on the caller's dispatcher. Compose calls from Main;
        // localhost HTTP is still network I/O and must never run there.
        val health = withContext(Dispatchers.IO) { NativeFongMiRoute.probe(uri, site) }
        if (!sessionStillOwns(invocation, film, startExplicitBrowse) || generation != transport) return null
        HerrinPlaybackDiagnosticJournal.record("PROXY", "HEALTH_${health.name}")
        return health
    }

    fun isApprovedSourceFilm(film: Film): Boolean = kernelPages?.owns(film) ?: ownsFilm(film, sourceSession.snapshot())

    private fun ownsFilm(film: Film, invocation: Long): Boolean = runCatching {
        val secret = sourceSession.filmSecret(invocation) ?: return false
        val originSite = film.spiderOrigin?.site
        val liveWorker = remote?.binder?.isBinderAlive == true && hydratedGeneration == generation
        val warmDescriptor = if (liveWorker && originSite != null) {
            synchronized(warmDescriptors) { warmDescriptors[originSite] }
        } else null
        val descriptor = (warmDescriptor ?: lastBrowse) ?: return false
        val source = JSONObject(descriptor)
        val site = SpiderIpc.readSite(source.getJSONObject("site"))
        val jar = site.jar ?: source.optString("defaultJar")
        SpiderFilmAuthority(site.key, SpiderRuntimeCompat.sessionKey(jar, site), secret).accepts(film)
    }.getOrDefault(false)

    /**
     * Close before a subsequent play can reuse the bound service. Android may
     * rebind a service before onDestroy, so unbind alone is not a close barrier.
     * This job is owned by the bridge, not the outgoing media composition.
     */
    private val playbackLease = java.util.concurrent.atomic.AtomicLong()

    fun releasePlayback(expectedKernelSession: String? = null) {
        kernelPages?.let { it.releasePlayback(expectedKernelSession); return }
        val selectedLease = playbackLease.get()
        playingLease = -1L
        val selectedSource = lastBrowse
        val selectedGeneration = generation
        cleanupJob?.cancel()
        cleanupJob = cleanupScope.launch(start = CoroutineStart.UNDISPATCHED) {
            requests.withLock {
                if (playbackLease.get() != selectedLease || generation != selectedGeneration || lastBrowse != selectedSource) return@withLock
                if (remote == null) return@withLock
                withTimeoutOrNull(6_000L) {
                    sendRequest(SpiderIpc.RELEASE_PLAYBACK, JSONObject())
                }
            }
        }
    }

    internal suspend fun awaitPlaybackReleaseForInstrumentation() { cleanupJob?.join() }

    internal suspend fun probeRemoteActivityForInstrumentation(): SpiderResult<JSONObject> =
        requests.withLock { sendRequest(SpiderIpc.ACTIVITY_SELF_TEST, JSONObject()) }

    internal suspend fun probeRemoteProxyForInstrumentation(): SpiderResult<String> =
        requests.withLock {
            when (val result = sendRequest(SpiderIpc.PROXY_SELF_TEST, JSONObject())) {
                is SpiderResult.Failure -> result
                is SpiderResult.Ready -> SpiderResult.Ready(result.value.optString("uri"))
            }
        }

    private fun flushPendingCloseOnMain() {
        if (!closeRequested.compareAndSet(true, false)) return
        if (closed) return
        closed = true
        cleanupJob?.cancel()
        cleanupJob = null
        retirementDeathRecipient?.let { recipient ->
            runCatching { retiringBinder?.unlinkToDeath(recipient, 0) }
        }
        retirementDeathRecipient = null
        invalidate("Spider 会话已结束", revokeSession = false)
        closed = false // A later "应用影视源" starts a new bound session.
    }

    fun close() {
        kernelPages?.let { configurationEpoch.incrementAndGet(); explicitBrowseEpoch.incrementAndGet(); it.close(); return }
        configurationEpoch.incrementAndGet()
        explicitBrowseEpoch.incrementAndGet()
        // Revoke immediately, even when main-thread cleanup is still queued.
        synchronized(warmDescriptors) { warmDescriptors.clear() }
        sourceSession.revoke()
        closeRequested.set(true)
        if (Looper.myLooper() == Looper.getMainLooper()) flushPendingCloseOnMain()
        else Handler(Looper.getMainLooper()).post { flushPendingCloseOnMain() }
    }
}
