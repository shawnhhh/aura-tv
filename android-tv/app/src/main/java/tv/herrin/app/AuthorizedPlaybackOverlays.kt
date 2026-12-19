package tv.herrin.app

import android.view.KeyEvent
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView

/**
 * Bundles AuthorizedPlaybackPanel inputs so AuthorizedPlaybackSession stays well below
 * Android 14 (API 34) ART verifier's 256-register method ceiling (prevents VerifyError).
 */
@androidx.annotation.OptIn(markerClass = [UnstableApi::class])
internal class AuthorizedPlaybackParams(
    val media: PlaybackMedia,
    val onPlayer: (ExoPlayer) -> Unit,
    val startPositionMs: Long,
    val onPlaybackProgress: (Long, Long, Boolean) -> Unit,
    val onMediaSpecDetected: (VerifiedStreamSpec) -> Unit,
    val isLive: Boolean,
    val onLiveMenu: () -> Unit,
    val focusRestoreEpoch: Int,
    val onLineSelection: (() -> Unit)?,
    val onEpisodeSelection: (() -> Unit)?,
    val onRefreshSource: (() -> Unit)?,
    val onTryOtherSource: (() -> Unit)?,
    val onFailure: (() -> Unit)?,
    val onBack: () -> Unit,
    val testDiagnostics: Boolean,
    val recoverySession: FongMiPlaybackRecovery.Session,
    val onNextEpisode: (() -> Unit)?,
    val onPreviousEpisode: (() -> Unit)?,
    val externalPanelOpen: Boolean,
    val onRetryMedia: (() -> Unit)?,
    val onRemoteBack: ((Long?, () -> Unit) -> Unit)?,
    val skipIntroMetadata: SkipIntroMetadata?,
    val subtitleOriginalTitle: String,
    val showBackExitHint: Boolean,
    val onFailureNotice: ((String) -> Unit)?
)

@androidx.annotation.OptIn(markerClass = [UnstableApi::class])
@Composable
internal fun PlaybackVideoSurface(
    player: Player,
    playback: HerrinPlayerSession,
    viewportMode: PlaybackViewportMode,
    uiEpoch: Int,
    controlsVisible: Boolean,
    isLive: Boolean,
    activePlayerView: Array<PlayerView?>,
    previewing: Boolean,
    onBackKey: (Long?) -> Unit,
    onHoldSeek: (Int, KeyEvent) -> Boolean
) {
    // A PlayerView owns its native video surface and key handlers for one
    // player. Replacing media must replace that surface too: the outgoing
    // decoder can still be detaching while Compose installs the new player.
    key(player) {
        // Track changes invalidate this subtree; the subtitle view retains authored cue geometry.
        val subtitleTracks = remember(player, uiEpoch) { player.currentTracks }
        AndroidView(
            factory = { ctx ->
                object : PlayerView(ctx) {
                    // Native PlayerView otherwise consumes the first Back to hide its controller.
                    // The shared handler closes Compose controls before leaving playback.
                    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
                        if (event.keyCode == KeyEvent.KEYCODE_BACK) {
                            if (event.action == KeyEvent.ACTION_UP && !event.isCanceled) onBackKey(event.downTime)
                            return true
                        }
                        if (event.keyCode == KeyEvent.KEYCODE_MEDIA_FAST_FORWARD ||
                            event.keyCode == KeyEvent.KEYCODE_MEDIA_REWIND) {
                            return onHoldSeek(if (event.keyCode == KeyEvent.KEYCODE_MEDIA_FAST_FORWARD) 1 else -1, event)
                        }
                        return super.dispatchKeyEvent(event)
                    }
                }.apply {
                    // One TV focus system: native view renders video and subtitles only;
                    // the Compose row below provides seek, play, tracks and a progress timeline.
                    useController = false
                    resizeMode = viewportMode.resizeMode
                    isFocusable = false
                    descendantFocusability = android.view.ViewGroup.FOCUS_BLOCK_DESCENDANTS
                    keepScreenOn = true
                    setShowBuffering(PlayerView.SHOW_BUFFERING_WHEN_PLAYING)
                    setPadding(0, 0, 0, 0)
                    PlaybackSubtitlePresentation.configure(this)
                    activePlayerView[0] = this
                }
            },
            update = {
                it.setShowBuffering(if (previewing) PlayerView.SHOW_BUFFERING_NEVER
                    else PlayerView.SHOW_BUFFERING_WHEN_PLAYING)
                it.resizeMode = viewportMode.resizeMode
                if (playback.whole) playback.bind(it) else it.player = player
                PlaybackSubtitlePresentation.avoidControls(it, subtitleTracks, controlsVisible && !isLive)
            },
            onRelease = {
                if (activePlayerView[0] === it) activePlayerView[0] = null
                playback.unbind(it)
                it.subtitleView?.setCues(emptyList())
            },
            modifier = Modifier.fillMaxSize()
        )
    }
}

@androidx.annotation.OptIn(markerClass = [UnstableApi::class])
@Composable
internal fun BoxScope.PlaybackStatusAndErrorOverlay(
    params: AuthorizedPlaybackParams,
    player: Player,
    journey: PlaybackJourneyTrace,
    errorMessage: String?,
    playbackState: Int,
    controlsVisible: Boolean,
    showVerification: Boolean,
    verificationTick: Int,
    uiEpoch: Int,
    initialControl: FocusRequester,
    retryControl: FocusRequester,
    onRetry: () -> Unit
) {
    val context = LocalContext.current
    if (params.isLive) {
        // A tiny focus anchor lets DPAD_LEFT/OK open the channel drawer while
        // the video remains edge-to-edge. No visible transport controls.
        Box(Modifier.size(1.dp).focusRequester(initialControl).focusable()
            .testTag("live-player-focus"))
        if (errorMessage != null) {
            Column(Modifier.align(Alignment.BottomCenter).padding(bottom = 42.dp)
                .background(Color(0xD9161B25), RoundedCornerShape(14.dp)).padding(16.dp)) {
                Text(if (params.testDiagnostics) errorMessage else "暂时无法播放，请重试",
                    color = Color(0xFFFFD0D0),
                    modifier = Modifier.testTag("player-error"))
                Button(onClick = onRetry, modifier = Modifier.testTag("player-retry")) {
                    Text("重试")
                }
            }
        }
    } else if ((params.testDiagnostics && showVerification) || errorMessage != null ||
        (controlsVisible && playbackState == Player.STATE_ENDED)) {
        // No permanent top-left text or buttons over the video.
        // Diagnostics appear only when deliberately opened from the
        // bottom control row; genuine playback errors remain actionable.
        Column(Modifier.align(Alignment.Center).fillMaxWidth(0.72f)
            .background(Color(0xDD101722), RoundedCornerShape(14.dp))
            .padding(22.dp), verticalArrangement = Arrangement.spacedBy(9.dp)) {
            if (params.testDiagnostics && showVerification) {
                val _observeVerification = verificationTick + uiEpoch
                val counters = (player as? ExoPlayer)?.videoDecoderCounters
                Text(PlaybackAcceptance.summary(player.playbackState,
                    counters?.renderedOutputBufferCount ?: 0,
                    counters?.droppedBufferCount ?: 0,
                    player.videoSize.width, player.videoSize.height,
                    PlaybackTransport.options(player, C.TRACK_TYPE_AUDIO).size,
                    PlaybackTransport.options(player, C.TRACK_TYPE_TEXT).size,
                    errorMessage), color = Color(0xFFDBE8F9),
                    modifier = Modifier.testTag("player-verification-status"))
                Text(journey.summary(android.os.SystemClock.elapsedRealtime()),
                    color = Color(0xFFDCE7FC),
                    modifier = Modifier.testTag("player-journey-status"))
                Text("阶段状态仅反映 Media3 的运行证据；不等同于 TCL 面板 HDR 或杜比音效实际输出。",
                    color = Color(0xFFADBBD0))
                Text("这是解码器出帧与丢帧计数，不代表电视面板刷新率或界面帧率。",
                    color = Color(0xFFADBBD0))
            }
            if (errorMessage != null) {
                Text(if (params.testDiagnostics) errorMessage else "暂时无法播放，请重试或选择其他线路",
                    color = Color(0xFFFFD0D0), modifier = Modifier.testTag("player-error"))
                if (params.testDiagnostics) Button(onClick = {
                    val clipboard = context.getSystemService(
                        android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                    clipboard.setPrimaryClip(android.content.ClipData.newPlainText(
                        "Herrin 播放诊断", errorMessage + "\n" +
                            HerrinPlaybackDiagnosticJournal.export()))
                }, modifier = Modifier.testTag("player-copy-diagnostics")) {
                    Text("复制详细诊断日志")
                }
                Button(onClick = onRetry,
                    modifier = Modifier.focusRequester(retryControl)
                        .testTag("player-retry")) { Text("重试播放") }
                // A stale signed CDN URL or a dead Spider session cannot be
                // repaired by Media3 retrying that *same* URI. Invoke the
                // source's original playerContent again only on explicit tap.
                params.onRefreshSource?.let { refresh ->
                    Button(onClick = { params.recoverySession.userRetry(); refresh() },
                        modifier = Modifier.testTag("player-refresh-source")) {
                        Text("重新解析播放地址")
                    }
                }
                params.onTryOtherSource?.let { tryAnother ->
                    Button(onClick = tryAnother,
                        modifier = Modifier.testTag("player-try-other-source")) {
                        Text("查找其他片源")
                    }
                }
                // Network errors are often source-specific, not decoder bugs.
                // Offer the original user's actual lines/episodes without
                // forcing another failed retry on the same URL.
                if (params.onLineSelection != null || params.onEpisodeSelection != null) {
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        if (params.onLineSelection != null) Button(onClick = params.onLineSelection,
                            modifier = Modifier.testTag("player-error-change-line")) {
                            Text("切换线路")
                        }
                        if (params.onEpisodeSelection != null) Button(onClick = params.onEpisodeSelection,
                            modifier = Modifier.testTag("player-error-change-episode")) {
                            Text("选集")
                        }
                    }
                }
            } else if (playbackState == Player.STATE_ENDED) {
                Text("播放结束 · 可返回详情选择其他集数", color = Color(0xFFCFD7E4))
            }
        }
    }
}

@androidx.annotation.OptIn(markerClass = [UnstableApi::class])
@Composable
internal fun BoxScope.PlaybackDiagnosticsTransportOverlay(
    params: AuthorizedPlaybackParams,
    playback: HerrinPlayerSession,
    player: Player,
    controlState: PlayerControlState,
    viewportMode: PlaybackViewportMode,
    danmaku: MutableState<DanmakuSettings>,
    shownPosition: Long,
    shownDuration: Long,
    advancedControlsVisible: Boolean,
    showVerification: Boolean,
    initialControl: FocusRequester,
    selectionControl: FocusRequester,
    moreControl: FocusRequester,
    onTransportFocused: (Boolean) -> Unit,
    onMainRowFocused: (Boolean) -> Unit,
    onApplySeek: (Long) -> Unit,
    onToggleAdvanced: () -> Unit,
    onToggleVerification: () -> Unit,
    onUiChanged: () -> Unit
) {
    val audios = controlState.audio
    val captions = controlState.subtitles
    val percent = if (shownDuration > 0L)
        (shownPosition.toDouble() / shownDuration.toDouble()).toFloat().coerceIn(0f, 1f)
    else 0f
    fun elapsed(ms: Long): String {
        val seconds = (ms / 1000L).coerceAtLeast(0L)
        return "%02d:%02d".format(seconds / 60L, seconds % 60L)
    }
    Column(
        Modifier.align(Alignment.BottomCenter).fillMaxWidth(0.78f).padding(bottom = 24.dp)
            .onFocusChanged { onTransportFocused(it.hasFocus) }
            .background(Color(0xDE151820), RoundedCornerShape(18.dp))
            .padding(horizontal = 14.dp, vertical = 9.dp),
        verticalArrangement = Arrangement.spacedBy(5.dp)
    ) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(elapsed(shownPosition), color = Color.White, modifier = Modifier.testTag("player-position-label"))
            val exo = player as? ExoPlayer
            val format = exo?.videoFormat
            if (advancedControlsVisible) {
                Text("画质：" + PlayerQualityLabel.fromDecoded(
                    player.videoSize.width, player.videoSize.height,
                    format?.frameRate ?: -1f, format?.sampleMimeType,
                    format?.colorInfo?.colorTransfer ?: -1,
                    exo?.videoDecoderCounters?.renderedOutputBufferCount ?: 0),
                    color = Color(0xFFD3E6F7), modifier = Modifier.testTag("player-quality-label"))
            }
            Text(elapsed(shownDuration), color = Color(0xFFD2D5DE), modifier = Modifier.testTag("player-duration-label"))
        }
        Box(Modifier.fillMaxWidth().height(4.dp).background(Color(0xFF434857))) {
            Box(Modifier.fillMaxWidth(percent).fillMaxHeight().background(Color.White))
        }
        Row(Modifier.fillMaxWidth().onFocusChanged {
            onMainRowFocused(it.hasFocus)
        }, horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
            verticalAlignment = Alignment.CenterVertically) {
            Button(onClick = { onApplySeek(-10_000L) },
                modifier = Modifier.testTag("transport-rewind")) { Text("−10s") }
            Button(onClick = { if (player.playWhenReady) playback.pause() else playback.play() },
                modifier = Modifier.focusRequester(initialControl).focusProperties {
                    down = if (advancedControlsVisible &&
                        (params.onLineSelection != null || params.onEpisodeSelection != null))
                        selectionControl else moreControl
                }.testTag("transport-toggle")) {
                Text(if (player.playWhenReady) "暂停" else "播放")
            }
            Button(onClick = { onApplySeek(10_000L) },
                modifier = Modifier.testTag("transport-forward")) { Text("+10s") }
            if (advancedControlsVisible) {
                Button(onClick = {
                    playback.manager.setSpeed(PlaybackTransport.nextSpeed(player.playbackParameters.speed))
                    onUiChanged()
                }, modifier = Modifier.testTag("transport-speed")) {
                    Text("倍速: ${player.playbackParameters.speed}×")
                }
                Button(
                    onClick = { if (playback.manager.cycleTrack(C.TRACK_TYPE_AUDIO)) onUiChanged() },
                    enabled = audios.size > 1, modifier = Modifier.testTag("transport-audio")
                ) { Text("音轨: " + PlaybackTransport.currentLabel(player, C.TRACK_TYPE_AUDIO)) }
                Button(
                    onClick = { if (playback.manager.cycleTrack(C.TRACK_TYPE_TEXT)) onUiChanged() },
                    enabled = captions.isNotEmpty(), modifier = Modifier.testTag("transport-subtitle")
                ) { Text("字幕: " + PlaybackTransport.currentLabel(player, C.TRACK_TYPE_TEXT)) }
            }
            Button(onClick = onToggleAdvanced, modifier = Modifier.focusRequester(moreControl)
                .testTag("transport-more")) {
                Text(if (advancedControlsVisible) "收起" else "更多")
            }
        }
        if (advancedControlsVisible && (params.onNextEpisode != null || params.onPreviousEpisode != null)) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { params.onPreviousEpisode?.invoke() }, enabled = params.onPreviousEpisode != null,
                    modifier = Modifier.testTag("transport-previous-episode")) { Text("上一集") }
                Button(onClick = { params.onNextEpisode?.invoke() }, enabled = params.onNextEpisode != null,
                    modifier = Modifier.testTag("transport-next-episode")) { Text("下一集") }
            }
        }
        if (advancedControlsVisible && (params.onLineSelection != null || params.onEpisodeSelection != null)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center) {
                params.onLineSelection?.let { select ->
                    Button(onClick = select, modifier = Modifier.focusRequester(selectionControl).testTag("transport-lines")) { Text("线路") }
                }
                params.onEpisodeSelection?.let { select ->
                    Button(onClick = select, modifier = Modifier.then(
                        if (params.onLineSelection == null) Modifier.focusRequester(selectionControl) else Modifier
                    ).testTag("transport-episodes")) { Text("选集") }
                }
            }
        }
        if (advancedControlsVisible) {
            DanmakuControls(danmaku.value, { danmaku.value = it }, sourceCount = params.media.danmakuSources.size)
            // Playback options are intentionally collapsed until requested.
            // Removed upper-left Back/Verification text never returns here.
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center,
                verticalAlignment = Alignment.CenterVertically) {
                Text("画面：" + viewportMode.label,
                    modifier = Modifier.testTag("transport-viewport-mode"))
                if (!params.isLive) Button(onClick = {
                    playback.manager.setRepeatOne(player.repeatMode != Player.REPEAT_MODE_ONE)
                    onUiChanged()
                }, modifier = Modifier.testTag("transport-repeat")) {
                    Text("单集循环：" + if (player.repeatMode == Player.REPEAT_MODE_ONE) "开" else "关")
                }
                Button(onClick = {
                    playback.manager.setSkipSilenceEnabled(!playback.skipSilenceEnabled)
                    onUiChanged()
                }, modifier = Modifier.testTag("transport-skip-silence")) {
                    Text("跳过静音：" + if (playback.skipSilenceEnabled) "开" else "关")
                }
                if (params.testDiagnostics) {
                    Button(onClick = onToggleVerification,
                        modifier = Modifier.testTag("player-verification-toggle")) {
                        Text(if (showVerification) "收起播放信息" else "播放信息")
                    }
                }
            }
        }
    }
}
