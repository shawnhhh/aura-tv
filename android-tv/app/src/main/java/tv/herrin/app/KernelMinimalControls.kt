/* SPDX-License-Identifier: GPL-3.0-only */
package tv.herrin.app


import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.foundation.focusable
import androidx.compose.foundation.background
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.onPreviewKeyEvent
import android.view.KeyEvent
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import androidx.media3.common.C
import androidx.media3.common.Player

/** Chrome for the single original session. No player/renderer is constructed here. */
@androidx.annotation.OptIn(markerClass = [androidx.media3.common.util.UnstableApi::class])
@Composable
internal fun KernelMinimalControls(
    session: HerrinPlayerSession, ui: PlayerControlState, title: String, position: Long, duration: Long,
    initialFocus: FocusRequester, speedFocus: FocusRequester,
    onSeek: (Long) -> Unit, onInteraction: () -> Unit,
    onPanel: (Boolean) -> Unit, onTransportFocus: (Boolean) -> Unit, onEpisodes: (() -> Unit)?,
    onHoldSeek: (Int, KeyEvent) -> Boolean, resetHoldSeek: () -> Unit,
    onPanelBack: (Long?, () -> Unit) -> Unit, specsReady: Boolean,
    subtitleOriginalTitle: String = "",
    subtitleSeason: Int? = null,
    subtitleEpisode: Int? = null
) {
    val player = session.player
    val context = androidx.compose.ui.platform.LocalContext.current
    val scope = rememberCoroutineScope()
    // Media3 is not Compose snapshot state: pause/resume can change without a position tick.
    // Keep the transport icon and accessible description tied to the actual player events.
    var playWhenReady by remember(player) { mutableStateOf(player.playWhenReady) }
    DisposableEffect(player) {
        val listener = object : Player.Listener {
            override fun onPlayWhenReadyChanged(ready: Boolean, reason: Int) {
                playWhenReady = ready
            }
        }
        player.addListener(listener)
        playWhenReady = player.playWhenReady
        onDispose { player.removeListener(listener) }
    }
    // Mounting the controls emits initial unfocused callbacks on both buttons.
    // Only a button actually losing focus can cancel its own centre-key gesture.
    val seekButtonFocus = remember(player) { mutableSetOf<Int>() }
    fun Modifier.seekButton(direction: Int) = onFocusChanged {
        if (it.isFocused) seekButtonFocus.add(direction)
        else if (seekButtonFocus.remove(direction)) resetHoldSeek()
    }
        .onPreviewKeyEvent { event ->
            val key = event.nativeKeyEvent
            if (key.keyCode in setOf(KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER))
                onHoldSeek(direction, key) else false
        }
    var panel by remember { mutableStateOf<String?>(null) }
    val visibility = remember { MutableTransitionState(false) }
    var closing by remember { mutableStateOf<String?>(null) }
    var restoreTarget by remember { mutableStateOf<String?>(null) }
    val captionClock = session.subtitleClock
    val onlineSubtitles = captionClock?.candidates.orEmpty()
    var onlineSubtitleLoading by remember(session, subtitleSeason, subtitleEpisode) { mutableStateOf(false) }
    var onlineSubtitleApplyingId by remember(session, subtitleSeason, subtitleEpisode) { mutableStateOf<String?>(null) }
    var onlineSubtitleMessage by remember(title, subtitleSeason, subtitleEpisode) { mutableStateOf<String?>(null) }
    val subtitleSearchFocus = remember { FocusRequester() }
    val controlsWindowFocused = androidx.compose.ui.platform.LocalWindowInfo.current.isWindowFocused
    val episodesFocus = remember { FocusRequester() }
    val audioFocus = remember { FocusRequester() }
    val subtitleFocus = remember { FocusRequester() }
    val placed = remember(speedFocus) { mapOf("选集" to PlacedFocusRequester(episodesFocus),
        "倍速" to PlacedFocusRequester(speedFocus), "音轨" to PlacedFocusRequester(audioFocus),
        "字幕" to PlacedFocusRequester(subtitleFocus)) }
    val lifecycle = androidx.lifecycle.compose.LocalLifecycleOwner.current.lifecycle
    val lifecycleState by lifecycle.currentStateFlow.collectAsState()
    val foreground = lifecycleState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED)
    val speedOffset = with(LocalDensity.current) { IntOffset(56.dp.roundToPx(), -124.dp.roundToPx()) }
    val panelWidth = (LocalConfiguration.current.screenWidthDp * .30f).dp
    val userReduced = Preferences(context).reducedMotion
    val reduced = userReduced || android.os.Build.VERSION.SDK_INT >= 26 && !android.animation.ValueAnimator.areAnimatorsEnabled()
    fun close() {
        closing = panel
        visibility.targetState = false
        onInteraction()
    }
    LaunchedEffect(foreground) {
        if (!foreground) {
            panel = null
            closing = null
            restoreTarget = null
            visibility.targetState = false
            onPanel(false)
        }
    }
    LaunchedEffect(visibility.isIdle, visibility.currentState, closing, foreground) {
        val previous = closing
        if (previous != null && visibility.isIdle && !visibility.currentState) {
            panel = null
            closing = null
            onPanel(false)
            restoreTarget = previous
        }
    }
    LaunchedEffect(restoreTarget, controlsWindowFocused, foreground, panel) {
        val target = restoreTarget ?: return@LaunchedEffect
        if (foreground && controlsWindowFocused && panel == null) {
            placed[target]?.awaitAndRequest()
            restoreTarget = null
        }
    }
    LaunchedEffect(panel) {
        onPanel(panel != null)
    }
    DisposableEffect(Unit) { onDispose { onPanel(false) } }
    fun open(name: String) {
        closing = null
        restoreTarget = null
        panel = name
        visibility.targetState = true
        onPanel(true)
        onInteraction()
    }
    fun clock(ms: Long): String {
        val seconds = (ms.coerceAtLeast(0) / 1000)
        return if (seconds >= 3600) "%d:%02d:%02d".format(seconds / 3600, seconds / 60 % 60, seconds % 60)
            else "%02d:%02d".format(seconds / 60, seconds % 60)
    }
    Box(Modifier.fillMaxSize().padding(horizontal = 40.dp, vertical = 24.dp)) {
        // Text floats on the image: no heavy full-width title scrim.
        Row(Modifier.align(Alignment.TopCenter).fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically) {
            val episodeLabel = remember(title, subtitleSeason, subtitleEpisode) {
                SubtitleEpisode.suffix(title, subtitleSeason, subtitleEpisode)
            }
            // Reserve room for the coordinate even if the title must ellipsize.
            Row(Modifier.widthIn(max = 520.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(title, color = Color.White, fontSize = 20.sp, maxLines = 1,
                    overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false).testTag("player-title"))
                if (episodeLabel.isNotEmpty()) Text(episodeLabel, color = Color.White, fontSize = 20.sp,
                    maxLines = 1, modifier = Modifier.padding(start = 12.dp).testTag("player-episode-coordinate"))
            }
            val decoded = player.videoSize
            if (specsReady && decoded.width > 0 && decoded.height > 0) {
                Text("  " + PlayerQualityLabel.fromSize(decoded.width, decoded.height), color = Color.White,
                    modifier = Modifier.testTag("player-decoded-quality"))
                // Playback chrome only shows the title and decoded resolution;
                // HDR/Dolby capability stays available in internal diagnostics.
            }

        }
        Column(Modifier.align(Alignment.BottomCenter).fillMaxWidth()
            // Observe a single focus target while a D-pad move crosses children.
            // The player anchor must not reclaim focus between adjacent buttons.
            .onFocusChanged { onTransportFocus(it.hasFocus) }.focusGroup().background(Color(0x55000000))
            .padding(horizontal = 10.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(clock(position), color = Color.White, modifier = Modifier.testTag("player-position-label"))
                Text(clock(duration), color = Color.White, modifier = Modifier.testTag("player-duration-label"))
            }
            LinearProgressIndicator(progress = {
                if (duration > 0) (position.toFloat() / duration).coerceIn(0f, 1f) else 0f
            }, modifier = Modifier.fillMaxWidth().height(3.dp), color = Color.White,
                trackColor = Color(0x66555555))
            PlayerControlBar(playWhenReady, ui.speed, session.whole,
                initialFocus, speedFocus, episodesFocus, audioFocus, subtitleFocus,
                Modifier.seekButton(-1), Modifier.seekButton(1),
                onEpisodes = { onInteraction(); onEpisodes?.invoke() ?: open("选集") },
                onSpeed = { open("倍速") }, onRewind = { onSeek(-10_000) },
                onToggle = {
                    if (player.playWhenReady) session.pause() else session.play()
                    playWhenReady = player.playWhenReady
                    onInteraction()
                },
                onForward = { onSeek(10_000) }, onAudio = { open("音轨") }, onSubtitles = { open("字幕") },
                placed = placed)
        }
    }
    panel?.takeIf { foreground }?.let { name ->
        Popup(alignment = when (name) { "倍速" -> Alignment.BottomStart; "选集" -> Alignment.CenterStart; else -> Alignment.CenterEnd },
            offset = if (name == "倍速") speedOffset else IntOffset.Zero,
            onDismissRequest = ::close, properties = PopupProperties(focusable = true, dismissOnBackPress = false)) {
            BackHandler { onPanelBack(null, ::close) }
            Box(Modifier.testTag("player-menu-popup").exposeTvControlIds().onPlaybackPopupBack { onPanelBack(it, ::close) }) {
            AnimatedVisibility(visibility, enter = slideInHorizontally(tween(if (reduced) 0 else 180)) { if (name == "倍速") 0 else if (name == "选集") -it else it },
                exit = slideOutHorizontally(tween(if (reduced) 0 else 180)) { if (name == "倍速") 0 else if (name == "选集") -it else it }) {
            Surface(color = Color(0xD9111111), tonalElevation = 0.dp) {
                Column(Modifier.width(if (name == "倍速") 160.dp else panelWidth).heightIn(max = 420.dp).padding(24.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(name, color = Color.White, style = MaterialTheme.typography.titleLarge)
                        if (name == "字幕" && !session.whole) {
                            TvButton(
                                label = if (onlineSubtitleLoading) "搜索中…" else "在线搜索",
                                modifier = Modifier
                                    .focusRequester(subtitleSearchFocus)
                                    .testTag("subtitle-online-search"),
                                reduced = reduced,
                                quiet = true
                            ) {
                                if (session.subtitleEpisodeUnresolved) {
                                    onInteraction()
                                    onlineSubtitleMessage = "无法确认当前季集"
                                } else if (!onlineSubtitleLoading) {
                                    val ticket = captionClock?.manualChoice()
                                    onlineSubtitleLoading = true
                                    onlineSubtitleMessage = null
                                    onInteraction()
                                    scope.launch(Dispatchers.Main.immediate) {
                                        val found = try {
                                            OnlineSubtitleSearch.search(
                                                title = title,
                                                originalTitle = subtitleOriginalTitle,
                                                season = subtitleSeason,
                                                episode = subtitleEpisode,
                                                release = session.subtitleMatch(subtitleOriginalTitle, subtitleSeason, subtitleEpisode)
                                            )
                                        } catch (cancel: kotlinx.coroutines.CancellationException) {
                                            throw cancel
                                        } catch (failure: Exception) {
                                            RuntimeDiagnostics.record("SUBTITLES", "ONLINE_SUBTITLE_SEARCH_FAILED",
                                                level = "WARN", error = failure)
                                            emptyList()
                                        }
                                        onlineSubtitleLoading = false
                                        if (session.isClosed || captionClock == null || ticket == null ||
                                            !captionClock.current(ticket)) return@launch
                                        captionClock.candidates = found
                                        onlineSubtitleMessage = when {
                                            found.isNotEmpty() -> null
                                            subtitleEpisode != null -> "未搜到本集字幕"
                                            else -> "未搜到匹配的在线字幕"
                                        }
                                    }
                                }
                            }
                        }
                    }
                    val type = if (name == "音轨") C.TRACK_TYPE_AUDIO else C.TRACK_TYPE_TEXT
                    val activeExternalCandidateId = if (name == "字幕") captionClock?.selected else null
                    if (name == "字幕" && captionClock != null &&
                        (captionClock.selected != null || ui.subtitles.any { it.selected })) {
                        SubtitleAdjustment(captionClock)
                    }
                    val menuOptions = when (name) {
                        "音轨" -> ui.audio
                        "字幕" -> if (activeExternalCandidateId != null) ui.subtitles.map { it.copy(selected = false) }
                            else ui.subtitles
                        else -> emptyList()
                    }
                    PlayerControlMenu(
                        name = name,
                        speed = ui.speed,
                        options = menuOptions,
                        focusEnabled = visibility.targetState && closing == null,
                        onSpeed = { session.manager.setSpeed(it); close() },
                        onTrack = { group, track ->
                            if (name == "字幕") captionClock?.manualChoice()
                            if (session.manager.selectTrack(type, group, track) && name == "字幕") {
                                captionClock?.rememberTrack(group,track)
                                onlineSubtitleMessage = null
                            }
                            close()
                        },
                        headerActionFocus = if (name == "字幕" && !session.whole &&
                            activeExternalCandidateId == null && ui.subtitles.none { it.selected }) subtitleSearchFocus else null,
                        onlineSubtitles = onlineSubtitles,
                        selectedOnlineSubtitleId = activeExternalCandidateId,
                        onlineSubtitleLoading = onlineSubtitleLoading,
                        onlineSubtitleApplyingId = onlineSubtitleApplyingId,
                        onlineSubtitleMessage = onlineSubtitleMessage ?: captionClock?.restoreMessage,
                        onSelectOnlineSubtitle = if (name == "字幕" && !session.whole) { candidate: OnlineSubtitleCandidate ->
                            if (onlineSubtitleApplyingId == null && !session.isClosed && captionClock != null &&
                                candidate.selectedEpisode == subtitleEpisode && candidate.selectedSeason == subtitleSeason) {
                                onlineSubtitleMessage = null
                                onInteraction()
                                val ticket = captionClock.manualChoice()
                                onlineSubtitleApplyingId = candidate.id
                                scope.launch(Dispatchers.Main.immediate) {
                                    try {
                                        val sub = captionClock.downloaded[candidate.id]?.takeIf {
                                            runCatching { java.io.File(java.net.URI(it.uri)).isFile }.getOrDefault(false)
                                        } ?: OnlineSubtitleSearch.downloadToCache(context, candidate)
                                        if (session.isClosed || !captionClock.current(ticket)) return@launch
                                        if (sub != null && captionClock.attach(candidate.id, sub, candidate)) {
                                            captionClock.downloaded[candidate.id] = sub
                                            close()
                                        } else onlineSubtitleMessage = "该字幕无效或下载失败，请换一条重试"
                                    } catch (cancel: kotlinx.coroutines.CancellationException) {
                                        throw cancel
                                    } catch (failure: Exception) {
                                        RuntimeDiagnostics.record("SUBTITLES", "ONLINE_SUBTITLE_APPLY_FAILED",
                                            level = "WARN", error = failure)
                                        onlineSubtitleMessage = "字幕加载失败，请重试"
                                    } finally {
                                        onlineSubtitleApplyingId = null
                                    }
                                }
                            }
                        } else null
                    )
                }
            }
            }
            }
        }
    }
}
