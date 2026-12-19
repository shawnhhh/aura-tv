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
    val specs = remember(page) { TmdbRailSpec.forPage(page) }
    val rowKeys = remember(page, specs) {
        buildList {
            if (page == TmdbBrowsePage.HOME) add("recent" to null as TmdbRailSpec?)
            specs.forEach { add(it.key to it) }
        }
    }
    val hasRecent = page == TmdbBrowsePage.HOME && recent.isNotEmpty()
    val latestRecent by rememberUpdatedState(recent)
    val listsProvider = remember(rowKeys, state) {
        {
            rowKeys.map { (k, spec) ->
                k to if (spec == null) latestRecent else state.row(spec).entries.map { it.film }
            }
        }
    }
    // Restore once on entering this page, never on every normal focus change.
    var restorePending by remember { mutableStateOf(restoreFocus) }
    Column(Modifier.fillMaxWidth().testTag("tmdb-page-" + page.name.lowercase()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        rowKeys.forEachIndexed { rowIndex, (key, spec) ->
            androidx.compose.runtime.key(key) {
                TmdbBrowseSingleRail(
                    state = state, page = page, key = key, spec = spec, rowIndex = rowIndex,
                    recent = recent, hasRecent = hasRecent, reduced = reduced,
                    restorePending = restorePending,
                    onConsumeRestore = { restorePending = null },
                    requester = requester, onFocus = onFocus, onOpen = onOpen,
                    scope = scope, navigation = navigation, pendingRow = pendingRow,
                    listsProvider = listsProvider
                )
            }
        }
    }
}

@Composable
private fun TmdbBrowseSingleRail(
    state: TmdbBrowseState, page: TmdbBrowsePage, key: String, spec: TmdbRailSpec?, rowIndex: Int,
    recent: List<Film>, hasRecent: Boolean, reduced: Boolean, restorePending: String?,
    onConsumeRestore: () -> Unit, requester: (String) -> FocusRequester,
    onFocus: (Film, String) -> Unit, onOpen: (Film, String) -> Unit,
    scope: kotlinx.coroutines.CoroutineScope, navigation: Array<Job?>, pendingRow: Array<String?>,
    listsProvider: () -> List<Pair<String, List<Film>>>
) {
    val status = spec?.let(state::row)
    val films by remember(spec, status?.entries, recent) {
        derivedStateOf { if (spec == null) recent else status?.entries?.map { it.film }.orEmpty() }
    }
    val rail = state.scrolls.getOrPut(key) { LazyListState() }
    var focusedPoster by remember { mutableStateOf<String?>(null) }
    var requestedForFocus by remember { mutableStateOf<String?>(null) }
    Text(spec?.title ?: "最近播放", color = Color.White, fontSize = 18.sp,
        modifier = Modifier.testTag("tmdb-heading-$key"))
    if (films.isEmpty()) {
        if (status?.loading == true) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
        else if (key == "recent" || status?.let { it.page > 0 && !it.error } == true)
            Text(if (key == "recent") "暂无最近播放" else "暂无影片",
                color = Color(0xFFB8BEC8), fontSize = 14.sp)
    }
    LaunchedEffect(status?.unknown) {
        val unknown = status?.unknown ?: 0
        if (unknown > 0) HerrinPlaybackDiagnosticJournal.record("CONFIG", "RAIL_RELEASE_UNKNOWN", "COUNT=$unknown")
    }
    LazyRow(state = rail, modifier = Modifier.testTag("tmdb-rail-$key"),
        contentPadding = PaddingValues(10.dp), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
        items(films, key = { it.id }) { film ->
            val tag = TmdbBrowseFocus.tag(page, key, film.id, hasRecent)
            DisposableEffect(tag) {
                onDispose { state.attachedPosters.remove(tag) }
            }
            LaunchedEffect(tag, restorePending) {
                if (tag == restorePending) {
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
                        val live = listsProvider()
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
                                if (up && runCatching { requester("details").requestFocus() }.isFailure)
                                    CrashJournal.browseFocus(page.name, "hero-missed", false, films.size)
                                return@launch
                            }
                            repeat(12) {
                                currentCoroutineContext().ensureActive()
                                val targetFilms = listsProvider().firstOrNull { it.first == targetKey }?.second.orEmpty()
                                if (targetFilms.isEmpty()) return@launch
                                val n = 0
                                val id = targetFilms[n].id
                                val targetTag = TmdbBrowseFocus.tag(page, targetKey, id,
                                    page == TmdbBrowsePage.HOME &&
                                        listsProvider().firstOrNull { it.first == "recent" }?.second?.isNotEmpty() == true)
                                val targetRail = state.scrolls.getOrPut(targetKey) { LazyListState() }
                                if (targetRail.firstVisibleItemIndex != n || targetRail.firstVisibleItemScrollOffset != 0 ||
                                    !state.isPosterAttached(targetTag)) {
                                    targetRail.scrollToItem(n)
                                    withFrameNanos { }
                                }
                                val sameTarget = listsProvider().firstOrNull { it.first == targetKey }
                                    ?.second?.getOrNull(n)?.id == id
                                if (sameTarget && state.isPosterAttached(targetTag) &&
                                    targetRail.layoutInfo.visibleItemsInfo.any { it.key == id } &&
                                    runCatching { requester(targetTag).requestFocus() }.isSuccess)
                                    return@launch
                            }
                            CrashJournal.browseFocus(page.name, "target-missed",
                                status?.loading == true, listsProvider().firstOrNull {
                                    it.first == targetKey
                                }?.second?.size ?: 0)
                        }
                        true
                    } else false
                }, reduced, onFocus = { onConsumeRestore(); requestedForFocus = null; focusedPoster = film.id; state.focus(key); onFocus(film, tag) }, onClick = { onOpen(film, tag) })
        }
        if (films.isNotEmpty() && status?.loading == true) item(key = "loading") {
            CircularProgressIndicator(Modifier.size(20.dp).testTag("tmdb-loading-$key"), strokeWidth = 2.dp)
        }
    }
    if (spec != null) LaunchedEffect(spec, rail) {
        snapshotFlow {
            val current = state.row(spec)
            val last = rail.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: -1
            val focused = focusedPoster
            Triple(current, last, focused)
        }.collect { (current, last, focused) ->
            if (current.entries.isNotEmpty() && focused != null && requestedForFocus != focused &&
                current.entries.takeLast(3).any { it.film.id == focused } &&
                last >= (current.entries.size - 3).coerceAtLeast(0) &&
                current.hasMore && !current.loading && !current.error) {
                requestedForFocus = focused
                state.more(spec)
            }
        }
    }
}
