package tv.herrin.app

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.withContext
import kotlin.coroutines.coroutineContext

/** Configuration-scoped catalog results. Media resolution is always rebound to the current node. */
internal class HerrinSourceDiscovery(private val cache: HerrinDiscoveryCache? = null) {
    enum class Outcome { SEARCHING, FOUND, EMPTY, FAILED, TIMEOUT }
    data class Detail(val film: Film, val personal: Map<String, PlaybackMedia> = emptyMap())
    class Node(
        val id: String, val name: String, val type: HerrinSourceType,
        val search: suspend () -> List<HerrinSourceMovie>,
        val details: suspend (HerrinSourceMovie) -> Detail?,
        val site: TvBoxSite? = null,
        val config: TvBoxConfig.Single? = null,
        val timeoutMs: Long = 12_000L,
        val identity: HerrinFilmIdentity? = null,
        /** Personal adapter already returns the entire matched file playlist. */
        val bundledPersonalLayout: Boolean = false,
        val cacheFingerprint: String = SourceHealthIndex.digest(id),
        /** A live Spider proof can expire between the primary and secondary layouts. */
        val ownsOffer: ((HerrinSourceMovie) -> Boolean)? = null
    )
    data class EpisodeLayout(val number: Int, val title: String, val lines: List<Pair<String,String>>,
        val lineEpisodeTitles: Map<String, String> = emptyMap())
    data class Hit(val key: String, val node: Node, val movie: HerrinSourceMovie,
        val episodes: List<EpisodeLayout> = emptyList(),
        val relevance: SourceRelevance = SourceRelevance.CONFIRMED,
        val reference: String = providerReference(movie.film),
        val restored: Boolean = false,
        val previousLayout: Boolean = false,
        val titleSeason: Int? = SeasonEpisodes.extractTitleSeason(movie.film.title),
        val yearHint: Int? = movie.film.year.toIntOrNull()) {
        fun previewEpisodes(): List<PlaybackEpisode> = episodes.map { episode ->
            PlaybackEpisode(episode.number, episode.title, episode.lines.map { (id, title) ->
                PlaybackLine(id, title, "", episodeTitle = episode.lineEpisodeTitles[id])
            })
        }

        fun stillOwns(episodeNumber: Int, lineId: String, current: Film): Boolean {
            val saved = episodes.firstOrNull { it.number == episodeNumber } ?: return false
            val fresh = current.playbackEpisodes.firstOrNull { it.number == episodeNumber } ?: return false
            val lineTitle = saved.lines.firstOrNull { it.first == lineId }?.second ?: return false
            val currentLine = fresh.lines.firstOrNull { it.id == lineId && it.uri.isNotBlank() } ?: return false
            if (!restored && !previousLayout) return true
            val freshLineTitle = if (restored) HerrinDiscoveryCache.lineLabel(currentLine.title) else currentLine.title
            if (lineTitle != freshLineTitle && lineTitle != "线路" &&
                ArtworkTitle.normalize(lineTitle) != ArtworkTitle.normalize(freshLineTitle)) return false
            val savedTitle = saved.lineEpisodeTitles[lineId] ?: saved.title
            val freshTitle = currentLine.episodeTitle ?: fresh.title
            val normalizedFresh = if (restored) HerrinDiscoveryCache.episodeLabel(freshTitle, episodeNumber) else freshTitle
            if (savedTitle == normalizedFresh) return true
            val savedCoord = SeasonEpisodes.explicitEpisode(savedTitle)
            val freshCoord = SeasonEpisodes.explicitEpisode(freshTitle)
            if (savedCoord != null && freshCoord != null) return savedCoord == freshCoord
            val savedNum = SeasonEpisodes.explicitNumber(savedTitle)
            val freshNum = SeasonEpisodes.explicitNumber(freshTitle)
            if (savedNum != null && freshNum != null) return savedNum == freshNum
            return ArtworkTitle.normalize(savedTitle) == ArtworkTitle.normalize(normalizedFresh)
        }
        suspend fun loadDetails(catalog: RestoredCatalog? = null): Detail? {
            if (!restored && (catalog == null || node.ownsOffer?.invoke(movie) != false))
                return node.details(movie)
            val current = (catalog?.read(node) ?: node.search()).firstOrNull {
                providerReference(it.film) == reference && node.identity?.let { identity ->
                    HerrinSourceRelevance.classify(identity, it) == SourceRelevance.CONFIRMED
                } != false
            } ?: return null
            return node.details(current)
        }
    }
    /** One ordered prefetch coroutine per node, scoped to this pass. A cached
     * layout has no source proof. Reacquire the catalog once, then verify
     * each reference and identity separately. User clicks always use a new
     * lookup and each details call still checks the live configuration. */
    internal class RestoredCatalog(private val owner: Node) {
        private var offers: List<HerrinSourceMovie>? = null
        private var failed: SourceCandidateFailure? = null
        suspend fun read(node: Node): List<HerrinSourceMovie> {
            require(node === owner)
            failed?.let { throw it }
            offers?.let { cached ->
                // Each Spider catalog came from a single signed search. If the
                // worker has since changed, rebind once for this generation.
                // The detail callback still checks each selected film itself.
                if (cached.isEmpty() || node.ownsOffer?.invoke(cached.first()) != false) return cached
                offers = null
            }
            return try {
                node.search().also { offers = it }
            } catch (error: SourceCandidateFailure) {
                failed = error
                throw error
            }
        }
    }
    data class Route(val nodeId: String, val hitKey: String, val lineId: String)
    data class Snapshot(val revision: String, val nodes: Int,
        val outcomes: Map<String, Outcome> = emptyMap(), val hits: List<Hit> = emptyList(),
        val expanding: Boolean = false, val warehouseFailures: Int = 0,
        val routes: List<Route> = emptyList(),
        val detailed: Set<String> = emptySet(), val failedDetails: Set<String> = emptySet(),
        val selection: HerrinDiscoveryCache.Selection? = null) {
        val readyRoutes: List<Route> by lazy(LazyThreadSafetyMode.PUBLICATION) {
            val ids = hits.associate { hit -> hit.key to hit.episodes.flatMap { it.lines }.map { it.first }.toSet() }
            routes.filter { it.lineId in ids[it.hitKey].orEmpty() }
        }
        val readyHits: List<Hit> by lazy(LazyThreadSafetyMode.PUBLICATION) {
            val ready = readyRoutes.mapTo(hashSetOf()) { it.hitKey }
            hits.filter { hit ->
                hit.relevance == SourceRelevance.CONFIRMED && hit.key in ready &&
                    (hit.key in detailed || hit.previousLayout) && (hit.key !in failedDetails || hit.previousLayout) &&
                    hit.episodes.isNotEmpty() && hit.episodes.all { it.lines.isNotEmpty() }
            }
        }
        val selectableNodeIds: Set<String> by lazy(LazyThreadSafetyMode.PUBLICATION) {
            readyHits.mapTo(linkedSetOf()) { it.node.id }
        }
        fun readyHit(key: String?): Hit? = readyHits.firstOrNull { it.key == key }
        val confirmed get() = hits.count { it.relevance == SourceRelevance.CONFIRMED }
        val possible get() = hits.count { it.relevance == SourceRelevance.POSSIBLE }
        val excluded get() = hits.count { it.relevance == SourceRelevance.OTHER }
        val checked get() = outcomes.count { it.value != Outcome.SEARCHING }
        val remaining get() = (nodes - checked).coerceAtLeast(0)
        val hasRemaining get() = remaining > 0 || expanding || hits.any {
            it.relevance == SourceRelevance.CONFIRMED && it.key !in detailed &&
                outcomes[it.node.id] == Outcome.FOUND &&
                (!it.node.bundledPersonalLayout || hits.firstOrNull { hit ->
                    hit.node.id == it.node.id && hit.relevance == SourceRelevance.CONFIRMED
                } == it)
        }
        fun text() = "已检查 $checked/$nodes · 原始搜索命中 ${outcomes.count { it.value == Outcome.FOUND }} 站 · 原始条目 ${hits.size} · 确认匹配 $confirmed · 可能相关 $possible · 排除 $excluded · " +
            "无结果 ${outcomes.count { it.value == Outcome.EMPTY }} · 失败 ${outcomes.count { it.value == Outcome.FAILED }} · " +
            "超时 ${outcomes.count { it.value == Outcome.TIMEOUT }} · 剩余 $remaining" +
            if(expanding) " · 正在读取其他已导入影视仓" else if(warehouseFailures > 0) " · $warehouseFailures 个影视仓读取失败，可继续重试" else ""
    }
    // UI selection owns the next Spider session. CMS/NAS lanes remain independent.
    private val spiderPause = MutableStateFlow(false)
    var spiderPaused: Boolean
        get() = spiderPause.value
        set(value) { spiderPause.value = value }
    private val version = java.util.concurrent.atomic.AtomicLong()
    private val runs = Mutex()
    private val mutations = Mutex()
    @Volatile private var snapshot = Snapshot("", 0)
    private var durableWork: String? = null
    // A transport loss closes this pass only. Subsequent sibling layout writes
    // must not persist this temporary failure as a provider response.
    private val interruptedDetails = mutableSetOf<String>()
    private data class CachedDetail(val revision: String, val expiresAt: Long, val value: Detail)
    private val liveDetails = linkedMapOf<String, CachedDetail>()

    /** A prefetched executable detail is a one-time handoff to selection.
     * Keep the sanitized layout for browsing, but never reuse a consumed
     * route on a later node switch or after an authorization change. */
    suspend fun recentDetail(revision: String, hit: Hit): Detail? = mutations.withLock {
        if (snapshot.revision != revision) return@withLock null
        liveDetails.remove(hit.key)?.takeIf {
            it.revision == revision && it.expiresAt >= System.nanoTime()
        }?.value
    }

    /** Retain each provider's actual episode/line layout without caching media authorization.
     * Selecting it again always reacquires details through that provider's callback. */
    suspend fun retainEpisodes(revision: String, key: String, detailed: Film, ticket: Long? = null): Snapshot? = mutations.withLock {
        if(snapshot.revision != revision || ticket != null && version.get() != ticket) return@withLock null
        val hit=snapshot.hits.firstOrNull{it.key==key} ?:return@withLock null
        val expected=hit.movie.film
        if (hit.restored) require(hit.reference == providerReference(detailed))
        else {
            require(expected.cmsVodId == detailed.cmsVodId && expected.spiderVodId == detailed.spiderVodId)
            require(expected.spiderOrigin?.site == detailed.spiderOrigin?.site &&
                expected.spiderOrigin?.runtime == detailed.spiderOrigin?.runtime)
        }
        interruptedDetails.remove(key)
        val layout=detailed.playbackEpisodes.mapNotNull { episode ->
            val lines = episode.lines.filter { it.id.isNotBlank() && it.uri.isNotBlank() }
            if (lines.isEmpty()) return@mapNotNull null
            EpisodeLayout(episode.number, episode.title, lines.map { it.id to it.title },
                lines.mapNotNull { line -> line.episodeTitle?.let { line.id to it } }.toMap())
        }
        val routes = layout.flatMap { it.lines }.map { Route(hit.node.id, key, it.first) }.distinct()
        snapshot=snapshot.copy(hits=snapshot.hits.map{if(it.key==key)it.copy(episodes=layout, previousLayout=false) else it},
            routes = (snapshot.routes + routes).distinct(), detailed = snapshot.detailed + key, failedDetails = snapshot.failedDetails - key)
        if (ticket == null) withContext(Dispatchers.IO) { saveNode(hit.node) } else saveNode(hit.node)
        snapshot
    }

    /** A failed user preparation invalidates executable detail only. The
     * verified media-free layout stays visible for explicit user retry. */
    suspend fun discardLiveDetail(revision: String, key: String) = mutations.withLock {
        if (snapshot.revision == revision) liveDetails.remove(key)
        Unit
    }

    suspend fun invalidateLayout(revision: String, key: String): Snapshot? = mutations.withLock {
        if (snapshot.revision != revision) return@withLock null
        liveDetails.remove(key)
        snapshot = snapshot.copy(hits = snapshot.hits.map { if (it.key == key) it.copy(episodes = emptyList(), previousLayout = false) else it },
            // A failed selection is terminal until its explicit node retry.
            // Lifecycle continuation must not silently prefetch it again.
            detailed = snapshot.detailed + key, failedDetails = snapshot.failedDetails + key)
        snapshot
    }

    /** Keep route ordinals as tombstones, while retrying only the explicitly requested node. */
    suspend fun resetNode(revision: String, nodeId: String): Snapshot? = mutations.withLock {
        if (snapshot.revision != revision) return@withLock null
        val keys = snapshot.hits.filter { it.node.id == nodeId }.map { it.key }.toSet()
        val work = durableWork
        if (work != null) withContext(Dispatchers.IO) { cache?.remove(work, nodeId) }
        keys.forEach(liveDetails::remove)
        snapshot = snapshot.copy(outcomes = snapshot.outcomes - nodeId,
            hits = snapshot.hits.filterNot { it.node.id == nodeId }, detailed = snapshot.detailed - keys, failedDetails = snapshot.failedDetails - keys)
        snapshot
    }

    suspend fun reset(revision: String) = withContext(Dispatchers.IO) {
        runs.withLock {
            mutations.withLock {
                if (snapshot.revision != revision) return@withLock
                durableWork?.let { cache?.clear(it) }
                liveDetails.clear()
                snapshot = Snapshot("", 0)
            }
        }
    }

    suspend fun select(revision: String, hitKey: String, line: String, episode: Int) =
        withContext(Dispatchers.IO) {
            mutations.withLock {
                val work = durableWork ?: return@withLock
                if (snapshot.revision != revision || snapshot.hits.none { hit ->
                    hit.key == hitKey && hit.episodes.any { ep -> ep.number == episode && ep.lines.any { it.first == line } }
                }) return@withLock
                cache?.saveSelection(work, HerrinDiscoveryCache.Selection(hitKey, line, episode))
            }
        }

    private fun applyCache(nodes: List<Node>, entries: Map<String, Pair<String, HerrinDiscoveryCache.Entry>>) {
        val store = cache ?: return
        for (node in nodes) {
            val identity = node.identity ?: continue
            val entry = entries[HerrinDiscoveryCache.stableNode(node)]?.takeIf { it.first == node.cacheFingerprint }?.second
                ?: continue
            val fresh = store.fresh(entry)
            val saved = entry.hits.map { hit ->
                val film = Film("restored-" + hit.ref, identity.names.firstOrNull().orEmpty(), "",
                    if (identity.mediaType == "movie") "电影" else "剧集",
                    (hit.yearHint ?: identity.year)?.toString().orEmpty(), "", R.drawable.photofilm_orbit)
                Hit(node.id + ":" + hit.ref, node, HerrinSourceMovie(node.id, node.type, film,
                    identity.mediaType, season = identity.season, episode = identity.episode), hit.layout,
                    reference = hit.ref, restored = true, previousLayout = hit.layout.isNotEmpty(),
                    titleSeason = hit.seasonHint, yearHint = hit.yearHint)
            }
            val complete = saved.zip(entry.hits).filter { (_, hit) -> hit.done && (!hit.failed || fresh) }.map { it.first.key }
            val failed = saved.zip(entry.hits).filter { (_, hit) -> hit.failed && hit.layout.isEmpty() && fresh }.map { it.first.key }
            snapshot = snapshot.copy(
                outcomes = if (fresh || entry.outcome == Outcome.SEARCHING)
                    snapshot.outcomes + (node.id to entry.outcome) else snapshot.outcomes - node.id,
                hits = snapshot.hits + saved,
                routes = snapshot.routes + saved.flatMap { hit -> routesFor(hit) },
                detailed = snapshot.detailed + complete,
                failedDetails = snapshot.failedDetails + failed)
        }
    }

    private fun saveNode(node: Node) {
        val work = durableWork ?: return
        val outcome = snapshot.outcomes[node.id] ?: return
        val state = snapshot
        val hits = state.hits.filter { it.node.id == node.id }
        if (interruptedDetails.isEmpty()) cache?.save(work,node,outcome,hits,state.detailed,state.failedDetails)
        else cache?.save(work,node,outcome,hits,state.detailed - interruptedDetails,state.failedDetails - interruptedDetails)
    }

    /** Cancelled nodes stay pending; only terminal nodes are skipped by a continuation. */
    suspend fun search(revision: String, nodes: List<Node>, preferred: String?,
        spiderLock: Mutex, diagnose: (SourceSearchEvent) -> Unit = {},
        expand: (suspend (suspend (List<Node>) -> Unit) -> Int)? = null,
        work: String? = null, spiderConcurrency: Int = 1, publish: suspend (Snapshot) -> Unit) {
        val ticket = version.incrementAndGet()
        val startedAt = System.nanoTime()
        runs.withLock {
        if (version.get() != ticket) return@withLock
        val unique = nodes.distinctBy { it.id }
        val known = unique.associateBy { it.id }.toMutableMap()
        val cached = work?.let { cache?.nodes(it) }.orEmpty()
        mutations.withLock {
        durableWork = work
        interruptedDetails.clear()
        if (work != null && cache != null) {
            snapshot = Snapshot(revision, unique.size, selection = cache.selection(work))
            applyCache(unique, cached)
        } else if (snapshot.revision != revision) snapshot = Snapshot(revision, unique.size)
        else snapshot = snapshot.copy(nodes = unique.size,
            outcomes = snapshot.outcomes.filter { it.key in known && it.value != Outcome.SEARCHING },
            hits = snapshot.hits.filter { it.node.id in known }.map { it.copy(node = known.getValue(it.node.id)) },
            routes = snapshot.routes.filter { it.nodeId in known },
            detailed = snapshot.detailed.intersect(snapshot.hits.filter { it.node.id in known }.map { it.key }.toSet()))
        snapshot = snapshot.copy(expanding = expand != null, warehouseFailures = 0)
        }
        var firstReady = false
        suspend fun deliver() {
            if (!firstReady && snapshot.selectableNodeIds.isNotEmpty()) {
                firstReady = true
                HerrinPlaybackDiagnosticJournal.record("LOOKUP", "DISCOVERY_FIRST_PLAYABLE_LAYOUT",
                    "MS=${(System.nanoTime() - startedAt) / 1_000_000}")
                val cachedLayout = snapshot.hits.any { it.restored && it.node.id in snapshot.selectableNodeIds }
                HerrinPlaybackDiagnosticJournal.record("LOOKUP",
                    if (cachedLayout) "DISCOVERY_CACHE_LAYOUT_READY" else "DISCOVERY_LIVE_LAYOUT_READY",
                    "MS=${(System.nanoTime() - startedAt) / 1_000_000}")
            }
            publish(snapshot)
        }
        deliver()
        val cmsSlots = Semaphore(6)
        val detailSlots = Semaphore(4)
        val spiderSlots = Semaphore(spiderConcurrency.coerceIn(1, 4))
        val pendingSpiderPrimary = MutableStateFlow(unique.count { it.type == HerrinSourceType.TVBOX_SPIDER })
        val attempted = java.util.concurrent.atomic.AtomicInteger()
        val cacheReused = java.util.concurrent.atomic.AtomicInteger()
        suspend fun spiderOperation(block: suspend () -> Unit) {
            while (true) {
                spiderPause.first { !it }
                val executed = if (spiderConcurrency <= 1) {
                    spiderLock.withLock {
                        if (spiderPaused) false else try {
                            withContext(SpiderDiscoveryTurn { spiderPaused }) { block() }
                            true
                        } catch (_: SpiderDiscoveryTurn.Yield) {
                            RuntimeDiagnostics.record("DETAIL", "NODE_BACKGROUND_YIELDED")
                            false
                        }
                    }
                } else {
                    // Verify playback does not currently hold spiderLock, then run up to
                    // spiderConcurrency independent Spider sites concurrently.
                    spiderLock.withLock { }
                    if (spiderPaused) false else spiderSlots.withPermit {
                        if (spiderPaused) false else try {
                            withContext(SpiderDiscoveryTurn { spiderPaused }) { block() }
                            true
                        } catch (_: SpiderDiscoveryTurn.Yield) {
                            RuntimeDiagnostics.record("DETAIL", "NODE_BACKGROUND_YIELDED")
                            false
                        }
                    }
                }
                if (executed) return
            }
        }
        coroutineScope {
            val owner = this
            val queued = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
            suspend fun load(node: Node, hit: Hit, catalog: RestoredCatalog? = null) {
                val started = System.nanoTime()
                try {
                    val detail = withTimeoutOrNull(node.timeoutMs) {
                        if (node.type == HerrinSourceType.TVBOX_SPIDER)
                            withContext(SpiderRequestBudget(node.timeoutMs)) { hit.loadDetails(catalog) }
                        else hit.loadDetails(catalog)
                    }
                    coroutineContext.ensureActive()
                    if (detail != null) {
                        retainEpisodes(revision, hit.key, detail.film, ticket)?.let {
                            mutations.withLock {
                                if (snapshot.revision == revision && version.get() == ticket) {
                                    if (node.type != HerrinSourceType.NAS && detail.film.playbackEpisodes.isNotEmpty()) {
                                        if (liveDetails.size >= 16) liveDetails.remove(liveDetails.keys.first())
                                        liveDetails[hit.key] = CachedDetail(revision, System.nanoTime() + 180_000_000_000L, detail)
                                    }
                                    deliver()
                                }
                            }
                            HerrinPlaybackDiagnosticJournal.record("LOOKUP", "DISCOVERY_LAYOUT_READY",
                                "MS=${(System.nanoTime() - started) / 1_000_000}")
                        }
                    } else mutations.withLock {
                        RuntimeDiagnostics.record("DETAIL", "NODE_LAYOUT_TIMEOUT",
                            "MS" to (System.nanoTime() - started) / 1_000_000, identity = node.id)
                        if (snapshot.revision == revision && version.get() == ticket) {
                            snapshot = snapshot.copy(detailed = snapshot.detailed + hit.key,
                                failedDetails = snapshot.failedDetails + hit.key)
                            saveNode(node)
                            deliver()
                        }
                    }
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (failure: Exception) {
                    val reason = failure as? SourceCandidateFailure
                    RuntimeDiagnostics.record("DETAIL", "NODE_LAYOUT_FAILED",
                        "MS" to (System.nanoTime() - started) / 1_000_000,
                        "WORKER_LOST" to if (reason?.workerLost == true) 1L else 0L,
                        identity = node.id, error = failure,
                        evidence = reason?.let { org.json.JSONObject().put("stage", it.stage.name).put("code", it.outcome.name) })
                    // Failure is terminal for this pass, but not a complete
                    // node layout. Keep it hidden until explicit node retry.
                    mutations.withLock {
                        if (snapshot.revision == revision && version.get() == ticket) {
                            snapshot = snapshot.copy(detailed = snapshot.detailed + hit.key, failedDetails = snapshot.failedDetails + hit.key)
                            if (failure is SourceCandidateFailure && failure.workerLost) interruptedDetails.add(hit.key)
                            saveNode(node)
                            deliver()
                        }
                    }
                }
            }
            fun prefetch(node: Node) {
                val matches = snapshot.hits.filter { it.node.id == node.id && it.relevance == SourceRelevance.CONFIRMED }
                val candidates = if (node.bundledPersonalLayout) matches.take(1) else matches
                owner.launch {
                    // One coroutine preserves this node's candidate order.
                    // For Spider sites, wait until all primary site searches (and their #1 hit)
                    // have been swept before loading extra secondary hit details so one chatty
                    // site never starves unsearched nodes.
                    val catalog = if (node.ownsOffer != null || candidates.any { it.restored })
                        RestoredCatalog(node) else null
                    var firstPending = true
                    for (hit in candidates) {
                        if (hit.key in snapshot.detailed || !queued.add(hit.key)) continue
                        if (node.type == HerrinSourceType.TVBOX_SPIDER) {
                            val hasReadyForNode = snapshot.hits.any {
                                it.node.id == node.id && it.key in snapshot.detailed && it.key !in snapshot.failedDetails
                            }
                            if (!firstPending || hasReadyForNode) {
                                pendingSpiderPrimary.first { it <= 0 }
                            }
                            firstPending = false
                            spiderOperation { load(node, hit, catalog) }
                        } else {
                            detailSlots.withPermit { load(node, hit, catalog) }
                        }
                    }
                }
            }
            suspend fun run(node: Node) {
                val isSpider = node.type == HerrinSourceType.TVBOX_SPIDER
                try {
                val queuedAt = System.nanoTime()
                val cachedOutcome = snapshot.outcomes[node.id]
                if (cachedOutcome != null && cachedOutcome != Outcome.SEARCHING) {
                    cacheReused.incrementAndGet()
                    RuntimeDiagnostics.record("DETAIL", "NODE_REUSED_" + cachedOutcome.name, identity = node.id)
                    if (cachedOutcome == Outcome.FOUND) prefetch(node)
                    return
                }
                suspend fun update(outcome: Outcome, offers: List<HerrinSourceMovie> = emptyList(), workerLost: Boolean = false) {
                    mutations.withLock {
                        coroutineContext.ensureActive()
                        if (version.get() != ticket || snapshot.revision != revision) return@withLock
                        val previous = snapshot.hits.filter { it.node.id == node.id }
                        val hits = offers.map { movie ->
                            val key = node.id + ":" + providerReference(movie.film)
                            val layout = previous.firstOrNull { it.key == key }?.episodes.orEmpty()
                            Hit(key, node, movie, episodes = layout, previousLayout = layout.isNotEmpty(),
                                relevance = node.identity?.let { HerrinSourceRelevance.classify(it, movie) } ?: SourceRelevance.CONFIRMED)
                        }
                        val replaced = outcome == Outcome.FOUND || outcome == Outcome.EMPTY
                        val previousKeys = if (replaced) previous.map { it.key }.toSet() else emptySet()
                        val refreshedHits = if (!replaced) snapshot.hits else {
                            val position = snapshot.hits.indexOfFirst { it.node.id == node.id }
                            val retained = snapshot.hits.filterNot { it.node.id == node.id }
                            val index = if (position < 0) retained.size else position
                            (retained.take(index) + hits + retained.drop(index)).distinctBy { it.key }
                        }
                        snapshot = snapshot.copy(outcomes = snapshot.outcomes + (node.id to outcome),
                            hits = refreshedHits,
                            detailed = snapshot.detailed - previousKeys, failedDetails = snapshot.failedDetails - previousKeys,
                            routes = (snapshot.routes + hits.flatMap(::routesFor)).distinct())
                        // The initial plan already exposes pending work. Do not
                        // hold the mutation lock and a network slot for a Main
                        // roundtrip before each request has even started.
                        // Results/ready layouts/failures still publish immediately.
                        // Persist in-flight nodes as well: a cancelled pass must
                        // restore the pending node without losing completed layouts.
                        // This does not reintroduce a Main-thread publication barrier.
                        // In-flight was already persisted as SEARCHING. Keep it
                        // eligible on the next visit if the worker died, without
                        // losing an earlier verified layout or changing normal TTLs.
                        if (!workerLost) saveNode(node)
                        if (outcome != Outcome.SEARCHING) deliver()
                    }
                }
                suspend fun execute() {
                    attempted.incrementAndGet()
                    RuntimeDiagnostics.record("DETAIL", "NODE_REQUEST_STARTED",
                        "QUEUE_MS" to (System.nanoTime() - queuedAt) / 1_000_000, identity = node.id)
                    update(Outcome.SEARCHING)
                    val started = System.nanoTime()
                    var failureStage = SourceSearchStage.SEARCH
                    var failureCode: SourceSearchOutcome? = null
                    try {
                        val result = withTimeoutOrNull(node.timeoutMs) { node.search() }
                        update(if (result == null) Outcome.TIMEOUT else if (result.isEmpty()) Outcome.EMPTY else Outcome.FOUND,
                            result.orEmpty())
                    } catch (cancelled: CancellationException) { throw cancelled }
                    catch (failure: SourceCandidateFailure) {
                        failureStage = failure.stage; failureCode = failure.outcome
                        update(if (failure.outcome == SourceSearchOutcome.TIMEOUT) Outcome.TIMEOUT else Outcome.FAILED,
                            workerLost = failure.workerLost)
                    } catch (failure: SourceHttpFailure) {
                        failureCode = SourceHealthIndex.httpOutcome(failure.code); update(Outcome.FAILED)
                    } catch (_: Exception) { update(Outcome.FAILED) }
                    diagnose(SourceSearchEvent(node.id, failureStage,
                        failureCode ?: when(snapshot.outcomes[node.id]) {
                            Outcome.FOUND -> SourceSearchOutcome.VERIFIED // SEARCH stage only; never media verification.
                            Outcome.EMPTY -> SourceSearchOutcome.NO_MATCH
                            Outcome.TIMEOUT -> SourceSearchOutcome.TIMEOUT
                            else -> SourceSearchOutcome.ERROR
                        }, (System.nanoTime() - started) / 1_000_000, completed = snapshot.checked, total = snapshot.nodes, nodeComplete = true))
                }
                if (node.type == HerrinSourceType.TVBOX_SPIDER) spiderOperation {
                    if (snapshot.outcomes[node.id] != Outcome.FOUND) execute()
                    // Reuse this still-authorized session for the first matching
                    // layout before queued searches can replace it. Never resolve media.
                    if (!spiderPaused && snapshot.outcomes[node.id] == Outcome.FOUND) snapshot.hits.firstOrNull { it.node.id == node.id &&
                        it.relevance == SourceRelevance.CONFIRMED && it.key !in snapshot.detailed }?.let { hit ->
                        if (queued.add(hit.key)) try { load(node, hit) }
                        finally { if (hit.key !in snapshot.detailed) queued.remove(hit.key) }
                    }
                } else cmsSlots.withPermit { execute() }
                if (snapshot.outcomes[node.id] == Outcome.FOUND) prefetch(node)
                } finally {
                    if (isSpider) {
                        var prev: Int
                        do {
                            prev = pendingSpiderPrimary.value
                        } while (!pendingSpiderPrimary.compareAndSet(prev, (prev - 1).coerceAtLeast(0)))
                    }
                }
            }
            val personal = unique.filter { it.type == HerrinSourceType.NAS }
            // Start priority requests first, without making every other node
            // wait for a slow preferred provider's entire timeout budget.
            personal.forEach { node -> launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) { run(node) } }
            unique.firstOrNull { it.id == preferred && it !in personal }?.let { node ->
                launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) { run(node) }
            }
            unique.filter { it !in personal && it.id != preferred }.forEach { node ->
                // Claim the bounded slots in ranked order, independent of IO scheduling.
                launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) { run(node) }
            }
            if (expand != null) launch {
                val failures = expand { additions ->
                    val fresh = mutations.withLock {
                        if (version.get() != ticket || snapshot.revision != revision) return@withLock emptyList<Node>()
                        val added = additions.distinctBy { it.id }.filter { it.id !in known }
                        added.forEach { known[it.id] = it }
                        snapshot = snapshot.copy(nodes = known.size)
                        applyCache(added, cached)
                        deliver()
                        added
                    }
                    val addedSpiders = fresh.count { it.type == HerrinSourceType.TVBOX_SPIDER }
                    if (addedSpiders > 0) {
                        var prev: Int
                        do {
                            prev = pendingSpiderPrimary.value
                        } while (!pendingSpiderPrimary.compareAndSet(prev, prev + addedSpiders))
                    }
                    fresh.forEach { node -> launch { run(node) } }
                }
                mutations.withLock {
                    if (version.get() != ticket || snapshot.revision != revision) return@withLock
                    snapshot = snapshot.copy(expanding = false, warehouseFailures = failures)
                    deliver()
                }
            }
        }
        val finalSnapshot = snapshot
        if (version.get() != ticket || finalSnapshot.revision != revision) return@withLock
        val readyByNode = finalSnapshot.readyHits.groupingBy { it.node.id }.eachCount()
        val hitsByNode = finalSnapshot.hits.groupBy { it.node.id }
        for (node in known.values) {
            val hits = hitsByNode[node.id].orEmpty()
            RuntimeDiagnostics.record("DETAIL", "NODE_COMPLETED_" + (finalSnapshot.outcomes[node.id]?.name ?: "PENDING"),
                "RAW" to hits.size.toLong(), "READY" to (readyByNode[node.id] ?: 0).toLong(),
                "CONFIRMED" to hits.count { it.relevance == SourceRelevance.CONFIRMED }.toLong(),
                "POSSIBLE" to hits.count { it.relevance == SourceRelevance.POSSIBLE }.toLong(),
                "OTHER" to hits.count { it.relevance == SourceRelevance.OTHER }.toLong(),
                "LAYOUT_FAILURES" to hits.count { it.key in finalSnapshot.failedDetails }.toLong(), identity = node.id)
        }
        RuntimeDiagnostics.record("DETAIL", "LOOKUP_COVERAGE", "PLANNED" to known.size.toLong(),
            "CHECKED" to finalSnapshot.checked.toLong(), "PLAYABLE" to readyByNode.size.toLong(),
            "EXECUTED" to attempted.get().toLong(), "CACHE_REUSED" to cacheReused.get().toLong(),
            "FOUND" to finalSnapshot.outcomes.count { it.value == Outcome.FOUND }.toLong(),
            "FAILED" to finalSnapshot.outcomes.count { it.value == Outcome.FAILED }.toLong(),
            "TIMEOUT" to finalSnapshot.outcomes.count { it.value == Outcome.TIMEOUT }.toLong(),
            "WAREHOUSE_FAILURES" to finalSnapshot.warehouseFailures.toLong())
        if (work != null && snapshot.warehouseFailures == 0 && version.get() == ticket) cache?.retainNodes(work, known.values)
        HerrinPlaybackDiagnosticJournal.record("LOOKUP", "DISCOVERY_ALL_NODES_FINISHED",
            "MS=${(System.nanoTime() - startedAt) / 1_000_000}")
        }
    }

    private fun routesFor(hit: Hit) = hit.episodes.flatMap { it.lines }
        .map { Route(hit.node.id, hit.key, it.first) }.distinct()

    companion object {
        internal fun providerReference(film: Film): String =
            SourceHealthIndex.digest(film.spiderVodId ?: film.cmsVodId ?: film.id)
    }
}
