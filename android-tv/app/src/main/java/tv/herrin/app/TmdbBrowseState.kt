package tv.herrin.app

import androidx.compose.runtime.*
import androidx.compose.foundation.lazy.LazyListState
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal data class TmdbRailState(
    val entries: List<TmdbBrowseEntry> = emptyList(), val page: Int = 0,
    val hasMore: Boolean = true, val loading: Boolean = false, val error: Boolean = false, val unknown: Int = 0
)

/** Each rail owns its page/error/cache. Focused rails publish refreshes only after focus leaves. */
@Stable
internal class TmdbBrowseState(val repository: TmdbBrowseRepository, val token: String,
                              previous: Map<String, TmdbRailState> = emptyMap()) {
    val rows = mutableStateMapOf<String, TmdbRailState>().apply {
        putAll(previous.filterValues { it.entries.isNotEmpty() }
            .mapValues { it.value.copy(page = 0, loading = false, error = false) })
    }
    val scrolls = mutableMapOf<String, LazyListState>()
    // A cached row entry is NOT necessarily a composed LazyRow poster.
    // Mark only truly laid-out poster controls as safe explicit D-pad targets.
    val attachedPosters = mutableStateMapOf<String, Boolean>()
    fun isPosterAttached(tag: String): Boolean = attachedPosters[tag] == true
    private val pending = mutableMapOf<String, TmdbBrowseBatch>()
    private val failedPages = mutableMapOf<String, Int>()
    private val loads = mutableMapOf<String, Mutex>()
    private val hydration = Mutex()
    private var focused: String? = null
    fun row(spec: TmdbRailSpec) = rows[spec.key] ?: TmdbRailState()
    private val pageFilms = TmdbBrowsePage.entries.associateWith { page ->
        derivedStateOf(structuralEqualityPolicy()) {
            TmdbRailSpec.forPage(page).flatMap { row(it).entries.map(TmdbBrowseEntry::film) }.distinctBy(Film::id)
        }
    }
    fun films(page: TmdbBrowsePage): List<Film> = pageFilms.getValue(page).value
    fun allFilms() = TmdbBrowsePage.entries.flatMap(::films).distinctBy(Film::id)
    fun focus(key: String?) {
        if (focused != key) {
            focused?.let { old -> pending.remove(old)?.let { batch ->
                // A deferred first-page refresh must not erase pages loaded while focused.
                val current = rows[old] ?: TmdbRailState()
                if (current.page > 1) {
                    // Commit one merged state instead of temporarily shrinking
                    // the rail to page one before restoring its loaded pages.
                    val refreshed = if (old.endsWith("-latest"))
                        batch.entries.sortedByDescending { it.availability.date } else batch.entries
                    rows[old] = current.copy(
                        entries = (refreshed + current.entries).distinctBy { it.film.id },
                        unknown = batch.unknown)
                } else publish(old, batch)
            } }
            focused = key
        }
    }
    private fun publish(key: String, batch: TmdbBrowseBatch) {
        val old = rows[key] ?: TmdbRailState()
        // A later API page can repeat IDs from the deferred replacement
        // first page. Keep those new identities deferred until focus leaves;
        // other genuinely new page entries remain available immediately.
        val deferredIds = if (batch.page > 1 && focused == key)
            pending[key]?.entries?.map { it.film.id }?.toSet().orEmpty() else emptySet()
        val additions = batch.entries.filterNot { it.film.id in deferredIds }
        val combined = if (batch.page == 1) batch.entries
            else (old.entries + additions).distinctBy { it.film.id }
        // Do not reorder the visible prefix under a user's focused poster.
        val entries = if (key.endsWith("-latest") && !(batch.page > 1 && focused == key))
            combined.sortedByDescending { it.availability.date } else combined
        rows[key] = old.copy(entries = entries, page = batch.page, hasMore = batch.hasMore,
            unknown = batch.unknown, loading = false, error = false)
    }
    suspend fun hydrate(onlyPage: TmdbBrowsePage? = null) = hydration.withLock {
        // Decide before any IO. A return to an already mounted category must not
        // reread/deserialize caches only to discard them after decoding.
        val needed = (onlyPage?.let { listOf(it) } ?: TmdbBrowsePage.entries)
            .flatMap { TmdbRailSpec.forPage(it) }.filter { (rows[it.key]?.page ?: 0) == 0 }
        if (needed.isEmpty()) return@withLock
        val began = System.nanoTime()
        val restored = withContext(Dispatchers.IO) {
            buildMap<String, TmdbRailState> {
                for (spec in needed) {
                    val cached = try { repository.cached(spec, 1, token) }
                    catch (cancel: CancellationException) { throw cancel }
                    catch (_: Exception) { null }
                    if (cached != null) put(spec.key, TmdbRailState(cached.entries, cached.page,
                        cached.hasMore, unknown = cached.unknown))
                }
            }
        }
        currentCoroutineContext().ensureActive()
        // A real refresh may finish while IO runs. Never roll it back to disk.
        rows.putAll(restored.filterKeys { (rows[it]?.page ?: 0) == 0 })
        HerrinPlaybackDiagnosticJournal.record("CONFIG", "BROWSE_CACHE_RESTORE", "READS=${needed.size}")
        HerrinPlaybackDiagnosticJournal.record("CONFIG", "BROWSE_CACHE_ELAPSED", "MS=${(System.nanoTime() - began) / 1_000_000}")
        // Missing/failed cache remains page 0 and can be retried. Cancellation
        // releases the mutex without setting an independent readiness flag.
    }
    suspend fun refresh(page: TmdbBrowsePage, force: Boolean = false) = coroutineScope {
        if (token.isBlank()) return@coroutineScope
        TmdbRailSpec.forPage(page).map { spec -> launch { load(spec, 1, force) } }.joinAll()

    }
    // Restore the two high-traffic categories after the startup handoff. These
    // are local reads, independent of Top 250, network and tab recomposition.
    suspend fun restoreCategories() {
        if (token.isBlank()) return
        for (page in listOf(TmdbBrowsePage.MOVIE, TmdbBrowsePage.SERIES)) hydrate(page)
    }

    /** Only prime the first rail. The existing preload covers the remainder. */
    suspend fun primeCategory(page: TmdbBrowsePage, retryFailures: Boolean = false) {
        if (token.isBlank() || page != TmdbBrowsePage.MOVIE && page != TmdbBrowsePage.SERIES) return
        hydrate(page)
        val first = TmdbRailSpec.forPage(page).first()
        val current = row(first)
        if (current.page > 0 || current.loading || current.error && !retryFailures) return
        val start = System.nanoTime()
        withTimeoutOrNull(14_000L) { load(first, 1, false, warmOnly = true) }
        HerrinPlaybackDiagnosticJournal.record("CONFIG", "CATEGORY_PRIME_" + page.name,
            "COUNT=" + row(first).entries.size + " MS=" + (System.nanoTime() - start) / 1_000_000)
    }

    /** One low-priority rail at a time. Foreground effects cancel this caller on navigation. */
    suspend fun preload(page: TmdbBrowsePage, retryFailures: Boolean = false) {
        hydrate(page)
        for (spec in TmdbRailSpec.forPage(page)) {
            val current = row(spec)
            if (current.page == 0 && (!current.error || retryFailures))
                withTimeoutOrNull(14_000L) { load(spec, 1, false) }
        }
    }

    suspend fun more(spec: TmdbRailSpec) {
        val current = row(spec)
        // A deferred first-page refresh must not prevent browsing later pages.
        if (!current.loading && current.hasMore)
            load(spec, (current.page + 1).coerceAtLeast(1), false)
    }
    suspend fun retry(spec: TmdbRailSpec) = load(spec, failedPages[spec.key] ?: if (row(spec).page == 0) 1 else row(spec).page, true)
    private suspend fun load(spec: TmdbRailSpec, page: Int, force: Boolean, warmOnly: Boolean = false) = loads.getOrPut(spec.key) { Mutex() }.withLock {
        // A replacement LaunchedEffect can start before the cancelled owner's
        // finally/catch finishes. Wait for that owner instead of dropping refresh.
        currentCoroutineContext().ensureActive()
        if (warmOnly && row(spec).page > 0) return@withLock
        if (page > 1 && !force && row(spec).page >= page) return@withLock
        rows[spec.key] = row(spec).copy(loading = true, error = false)
        val start = System.nanoTime()
        val publisher = currentCoroutineContext()
        try {
            suspend fun request() = repository.load(spec, page, token, force) { preview ->
                withContext(publisher) {
                    // Cached or focused content stays in place during refresh.
                    if (row(spec).entries.isEmpty()) {
                        publish(spec.key, preview)
                        rows[spec.key] = row(spec).copy(loading = true)
                    }
                }
            }
            val batch = try { request() }
            catch (limit: ArtworkRateLimitFailure) { throw limit }
            catch (failure: java.io.IOException) {
                if (failure is ArtworkAuthenticationFailure) throw failure
                delay(480)
                request()
            }
            currentCoroutineContext().ensureActive()
            RuntimeDiagnostics.record("NAVIGATION", "TMDB_RAIL_READY", "PAGE" to page.toLong(),
                "RESULTS" to batch.entries.size.toLong(), "MS" to (System.nanoTime() - start) / 1_000_000,
                identity = spec.key, evidence = org.json.JSONObject().put("rail", spec.key))
            failedPages.remove(spec.key)
            if (page == 1 && focused == spec.key && row(spec).entries.isNotEmpty()) {
                pending[spec.key] = batch
                rows[spec.key] = row(spec).copy(loading = false)
            } else publish(spec.key, batch)
        } catch (cancel: CancellationException) {
            rows[spec.key] = row(spec).copy(loading = false)
            throw cancel
        } catch (failure: Exception) {
            RuntimeDiagnostics.record("NAVIGATION", "TMDB_RAIL_FAILED", "PAGE" to page.toLong(),
                "MS" to (System.nanoTime() - start) / 1_000_000, identity = spec.key, error = failure,
                level = "WARN", evidence = org.json.JSONObject().put("rail", spec.key))
            failedPages[spec.key] = page
            rows[spec.key] = row(spec).copy(loading = false, error = true)
        }
    }
}
