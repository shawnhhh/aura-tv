package tv.herrin.app

import android.view.KeyEvent
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.material3.Text
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.*
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal object TmdbBrowseFocus {
    fun tag(page: TmdbBrowsePage, key: String, id: String, recent: Boolean): String = when {
        key == "recent" -> "card-$id"
        key == TmdbRailSpec(page, TmdbRailKind.HOT).key -> (if (page == TmdbBrowsePage.HOME && recent) "recommend-" else "card-") + id
        else -> "tmdb-$key-$id"
    }
    fun first(state: TmdbBrowseState, page: TmdbBrowsePage, recent: List<Film>): String? {
        if (page == TmdbBrowsePage.HOME && recent.isNotEmpty()) return "card-" + recent.first().id
        return TmdbRailSpec.forPage(page).firstNotNullOfOrNull { s ->
            state.row(s).entries.firstOrNull()?.let { tag(page, s.key, it.film.id, false) }
        }
    }
}

/** Reuses the existing poster, TV buttons and outer Hero/navigation; rows own data and scroll state. */
@Composable
internal fun TmdbBrowseRails(
    state: TmdbBrowseState, page: TmdbBrowsePage, recent: List<Film>, reduced: Boolean,
    requester: (String) -> FocusRequester, onFocus: (Film, String) -> Unit, onOpen: (Film, String) -> Unit, restoreFocus: String? = null
) {
    // The page owns pagination, observers and focus jobs together. Cancelling only
    // navigation left requests from the previous category alive in this scope.
    key(page) { TmdbBrowsePageRails(state, page, recent, reduced, requester, onFocus, onOpen, restoreFocus) }
}

@Composable
private fun TmdbBrowsePageRails(
    state: TmdbBrowseState, page: TmdbBrowsePage, recent: List<Film>, reduced: Boolean,
    requester: (String) -> FocusRequester, onFocus: (Film, String) -> Unit, onOpen: (Film, String) -> Unit,
    restoreFocus: String?
) {
    val scope = rememberCoroutineScope()
    val navigation = remember { arrayOfNulls<Job>(1) }
    val pendingRow = remember { arrayOfNulls<String>(1) }
    DisposableEffect(page) {
        onDispose {
            navigation[0]?.cancel()
            navigation[0] = null
            pendingRow[0] = null
        }
    }
    val specs = TmdbRailSpec.forPage(page)
    val lists = buildList<Pair<String, List<Film>>> {
        if (page == TmdbBrowsePage.HOME) add("recent" to recent)
        specs.forEach { s -> add(s.key to state.row(s).entries.map { it.film }) }
    }
    val currentLists by rememberUpdatedState(lists)
    // Restore once on entering this page, never on every normal focus change.
    var restorePending by remember { mutableStateOf(restoreFocus) }
    val hasRecent = page == TmdbBrowsePage.HOME && recent.isNotEmpty()
    Column(Modifier.fillMaxWidth().testTag("tmdb-page-" + page.name.lowercase()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        lists.forEachIndexed { rowIndex, (key, films) ->
            androidx.compose.runtime.key(key) {
                val spec = specs.firstOrNull { it.key == key }
                val status = spec?.let(state::row)
                val rail = state.scrolls.getOrPut(key) { LazyListState() }
                var focusedPoster by remember { mutableStateOf<String?>(null) }
                var requestedForFocus by remember { mutableStateOf<String?>(null) }
                Text(spec?.title ?: "最近播放", color = Color.White, fontSize = 18.sp,
                    modifier = Modifier.testTag("tmdb-heading-$key"))
                if (films.isEmpty()) {
                    if (status?.loading == true) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                    else Text(if (key == "recent") "暂无最近播放" else "暂无影片",
                        color = Color(0xFFB8BEC8), fontSize = 14.sp)
                }
                LaunchedEffect(status?.unknown) {
                    val unknown = status?.unknown ?: 0
                    if (unknown > 0) HerrinPlaybackDiagnosticJournal.record("CATALOG", "RAIL_RELEASE_UNKNOWN", "COUNT=$unknown")
                }
                LazyRow(state = rail, modifier = Modifier.testTag("tmdb-rail-$key"),
                    contentPadding = PaddingValues(10.dp), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                    itemsIndexed(films, key = { _, f -> f.id }) { index, film ->
                        val tag = TmdbBrowseFocus.tag(page, key, film.id, hasRecent)
                        DisposableEffect(tag) {
                            onDispose { state.attachedPosters.remove(tag) }
                        }
                        LaunchedEffect(tag, restorePending) {
                            if (tag == restorePending) {
                                // Data/cached IDs can outlive a LazyRow item's focus target.
                                // Never let a detached requester crash the main UI coroutine.
                                repeat(RemoteMotionPolicy.FOCUS_RETRY_FRAMES) {
                                    snapshotFlow { state.isPosterAttached(tag) }.first { it }
                                    if (runCatching { requester(tag).requestFocus() }.isSuccess)
                                        return@LaunchedEffect
                                    withFrameNanos { }
                                }
                                CrashJournal.browseFocus(page.name, "restore-missed", false, films.size)
                            }
                        }
                        Poster(film, Modifier.testTag(tag).focusRequester(requester(tag))
                            .onGloballyPositioned { state.attachedPosters[tag] = true }
                            .onPreviewKeyEvent { event ->
                                if (event.type == KeyEventType.KeyDown &&
                                    event.nativeKeyEvent.keyCode in setOf(KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN)) {
                                    val up = event.nativeKeyEvent.keyCode == KeyEvent.KEYCODE_DPAD_UP
                                    // Key repeats can arrive before scroll/requestFocus commits on the
                                    // next frame. Route from that pending destination, not the old
                                    // poster still receiving input, or Down/Up escapes to the hero.
                                    val live = currentLists
                                    val fromKey = if (navigation[0]?.isActive == true) pendingRow[0] ?: key else key
                                    val fromRow = live.indexOfFirst { it.first == fromKey }.takeIf { it >= 0 } ?: rowIndex
                                    val targetIndex = if (up) (fromRow - 1 downTo 0).firstOrNull { live[it].second.isNotEmpty() }
                                        else (fromRow + 1 until live.size).firstOrNull { live[it].second.isNotEmpty() }
                                    val targetKey = targetIndex?.let { live[it].first }
                                    navigation[0]?.cancel()
                                    pendingRow[0] = targetKey ?: fromKey
                                    CrashJournal.browseFocus(page.name, if (up) "up" else "down",
                                        status?.loading == true, films.size)
                                    navigation[0] = scope.launch {
                                        if (targetKey == null) {
                                            // A missing next shelf is normal while TMDB loads or fails.
                                            // Never send focus to a detached button.
                                            if (up && runCatching { requester("details").requestFocus() }.isFailure)
                                                CrashJournal.browseFocus(page.name, "hero-missed", false, films.size)
                                            return@launch
                                        }
                                        // A row can be replaced/emptied after the key event and
                                        // before scroll/layout completes. Retry boundedly using the
                                        // CURRENT entry ID, not a captured stale requester.
                                        repeat(12) {
                                            currentCoroutineContext().ensureActive()
                                            val targetFilms = currentLists.firstOrNull { it.first == targetKey }?.second.orEmpty()
                                            if (targetFilms.isEmpty()) return@launch
                                            val n = index.coerceAtMost(targetFilms.lastIndex)
                                            val id = targetFilms[n].id
                                            val targetTag = TmdbBrowseFocus.tag(page, targetKey, id,
                                                page == TmdbBrowsePage.HOME &&
                                                    currentLists.firstOrNull { it.first == "recent" }?.second?.isNotEmpty() == true)
                                            val targetRail = state.scrolls.getOrPut(targetKey) { LazyListState() }
                                            // scrollToItem can suspend or be cancelled on category change.
                                            targetRail.scrollToItem(n)
                                            withFrameNanos { }
                                            val sameTarget = currentLists.firstOrNull { it.first == targetKey }
                                                ?.second?.getOrNull(n)?.id == id
                                            if (sameTarget && state.isPosterAttached(targetTag) &&
                                                targetRail.layoutInfo.visibleItemsInfo.any { it.key == id } &&
                                                runCatching { requester(targetTag).requestFocus() }.isSuccess)
                                                return@launch
                                        }
                                        CrashJournal.browseFocus(page.name, "target-missed",
                                            status?.loading == true, currentLists.firstOrNull {
                                                it.first == targetKey
                                            }?.second?.size ?: 0)
                                    }
                                    true
                                } else false
                            }, reduced, onFocus = { restorePending = null; requestedForFocus = null; focusedPoster = film.id; state.focus(key); onFocus(film, tag) }, onClick = { onOpen(film, tag) })
                    }
                    if (spec != null && status != null && (status.error || status.unknown > 0)) item(key = "retry") {
                        TvButton("重试此栏目", Modifier.testTag("tmdb-retry-$key"), reduced = reduced, onFocus = { focusedPoster = null }) {
                            if (!status.loading) scope.launch { state.retry(spec) }
                        }
                    }
                    if (spec != null && status != null && status.hasMore) item(key = "next") {
                        TvButton(if (status.loading) "加载中…" else if (status.error) "重试此栏目" else "加载更多",
                            Modifier.testTag("tmdb-more-$key"), reduced = reduced, onFocus = { focusedPoster = null }) {
                            if (!status.loading) scope.launch { if (status.error) state.retry(spec) else state.more(spec) }
                        }
                    }
                }
                if (spec != null) LaunchedEffect(key, films.size, status?.hasMore, status?.loading) {
                    snapshotFlow { (rail.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: -1) to focusedPoster }.distinctUntilChanged().collect { (last, focused) ->
                        if (films.size >= 6 && focused != null && requestedForFocus != focused && films.takeLast(2).any { it.id == focused } && last >= films.size - 2 && status?.hasMore == true && !status.loading && !status.error) {
                            requestedForFocus = focused
                            // Loading changes this observer's keys. The request must outlive
                            // that observer, and duplicate pages cannot retrigger it forever.
                            scope.launch { state.more(spec) }
                        }
                    }
                }
            }
        }
    }
}
