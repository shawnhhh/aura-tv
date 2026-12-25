package tv.herrin.app

import android.os.SystemClock
import android.util.Size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * Background preloader for ALL browse modules (Home / Movies / Series / Anime / Variety /
 * Documentary / Top 250) and personal library artwork + episode stills.
 * Starts during the startup reveal (once cache hydration + network readiness are live)
 * so switching into any module immediately after launch shows populated rails and posters.
 * All image warming uses prefetch = true so PosterRequestBudget yields immediately to visible tiles.
 */
internal object BrowsePreloadPolicy {
    val allPages: List<TmdbBrowsePage> = listOf(
        TmdbBrowsePage.HOME,
        TmdbBrowsePage.MOVIE,
        TmdbBrowsePage.SERIES,
        TmdbBrowsePage.ANIME,
        TmdbBrowsePage.VARIETY,
        TmdbBrowsePage.DOCUMENTARY
    )

    fun orderedPages(currentPage: TmdbBrowsePage?): List<TmdbBrowsePage> = buildList {
        for (page in allPages) {
            if (page != currentPage) add(page)
        }
        if (currentPage != null) add(currentPage)
    }
}

private suspend fun yieldForRemoteInput() {
    if (RemoteInteractionDiagnostics.recentInput()) delay(120L)
}

@Composable
internal fun BrowseTabPreloader(
    active: Boolean,
    category: String,
    metadataToken: String,
    tmdbAuthBlocked: Boolean,
    tmdbNetworkEpoch: Int,
    tmdbBrowseState: TmdbBrowseState,
    tmdbDiscovery: HerrinTmdbDiscovery,
    tmdbState: TmdbScreenState
) {
    val context = LocalContext.current
    val primedPages = remember(tmdbBrowseState, metadataToken, tmdbNetworkEpoch) { mutableSetOf<TmdbBrowsePage>() }
    val preloadedPages = remember(tmdbBrowseState, metadataToken, tmdbNetworkEpoch) { mutableSetOf<TmdbBrowsePage>() }
    LaunchedEffect(active, metadataToken, tmdbAuthBlocked, tmdbNetworkEpoch) {
        if (!active || tmdbAuthBlocked || metadataToken.isBlank()) return@LaunchedEffect
        delay(150L)
        val retryFailures = tmdbNetworkEpoch > 0
        val currentPage = TmdbBrowsePage.from(category)
        val ordered = BrowsePreloadPolicy.orderedPages(currentPage)
        val cache = AuthorizedPosterCache(context.applicationContext)
        val warmed = ConcurrentHashMap.newKeySet<String>()

        suspend fun warmArtworkBatch(films: List<Film>, heroCount: Int = 1, tileCount: Int = 8) {
            val task = currentCoroutineContext()[Job]
            val slots = Semaphore(3)
            withContext(Dispatchers.IO) {
                coroutineScope {
                    films.take(heroCount).forEach { heroFilm ->
                        val heroUrl = ArtworkRequestPolicy.url(heroFilm, hero = true) ?: return@forEach
                        val preview = if (heroUrl.startsWith("https://image.tmdb.org/t/p/original/"))
                            heroUrl.replace("/original/", "/w1280/") else heroUrl
                        if (warmed.add("hero:$preview") && cache.peekMemory(preview, hero = true) == null) {
                            launch {
                                slots.withPermit {
                                    cache.load(preview, hero = true, cancelled = { task?.isActive == false }, prefetch = true)
                                }
                            }
                        }
                    }
                    films.take(tileCount).forEach { entry ->
                        val poster = ArtworkRequestPolicy.url(entry, hero = false) ?: return@forEach
                        if (warmed.add(poster) && cache.peekMemory(poster) == null) {
                            launch {
                                slots.withPermit {
                                    cache.load(poster, cancelled = { task?.isActive == false }, prefetch = true)
                                }
                            }
                        }
                    }
                }
            }
        }

        // Phase 1: hydrate cached categories and prime the primary rail of ALL other browse tabs
        // plus Top 250 page 1 concurrently during splash so every tab renders immediately on entry.
        val primeTargets = ordered.filter { it != currentPage && it !in primedPages }
        coroutineScope {
            val primeSlots = Semaphore(3)
            val jobs = primeTargets.map { target ->
                launch {
                    primeSlots.withPermit {
                        yieldForRemoteInput()
                        tmdbBrowseState.primeCategory(target, retryFailures = retryFailures)
                        primedPages.add(target)
                    }
                }
            } + launch {
                if (tmdbState.tmdbTop250Films.isEmpty()) {
                    primeSlots.withPermit {
                        yieldForRemoteInput()
                        withTimeoutOrNull(12_000L) { tmdbDiscovery.loadTop250(metadataToken, maxPages = 1) }
                            ?.films?.takeIf { it.isNotEmpty() }?.let { tmdbState.tmdbTop250Films = it }
                    }
                }
            }
            jobs.joinAll()
        }

        // Warm visible hero + first posters of Top 250 and current/primed tabs right away.
        if (tmdbState.tmdbTop250Films.isNotEmpty()) {
            yieldForRemoteInput()
            warmArtworkBatch(tmdbState.tmdbTop250Films, heroCount = 1, tileCount = 6)
        }

        // Phase 2: preload remaining rails and warm hero + first 8 posters of ALL 6 browse tabs.
        for (page in ordered) {
            if (page in preloadedPages) continue
            yieldForRemoteInput()
            val started = SystemClock.elapsedRealtime()
            val cached = tmdbBrowseState.films(page).isNotEmpty()
            tmdbBrowseState.preload(page, retryFailures = retryFailures)
            val filmsToWarm = tmdbBrowseState.films(page).take(8)
            warmArtworkBatch(filmsToWarm, heroCount = 1, tileCount = 8)
            preloadedPages.add(page)
            HerrinPlaybackDiagnosticJournal.record(
                "CONFIG",
                "BROWSE_PREFETCH_PAGE",
                "MS=${SystemClock.elapsedRealtime() - started} COUNT=${filmsToWarm.size} CACHE=${if (cached) 1 else 0}"
            )
        }
    }
}

@Composable
internal fun EpisodeStillPreloader(
    active: Boolean,
    episodes: Map<Int, TmdbEpisodeDisplay>,
    backdrop: String? = null,
    tvId: Int? = null,
    activeSeason: Int? = null,
    availableSeasons: List<Int> = emptyList(),
    metadataToken: String = "",
    indexedSpecials: Boolean = false
) {
    val context = LocalContext.current
    val density = LocalDensity.current
    val viewport = remember(density) {
        with(density) { Size(276.dp.roundToPx(), 156.dp.roundToPx()) }
    }
    LaunchedEffect(active, episodes, backdrop, viewport) {
        if (!active || episodes.isEmpty()) return@LaunchedEffect
        val stills = episodes.entries.sortedBy { it.key }.mapNotNull { it.value.stillUrl }.distinct().take(24)
        if (stills.isEmpty()) return@LaunchedEffect
        val task = currentCoroutineContext()[Job]
        val cache = AuthorizedPosterCache(context.applicationContext)
        val slots = Semaphore(3)
        withContext(Dispatchers.IO) {
            coroutineScope {
                for (url in stills) {
                    if (task?.isActive == false) break
                    if (cache.peekMemory(url, viewport = viewport) != null) continue
                    launch {
                        slots.withPermit {
                            if (task?.isActive != false && cache.peekMemory(url, viewport = viewport) == null) {
                                cache.load(url, cancelled = { task?.isActive == false }, prefetch = true, viewport = viewport)
                            }
                        }
                    }
                }
            }
        }
    }
    // Pre-warm adjacent seasons (e.g. S+1, S-1) metadata + initial stills while browsing a show
    // so switching season tabs in Personal Library or external nodes renders episode stills immediately.
    LaunchedEffect(active, tvId, activeSeason, availableSeasons, metadataToken, indexedSpecials, viewport) {
        if (!active || tvId == null || tvId <= 0 || activeSeason == null || metadataToken.isBlank()) return@LaunchedEffect
        val validRange = if (indexedSpecials) 0..99 else 1..99
        val orderedSeasons = availableSeasons.filter { it in validRange }.distinct()
        val idx = orderedSeasons.indexOf(activeSeason)
        val adjacent = buildList {
            if (idx >= 0) {
                orderedSeasons.getOrNull(idx + 1)?.let(::add)
                orderedSeasons.getOrNull(idx - 1)?.let(::add)
                orderedSeasons.getOrNull(idx + 2)?.let(::add)
            }
        }
        if (adjacent.isEmpty()) return@LaunchedEffect
        delay(200L)
        val task = currentCoroutineContext()[Job]
        val appContext = context.applicationContext
        val seasonStore = TmdbSeasonEpisodes(File(appContext.cacheDir, "tmdb-artwork"), NetworkArtworkFetcher)
        val posterCache = AuthorizedPosterCache(appContext)
        val slots = Semaphore(3)
        withContext(Dispatchers.IO) {
            for (season in adjacent) {
                if (task?.isActive == false) break
                val seasonMap = TmdbSeasonEpisodes.peekMemory(
                    File(appContext.cacheDir, "tmdb-artwork"), tvId, season, metadataToken, indexedSpecials
                ) ?: runCatching {
                    seasonStore.lookup(tvId, season, metadataToken, indexedSpecials)
                }.getOrDefault(emptyMap())
                val stills = seasonMap.entries.sortedBy { it.key }.mapNotNull { it.value.stillUrl }.distinct().take(6)
                coroutineScope {
                    for (url in stills) {
                        if (task?.isActive == false) break
                        if (posterCache.peekMemory(url, viewport = viewport) != null) continue
                        launch {
                            slots.withPermit {
                                if (task?.isActive != false && posterCache.peekMemory(url, viewport = viewport) == null) {
                                    posterCache.load(url, cancelled = { task?.isActive == false }, prefetch = true, viewport = viewport)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun PersonalLibraryEpisodePreloader(
    active: Boolean,
    personalFilms: List<Film>,
    metadataToken: String
) {
    val context = LocalContext.current
    val density = LocalDensity.current
    val viewport = remember(density) {
        with(density) { Size(276.dp.roundToPx(), 156.dp.roundToPx()) }
    }
    val warmedArtwork = remember(metadataToken) { ConcurrentHashMap.newKeySet<String>() }
    val warmedTargets = remember(metadataToken) { ConcurrentHashMap.newKeySet<Pair<Int, Int>>() }
    val targets = remember(personalFilms) {
        val tvKeyPattern = Regex("^tmdb-tv-(\\d+)$")
        personalFilms.flatMap { film ->
            val tvId = film.tmdbTvId
                ?: tvKeyPattern.matchEntire(film.indexedTmdbKey ?: film.id)?.groupValues?.get(1)?.toIntOrNull()
                ?: return@flatMap emptyList()
            val sections = SeasonEpisodes.fromFilm(film, allowSingleSeason = true, includeUnmapped = true)
                ?.sections?.mapNotNull { it.number.takeIf { s -> s in 0..99 } }
                ?.take(2)
                ?.ifEmpty { listOf(1) }
                ?: listOf(1)
            sections.map { tvId to it }
        }.distinct().take(16)
    }
    LaunchedEffect(active, personalFilms, targets, metadataToken, viewport) {
        if (!active || personalFilms.isEmpty()) return@LaunchedEffect
        delay(150L)
        val task = currentCoroutineContext()[Job]
        val appContext = context.applicationContext
        val posterCache = AuthorizedPosterCache(appContext)
        val artSlots = Semaphore(3)
        // Step 1: warm personal library posters & w1280 hero backdrops so entering "我的"
        // and any personal show detail displays artwork instantaneously.
        withContext(Dispatchers.IO) {
            coroutineScope {
                for (film in personalFilms.take(18)) {
                    if (task?.isActive == false) break
                    val posterUrl = ArtworkRequestPolicy.url(film, hero = false)
                    if (posterUrl != null && warmedArtwork.add("tile:$posterUrl") &&
                        posterCache.peekMemory(posterUrl) == null) {
                        launch {
                            artSlots.withPermit {
                                yieldForRemoteInput()
                                posterCache.load(posterUrl, cancelled = { task?.isActive == false }, prefetch = true)
                            }
                        }
                    }
                    val heroUrl = ArtworkRequestPolicy.url(film, hero = true)
                    if (heroUrl != null) {
                        val preview = if (heroUrl.startsWith("https://image.tmdb.org/t/p/original/"))
                            heroUrl.replace("/original/", "/w1280/") else heroUrl
                        if (warmedArtwork.add("hero:$preview") &&
                            posterCache.peekMemory(preview, hero = true) == null) {
                            launch {
                                artSlots.withPermit {
                                    yieldForRemoteInput()
                                    posterCache.load(preview, hero = true, cancelled = { task?.isActive == false }, prefetch = true)
                                }
                            }
                        }
                    }
                }
            }
        }
        if (targets.isEmpty() || metadataToken.isBlank()) return@LaunchedEffect
        // Step 2: warm personal TV show season metadata + first 10 episode stills concurrently.
        val seasonStore = TmdbSeasonEpisodes(File(appContext.cacheDir, "tmdb-artwork"), NetworkArtworkFetcher)
        withContext(Dispatchers.IO) {
            for (target in targets) {
                if (task?.isActive == false) break
                if (target in warmedTargets) continue
                yieldForRemoteInput()
                val (tvId, season) = target
                val episodes = runCatching {
                    seasonStore.lookup(tvId, season, metadataToken, indexedSpecials = true)
                }.getOrDefault(emptyMap())
                val stills = episodes.entries.sortedBy { it.key }.mapNotNull { it.value.stillUrl }.distinct().take(10)
                coroutineScope {
                    for (url in stills) {
                        if (task?.isActive == false) break
                        if (posterCache.peekMemory(url, viewport = viewport) != null) continue
                        launch {
                            artSlots.withPermit {
                                if (task?.isActive != false && posterCache.peekMemory(url, viewport = viewport) == null) {
                                    posterCache.load(url, cancelled = { task?.isActive == false }, prefetch = true, viewport = viewport)
                                }
                            }
                        }
                    }
                }
                warmedTargets.add(target)
            }
        }
    }
}
