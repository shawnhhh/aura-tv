package tv.herrin.app

import android.content.Context
import android.os.SystemClock
import android.util.Size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * Background preloader for Home / Movies / Series / Anime tabs and personal library episode stills.
 * Lives outside MainActivity.Herrin to keep Compose method bytecode well below JVM/ART limits.
 * All image warming uses prefetch = true so PosterRequestBudget yields immediately to visible tiles.
 */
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
        delay(350L)
        val retryFailures = tmdbNetworkEpoch > 0
        val currentPage = TmdbBrowsePage.from(category)
        if (currentPage != null) {
            withTimeoutOrNull(3_000L) {
                androidx.compose.runtime.snapshotFlow {
                    TmdbRailSpec.forPage(currentPage).none { tmdbBrowseState.row(it).loading }
                }.first { it }
            }
        }
        val ordered = buildList {
            // Prioritize HOME, MOVIE, SERIES, ANIME so switching into any tab shows instant rails.
            for (page in listOf(TmdbBrowsePage.HOME, TmdbBrowsePage.MOVIE, TmdbBrowsePage.SERIES, TmdbBrowsePage.ANIME)) {
                if (page != currentPage) add(page)
            }
            if (currentPage != null) add(currentPage)
        }
        // Phase 1: prime the primary rail of every other browse tab right away (do not block on Top 250).
        for (target in ordered) {
            if (target == currentPage || target in primedPages) continue
            StartupBackgroundWork.backgroundBatch()
            tmdbBrowseState.primeCategory(target, retryFailures = retryFailures)
            primedPages.add(target)
        }
        // Phase 2: preload remaining rails and warm hero + first 6 card posters of each browse tab.
        val warmed = hashSetOf<String>()
        val cache = AuthorizedPosterCache(context.applicationContext)
        for (page in ordered) {
            if (page in preloadedPages) continue
            StartupBackgroundWork.backgroundBatch()
            val started = SystemClock.elapsedRealtime()
            val cached = tmdbBrowseState.films(page).isNotEmpty()
            tmdbBrowseState.preload(page, retryFailures = retryFailures)
            val filmsToWarm = tmdbBrowseState.films(page).take(6)
            val task = currentCoroutineContext()[Job]
            withContext(Dispatchers.IO) {
                filmsToWarm.firstOrNull()?.let { heroFilm ->
                    val heroUrl = ArtworkRequestPolicy.url(heroFilm, hero = true)
                    if (heroUrl != null && warmed.add("hero:$heroUrl")) {
                        val preview = if (heroUrl.startsWith("https://image.tmdb.org/t/p/original/"))
                            heroUrl.replace("/original/", "/w1280/") else heroUrl
                        cache.load(preview, hero = true, cancelled = { task?.isActive == false }, prefetch = true)
                    }
                }
                for (entry in filmsToWarm) {
                    val poster = ArtworkRequestPolicy.url(entry, hero = false) ?: continue
                    if (warmed.add(poster)) {
                        cache.load(poster, cancelled = { task?.isActive == false }, prefetch = true)
                    }
                }
            }
            preloadedPages.add(page)
            HerrinPlaybackDiagnosticJournal.record(
                "CONFIG",
                "BROWSE_PREFETCH_PAGE",
                "MS=${SystemClock.elapsedRealtime() - started} COUNT=${filmsToWarm.size} CACHE=${if (cached) 1 else 0}"
            )
        }
        // Phase 3: warm Top 250 page 1 after core tabs are already ready.
        if (tmdbState.tmdbTop250Films.isEmpty()) {
            StartupBackgroundWork.backgroundBatch()
            withTimeoutOrNull(15_000L) { tmdbDiscovery.loadTop250(metadataToken, maxPages = 1) }
                ?.films?.takeIf { it.isNotEmpty() }?.let { tmdbState.tmdbTop250Films = it }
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
        withContext(Dispatchers.IO) {
            val cache = AuthorizedPosterCache(context.applicationContext)
            for (url in stills) {
                if (task?.isActive == false) break
                if (cache.peekMemory(url, viewport = viewport) != null) continue
                cache.load(url, cancelled = { task?.isActive == false }, prefetch = true, viewport = viewport)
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
        delay(250L)
        val task = currentCoroutineContext()[Job]
        val appContext = context.applicationContext
        val seasonStore = TmdbSeasonEpisodes(File(appContext.cacheDir, "tmdb-artwork"), NetworkArtworkFetcher)
        val posterCache = AuthorizedPosterCache(appContext)
        withContext(Dispatchers.IO) {
            for (season in adjacent) {
                if (task?.isActive == false) break
                val seasonMap = TmdbSeasonEpisodes.peekMemory(
                    File(appContext.cacheDir, "tmdb-artwork"), tvId, season, metadataToken, indexedSpecials
                ) ?: runCatching {
                    seasonStore.lookup(tvId, season, metadataToken, indexedSpecials)
                }.getOrDefault(emptyMap())
                val stills = seasonMap.entries.sortedBy { it.key }.mapNotNull { it.value.stillUrl }.distinct().take(6)
                for (url in stills) {
                    if (task?.isActive == false) break
                    if (posterCache.peekMemory(url, viewport = viewport) != null) continue
                    posterCache.load(url, cancelled = { task?.isActive == false }, prefetch = true, viewport = viewport)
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
    LaunchedEffect(active, targets, metadataToken, viewport) {
        if (!active || targets.isEmpty() || metadataToken.isBlank()) return@LaunchedEffect
        delay(900L)
        val task = currentCoroutineContext()[Job]
        val appContext = context.applicationContext
        val seasonStore = TmdbSeasonEpisodes(File(appContext.cacheDir, "tmdb-artwork"), NetworkArtworkFetcher)
        val posterCache = AuthorizedPosterCache(appContext)
        withContext(Dispatchers.IO) {
            for (target in targets) {
                if (task?.isActive == false) break
                if (target in warmedTargets) continue
                val (tvId, season) = target
                val episodes = runCatching {
                    seasonStore.lookup(tvId, season, metadataToken, indexedSpecials = true)
                }.getOrDefault(emptyMap())
                val stills = episodes.entries.sortedBy { it.key }.mapNotNull { it.value.stillUrl }.distinct().take(10)
                for (url in stills) {
                    if (task?.isActive == false) break
                    if (posterCache.peekMemory(url, viewport = viewport) != null) continue
                    posterCache.load(url, cancelled = { task?.isActive == false }, prefetch = true, viewport = viewport)
                }
                warmedTargets.add(target)
            }
        }
    }
}
