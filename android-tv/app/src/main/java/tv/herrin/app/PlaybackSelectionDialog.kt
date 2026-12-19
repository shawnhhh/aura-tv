package tv.herrin.app

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import kotlinx.coroutines.launch

/**
 * UI over original episode/line objects. No URLs, authorization or player construction.
 * H-088: Left translucent drawer supporting independent dual-column season/episode
 * scrolling for multi-season series and compact single-column mode for single-season/movies.
 */
@Composable
internal fun PlaybackSelectionDialog(
    film: Film,
    episode: Int,
    line: String,
    linesOnly: Boolean,
    onSelect: (Int, String) -> Unit,
    onDismiss: () -> Unit,
    reduced: Boolean = false,
    onBack: (Long?) -> Unit = { onDismiss() }
) {
    val movie = DetailPlaybackSelection.isMovie(film)
    val layout = remember(film, movie) {
        if (movie) null else SeasonEpisodes.fromFilm(film, allowSingleSeason = true, includeUnmapped = true)
    }
    val current = layout?.sections?.firstOrNull { section ->
        section.episodes.any { it.contains(episode, line) }
    }
    var season by remember(film.id) { mutableStateOf(current?.number) }
    var showLines by remember(linesOnly) { mutableStateOf(linesOnly) }
    val multiSeason = !movie && !showLines && layout != null && layout.sections.size > 1
    val seasonListState = rememberLazyListState()
    val listState = rememberLazyListState()
    val section = layout?.sections?.firstOrNull { it.number == season }
    val currentEntry = current?.episodes?.firstOrNull { it.contains(episode, line) }
    val lineChoices = if (movie) film.playbackEpisodes.flatMap { entry ->
        entry.lines.map {
            PlaybackLineChoice(
                entry.number,
                it,
                listOf(entry.title, it.title).filter(String::isNotBlank).distinct().joinToString(" · ")
            )
        }
    } else if (currentEntry != null) currentEntry.lines.map {
        PlaybackLineChoice(currentEntry.sourceNumber(it), it, it.title)
    } else film.playbackEpisodes.firstOrNull { it.number == episode }?.lines.orEmpty().map {
        PlaybackLineChoice(episode, it, it.title)
    }
    val episodeChoices = section?.episodes?.map { entry ->
        val preferred = entry.preferredLine(line)
        PlaybackLineChoice(entry.sourceNumber(preferred), preferred, entry.displayTitle)
    } ?: film.playbackEpisodes.mapNotNull { entry ->
        val preferred = entry.lines.firstOrNull { it.id == line } ?: entry.lines.firstOrNull()
        preferred?.let { PlaybackLineChoice(entry.number, it, entry.title) }
    }
    val choices = if (showLines || movie) lineChoices else episodeChoices
    val selectedIndex = choices.indexOfFirst {
        it.episode == episode && (!showLines && !movie || it.line.id == line)
    }
    val target = choices.getOrNull(selectedIndex.coerceAtLeast(0))
    val selectedSeasonIndex = if (multiSeason) {
        layout!!.sections.indexOfFirst { it.number == (season ?: current?.number) }.coerceAtLeast(0)
    } else -1
    val selectedFocus = remember(film.id, target?.episode, target?.line?.id, showLines) { PlacedFocusRequester() }
    val seasonFocus = remember(film.id) { PlacedFocusRequester() }
    val episodeColumnFocus = remember(film.id, season, target?.episode) { PlacedFocusRequester() }
    val modeFocus = remember { FocusRequester() }
    val scope = rememberCoroutineScope()
    var visible by remember { mutableStateOf(reduced) }
    LaunchedEffect(Unit) { visible = true }
    val width = (LocalConfiguration.current.screenWidthDp * if (multiSeason) 0.44f else 0.30f).dp
    Popup(
        alignment = Alignment.CenterStart,
        properties = PopupProperties(focusable = true, dismissOnBackPress = false),
        onDismissRequest = onDismiss
    ) {
        BackHandler { onBack(null) }
        AnimatedVisibility(
            visible,
            enter = slideInHorizontally(tween(if (reduced) 0 else 180)) { -it },
            exit = slideOutHorizontally(tween(if (reduced) 0 else 180)) { -it }
        ) {
            Surface(modifier = Modifier.onPlaybackPopupBack(onBack), color = Color(0xE0111318)) {
                Column(
                    Modifier
                        .width(width)
                        .fillMaxHeight()
                        .padding(24.dp)
                        .testTag("playback-selection"),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            if (movie) "版本与线路" else if (showLines) "线路" else "选集",
                            fontSize = 24.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = Color.White
                        )
                        if (!movie) TvButton(
                            if (showLines) "选集" else "线路",
                            Modifier
                                .focusRequester(modeFocus)
                                .testTag("playback-selection-mode"),
                            reduced = reduced,
                            quiet = true
                        ) { showLines = !showLines }
                    }
                    if (multiSeason) {
                        val sections = layout!!.sections
                        val activeSeasonIndex = sections.indexOfFirst { it.number == season }.coerceAtLeast(0)
                        Row(
                            Modifier
                                .weight(1f)
                                .fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            LazyColumn(
                                state = seasonListState,
                                modifier = Modifier
                                    .weight(0.38f)
                                    .fillMaxHeight(),
                                verticalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                itemsIndexed(sections, key = { _, s -> s.number }) { sIndex, entry ->
                                    val isCurrentPlayingSeason = current?.number == entry.number
                                    val isViewingSeason = season == entry.number
                                    PickerRowButton(
                                        label = if (entry.number < 0) "其他" else "第${entry.number}季",
                                        playing = isCurrentPlayingSeason,
                                        selected = isViewingSeason,
                                        modifier = Modifier
                                            .then(if (sIndex == activeSeasonIndex) seasonFocus.modifier() else Modifier)
                                            .focusProperties { up = if (sIndex == 0) modeFocus else FocusRequester.Default }
                                            .onPreviewKeyEvent { event ->
                                                if (event.type == KeyEventType.KeyDown &&
                                                    event.nativeKeyEvent.keyCode == android.view.KeyEvent.KEYCODE_DPAD_RIGHT &&
                                                    episodeChoices.isNotEmpty()
                                                ) {
                                                    scope.launch {
                                                        val epIdx = selectedIndex.coerceAtLeast(0)
                                                        if (listState.layoutInfo.visibleItemsInfo.none { it.index == epIdx }) {
                                                            listState.scrollToItem(epIdx)
                                                        }
                                                        episodeColumnFocus.awaitAndRequest()
                                                    }
                                                    true
                                                } else false
                                            },
                                        onClick = { season = entry.number }
                                    )
                                }
                            }
                            Box(Modifier.width(1.dp).fillMaxHeight().background(Color(0x22FFFFFF)))
                            LazyColumn(
                                state = listState,
                                modifier = Modifier
                                    .weight(0.62f)
                                    .fillMaxHeight(),
                                verticalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                if (choices.isEmpty()) item {
                                    Box(
                                        selectedFocus.modifier()
                                            .focusable()
                                            .testTag("playback-selection-empty")
                                            .padding(12.dp)
                                    ) {
                                        Text("暂无可用版本或集数", color = Color.White)
                                    }
                                }
                                itemsIndexed(choices, key = { _, item -> "${item.episode}:${item.line.id}" }) { index, choice ->
                                    val isPlayingItem = selectedIndex == index
                                    val focusTarget = index == selectedIndex.coerceAtLeast(0)
                                    val tag = "playback-select-episode-${choice.episode}"
                                    PickerRowButton(
                                        label = choice.label.ifBlank { "当前版本" },
                                        playing = isPlayingItem,
                                        selected = isPlayingItem,
                                        modifier = Modifier
                                            .testTag(tag)
                                            .then(if (focusTarget) selectedFocus.modifier().then(episodeColumnFocus.modifier()) else Modifier)
                                            .focusProperties { up = if (index == 0) modeFocus else FocusRequester.Default }
                                            .onPreviewKeyEvent { event ->
                                                if (event.type == KeyEventType.KeyDown &&
                                                    event.nativeKeyEvent.keyCode == android.view.KeyEvent.KEYCODE_DPAD_LEFT
                                                ) {
                                                    scope.launch {
                                                        val sIdx = sections.indexOfFirst { it.number == season }.coerceAtLeast(0)
                                                        if (seasonListState.layoutInfo.visibleItemsInfo.none { it.index == sIdx }) {
                                                            seasonListState.scrollToItem(sIdx)
                                                        }
                                                        seasonFocus.awaitAndRequest()
                                                    }
                                                    true
                                                } else false
                                            },
                                        onClick = { onSelect(choice.episode, choice.line.id) }
                                    )
                                }
                            }
                        }
                    } else {
                        LazyColumn(
                            state = listState,
                            modifier = Modifier.weight(1f).fillMaxWidth(),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            if (choices.isEmpty()) item {
                                Box(
                                    selectedFocus.modifier()
                                        .focusable()
                                        .testTag("playback-selection-empty")
                                        .padding(12.dp)
                                ) {
                                    Text("暂无可用版本或集数", color = Color.White)
                                }
                            }
                            itemsIndexed(choices, key = { _, item -> "${item.episode}:${item.line.id}" }) { index, choice ->
                                val isPlayingItem = selectedIndex == index
                                val focusTarget = index == selectedIndex.coerceAtLeast(0)
                                val tag = if (showLines || movie) "playback-select-line-${choice.episode}-${choice.line.id}"
                                    else "playback-select-episode-${choice.episode}"
                                PickerRowButton(
                                    label = choice.label.ifBlank { "当前版本" },
                                    playing = isPlayingItem,
                                    selected = isPlayingItem,
                                    modifier = Modifier
                                        .testTag(tag)
                                        .then(if (focusTarget) selectedFocus.modifier() else Modifier),
                                    onClick = { onSelect(choice.episode, choice.line.id) }
                                )
                            }
                        }
                    }
                }
            }
        }
        val windowFocused = LocalWindowInfo.current.isWindowFocused
        LaunchedEffect(film.id, visible, windowFocused, showLines) {
            if (!visible || !windowFocused) return@LaunchedEffect
            if (multiSeason && selectedSeasonIndex >= 0) {
                seasonListState.scrollToItem(selectedSeasonIndex)
            }
            if (choices.isNotEmpty()) listState.scrollToItem(selectedIndex.coerceAtLeast(0))
            selectedFocus.awaitAndRequest()
        }
    }
}

@Composable
private fun PickerRowButton(
    label: String,
    playing: Boolean,
    selected: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    var focused by remember { mutableStateOf(false) }
    val shape = RoundedCornerShape(10.dp)
    val bg = when {
        focused -> Color.White
        selected -> Color(0x2860A5FA)
        else -> Color(0x14FFFFFF)
    }
    val fg = when {
        focused -> Color(0xFF111318)
        playing -> Color(0xFF60A5FA)
        else -> Color.White
    }
    Box(
        modifier = modifier
            .fillMaxWidth()
            .onFocusChanged { focused = it.isFocused }
            .border(if (focused) 2.dp else 1.dp, if (focused) Color.White else Color.Transparent, shape)
            .clip(shape)
            .background(bg)
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 10.dp),
        contentAlignment = Alignment.CenterStart
    ) {
        Text(
            text = label,
            color = fg,
            fontSize = 14.sp,
            fontWeight = if (playing || focused || selected) FontWeight.SemiBold else FontWeight.Normal,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

private data class PlaybackLineChoice(val episode: Int, val line: PlaybackLine, val label: String)

internal fun Modifier.onPlaybackPopupBack(onBack: (Long) -> Unit): Modifier = onPreviewKeyEvent { event ->
    val key = event.nativeKeyEvent
    if (key.keyCode != android.view.KeyEvent.KEYCODE_BACK) return@onPreviewKeyEvent false
    if (key.action == android.view.KeyEvent.ACTION_UP && !key.isCanceled) onBack(key.downTime)
    true
}
