package tv.herrin.app

import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp

import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.sp

/** Scroll to the real selected track before asking its mounted control for focus. */
@Composable
internal fun PlayerControlMenu(
    name: String,
    speed: Float,
    options: List<PlaybackTransport.Option>,
    focusEnabled: Boolean,
    onSpeed: (Float) -> Unit,
    onTrack: (Int, Int) -> Unit,
    headerActionFocus: FocusRequester? = null,
    onlineSubtitles: List<OnlineSubtitleCandidate> = emptyList(),
    selectedOnlineSubtitleId: String? = null,
    onlineSubtitleLoading: Boolean = false,
    onlineSubtitleApplyingId: String? = null,
    onlineSubtitleMessage: String? = null,
    onSelectOnlineSubtitle: ((OnlineSubtitleCandidate) -> Unit)? = null
) {
    val speeds = PlaybackTransport.speeds.reversed()
    val text = name == "字幕"
    val selected = options.indexOfFirst { it.selected }
    val index = when (name) {
        "倍速" -> speeds.indexOfFirst { kotlin.math.abs(it - speed) < .01f }.coerceAtLeast(0)
        "字幕" -> if (selected < 0) 0 else selected + 1
        else -> selected.coerceAtLeast(0)
    }
    val selectedTrack = options.getOrNull(selected)
    val focus = remember(name, index, selectedTrack?.groupIndex, selectedTrack?.trackIndex) { PlacedFocusRequester() }
    val target = focus.modifier()
    val state = rememberLazyListState()
    val foreground = LocalWindowInfo.current.isWindowFocused
    LaunchedEffect(focus, focusEnabled, foreground) {
        if (!focusEnabled || !foreground) return@LaunchedEffect
        if (state.layoutInfo.visibleItemsInfo.none { it.index == index }) state.scrollToItem(index)
        focus.awaitAndRequest()
    }
    LazyColumn(state = state, modifier = Modifier.testTag("player-menu-options")) {
        when (name) {
            "倍速" -> itemsIndexed(speeds) { row, value ->
                PlayerTextButton(onClick = { onSpeed(value) }, modifier = if (row == index) target else Modifier) {
                    Text((if (kotlin.math.abs(value - speed) < .01f) "✓ " else "") + "${value}×")
                }
            }
            "音轨", "字幕" -> {
                if (text) item {
                    val upModifier = if (headerActionFocus != null) {
                        Modifier.focusProperties { up = headerActionFocus }
                    } else Modifier
                    PlayerTextButton(
                        onClick = { onTrack(-1, -1) },
                        modifier = (if (index == 0) target else Modifier).then(upModifier)
                    ) { Text("关闭字幕") }
                }
                if (options.isEmpty() && (!text || (onlineSubtitles.isEmpty() && !onlineSubtitleLoading && onlineSubtitleMessage == null))) item {
                    Box((if (text) Modifier else target.focusable()).testTag("player-menu-empty").padding(12.dp)) {
                        Text(if (text) "暂无可用字幕" else "暂无可用音轨", color = Color.White)
                    }
                }
                itemsIndexed(options) { row, option ->
                    PlayerTextButton(onClick = { onTrack(option.groupIndex, option.trackIndex) },
                        modifier = (if (row + (if (text) 1 else 0) == index) target else Modifier)
                            .testTag("player-track-${option.groupIndex}-${option.trackIndex}")) {
                        Text((if (option.selected) "✓ " else "") + option.label, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
                if (text && onlineSubtitleLoading) item(key = "online-sub-loading") {
                    Text(
                        "正在搜索在线字幕…",
                        color = Color(0xFFB8C4D4),
                        fontSize = 13.sp,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp).testTag("subtitle-online-loading")
                    )
                }
                if (text && onlineSubtitles.isNotEmpty() && onSelectOnlineSubtitle != null) {
                    itemsIndexed(onlineSubtitles, key = { _, item -> "online:${item.id}" }) { row, candidate ->
                        val active = candidate.id == selectedOnlineSubtitleId
                        val applying = candidate.id == onlineSubtitleApplyingId
                        PlayerTextButton(
                            onClick = { onSelectOnlineSubtitle(candidate) },
                            modifier = Modifier.testTag("online-subtitle-$row")
                        ) {
                            Text(
                                when {
                                    applying -> "加载中… ${candidate.displayLabel}"
                                    active -> "✓ ${candidate.displayLabel}"
                                    else -> candidate.displayLabel
                                },
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                } else if (text && !onlineSubtitleLoading && !onlineSubtitleMessage.isNullOrBlank()) {
                    item(key = "online-sub-msg") {
                        Text(
                            onlineSubtitleMessage,
                            color = Color(0xFFB8C4D4),
                            fontSize = 13.sp,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp).testTag("subtitle-online-status")
                        )
                    }
                }
                if (text && onlineSubtitles.isNotEmpty() && !onlineSubtitleMessage.isNullOrBlank()) {
                    item(key = "online-sub-error") {
                        Text(
                            onlineSubtitleMessage,
                            color = Color(0xFFFFC9C9),
                            fontSize = 13.sp,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp).testTag("subtitle-online-status")
                        )
                    }
                }
            }
            else -> item {
                Box(target.focusable().testTag("player-menu-empty").padding(12.dp)) { Text("暂无可用版本或集数", color = Color.White) }
            }
        }
    }
}
