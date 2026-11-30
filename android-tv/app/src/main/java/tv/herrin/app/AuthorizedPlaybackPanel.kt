package tv.herrin.app

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.platform.testTag
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.foundation.focusable
import androidx.compose.ui.input.key.onPreviewKeyEvent
import android.view.KeyEvent
import androidx.media3.session.MediaSession
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.withFrameNanos
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.key
import kotlinx.coroutines.delay
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import androidx.media3.common.Tracks

/**
 * M2: real Android TV playback for an explicitly configured, licensed HTTPS test stream.
 * Does not guess episode URLs or access third-party provider streams.
 */
@androidx.annotation.OptIn(markerClass = [UnstableApi::class])
@Composable
fun AuthorizedPlaybackPanel(
    media: PlaybackMedia,
    onPlayer: (ExoPlayer) -> Unit = {},
    startPositionMs: Long = 0L,
    onPlaybackProgress: (positionMs: Long, durationMs: Long, finished: Boolean) -> Unit = { _, _, _ -> },
    onMediaSpecDetected: (VerifiedStreamSpec) -> Unit = {},
    isLive: Boolean = false,
    onLiveMenu: () -> Unit = {},
    focusRestoreEpoch: Int = 0,
    onLineSelection: (() -> Unit)? = null,
    onEpisodeSelection: (() -> Unit)? = null,
    onNextEpisode: (() -> Unit)? = null,
    onPreviousEpisode: (() -> Unit)? = null,
    /** Re-run the source's playerContent; differs from replaying a stale signed URL. */
    onRefreshSource: (() -> Unit)? = null,
    onTryOtherSource: (() -> Unit)? = null,
    onSourceExhausted: ((FongMiPlaybackRecovery.Failure, Long) -> Boolean)? = null,
    onBack: () -> Unit,
    /** Instrumentation-only diagnostics; never shown in the consumer player. */
    testDiagnostics: Boolean = false,
    /** Budget belongs to the selected episode/line, including refreshed media URLs. */
    recoverySession: FongMiPlaybackRecovery.Session = remember(media) { FongMiPlaybackRecovery.Session() },
    externalPanelOpen: Boolean = false,
    /** Private indexed media must reacquire its saved connection, not replay a signed CDN URL. */
    onRetryMedia: (() -> Unit)? = null,
    onRemoteBack: ((Long?, () -> Unit) -> Unit)? = null
) {
    // A media replacement owns a fresh composition, including callbacks,
    // effects, focus nodes and native surfaces. No outgoing resource can be
    // retained in a slot that now represents another episode or line.
    key(media.kernelPlayback?.session ?: media) {
        AuthorizedPlaybackSession(media, onPlayer, startPositionMs, onPlaybackProgress,
            onMediaSpecDetected, isLive, onLiveMenu, focusRestoreEpoch,
            onLineSelection, onEpisodeSelection, onRefreshSource, onTryOtherSource, onSourceExhausted, onBack,
            testDiagnostics, recoverySession, onNextEpisode, onPreviousEpisode, externalPanelOpen, onRetryMedia, onRemoteBack)
    }
}

@androidx.annotation.OptIn(markerClass = [UnstableApi::class])
@Composable
private fun AuthorizedPlaybackSession(
    media: PlaybackMedia,
    onPlayer: (ExoPlayer) -> Unit,
    startPositionMs: Long,
    onPlaybackProgress: (Long, Long, Boolean) -> Unit,
    onMediaSpecDetected: (VerifiedStreamSpec) -> Unit,
    isLive: Boolean,
    onLiveMenu: () -> Unit,
    focusRestoreEpoch: Int,
    onLineSelection: (() -> Unit)?,
    onEpisodeSelection: (() -> Unit)?,
    onRefreshSource: (() -> Unit)?,
    onTryOtherSource: (() -> Unit)?,
    onSourceExhausted: ((FongMiPlaybackRecovery.Failure, Long) -> Boolean)?,
    onBack: () -> Unit,
    testDiagnostics: Boolean,
    recoverySession: FongMiPlaybackRecovery.Session,
    onNextEpisode: (() -> Unit)?,
    onPreviousEpisode: (() -> Unit)?,
    externalPanelOpen: Boolean,
    onRetryMedia: (() -> Unit)?,
    onRemoteBack: ((Long?, () -> Unit) -> Unit)?
) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val viewportMode = PlaybackViewportMode.FIT
    val danmaku = rememberDanmakuSettings()
    var errorMessage by remember(media) { mutableStateOf<String?>(null) }
    var playbackState by remember(media) { mutableIntStateOf(Player.STATE_IDLE) }
    var uiEpoch by remember(media) { mutableIntStateOf(0) }
    var frameSinceSelection by remember(media) { mutableStateOf(false) }
    var kernelSelectedEpisode by remember(media) { mutableStateOf<String?>(null) }
    val metricToken = remember(media) { DetailPlaybackMetrics.timeline.token() }
    var activeVariant by remember(media) { mutableIntStateOf(0) }
    var shownPosition by remember(media.uri, media.headers, media.subtitles) { mutableLongStateOf(0L) }
    var shownDuration by remember(media.uri, media.headers, media.subtitles) { mutableLongStateOf(0L) }
    var showVerification by remember { mutableStateOf(false) }
    LaunchedEffect(errorMessage) {
        errorMessage?.let { android.util.Log.w("HerrinPlaybackFailure", it) }
    }
    var kernelPanelOpen by remember { mutableStateOf(false) }
    var kernelRemoteHeld by remember { mutableStateOf(false) }
    var verificationTick by remember { mutableIntStateOf(0) }
    val initialControl = remember { FocusRequester() }
    val retryControl = remember { FocusRequester() }
    val selectionControl = remember { FocusRequester() }
    val moreControl = remember { FocusRequester() }
    val playerRootFocus = remember { FocusRequester() }
    var controlsVisible by remember(media) { mutableStateOf(true) }
    // Playback starts with a small, unintrusive remote-first control strip.
    // The isolated debug activity keeps full controls visible for legacy E2E.
    var advancedControlsVisible by remember(media) { mutableStateOf(testDiagnostics) }
    var transportFocused by remember { mutableStateOf(false) }
    // UP closes the overlay only from the main seek/play row. On expanded
    // settings rows UP must navigate to the previous row, not discard setup.
    var mainTransportRowFocused by remember { mutableStateOf(false) }
    var playerRootFocused by remember { mutableStateOf(false) }
    var controlsInteractionEpoch by remember { mutableIntStateOf(0) }
    var focusControlsEpoch by remember { mutableIntStateOf(0) }
    LaunchedEffect(media) { DetailPlaybackMetrics.timeline.mediaReady(metricToken) }
    val remoteHoldSeek = remember(media) { RemoteHoldSeek() }
    var seekKeyCode by remember(media) { mutableIntStateOf(KeyEvent.KEYCODE_UNKNOWN) }
    var seekPreview by remember(media) { mutableStateOf<Long?>(null) }
    var seekGestureEpoch by remember(media) { mutableIntStateOf(0) }
    var resumeAfterSeek by remember(media) { mutableStateOf<(() -> Unit)?>(null) }
    fun discardHoldSeek() {
        remoteHoldSeek.reset(); seekPreview = null; kernelRemoteHeld = false; seekGestureEpoch++
        seekKeyCode = KeyEvent.KEYCODE_UNKNOWN
        resumeAfterSeek = null
    }
    fun resetHoldSeek() {
        val resume = resumeAfterSeek
        discardHoldSeek()
        resume?.invoke()
    }
    LaunchedEffect(remoteHoldSeek, seekGestureEpoch) {
        val owner = seekGestureEpoch
        while (remoteHoldSeek.isLongPress && owner == seekGestureEpoch) {
            withFrameNanos { }
            if (remoteHoldSeek.isLongPress && owner == seekGestureEpoch)
                seekPreview = remoteHoldSeek.preview(android.os.SystemClock.uptimeMillis())
        }
    }
    val windowFocused = androidx.compose.ui.platform.LocalWindowInfo.current.isWindowFocused
    LaunchedEffect(kernelPanelOpen, externalPanelOpen, playbackState, windowFocused) {
        if (!windowFocused || kernelPanelOpen || externalPanelOpen || playbackState == Player.STATE_ENDED)
            resetHoldSeek()
    }
    // Keep updates within one media session, while retaining the old session's
    // callbacks until its DisposableEffect has persisted and released its player.
    // A single shared State would route old onDispose progress into the new episode.
    val recoveryScope = rememberCoroutineScope()
    var pendingRecovery by remember { mutableStateOf<Job?>(null) }
    val latestRefreshSource by rememberUpdatedState(onRefreshSource)
    val latestSourceExhausted by rememberUpdatedState(onSourceExhausted)
    val latestProgressCallback by rememberUpdatedState(onPlaybackProgress)
    val latestMediaSpecCallback by rememberUpdatedState(onMediaSpecDetected)
    val retries = remember(media, isLive) {
        PlaybackFormatRetry.Session(media.uri, media.alternateUris, media.declaredMime,
            allowNotFoundFallback = (isLive && media.headers.isEmpty()) ||
                media.safeNotFoundFallback)
    }
    val candidates = retries.candidates
    val journey = remember(media) { PlaybackJourneyTrace() }
    val playback = remember(media.kernelPlayback?.session ?: media, context, lifecycle) {
        HerrinPlayerSession(context, media, persistTrackPreferences = !testDiagnostics)
    }
    var kernelFirstFrame by remember(playback) { mutableStateOf(false) }
    val displayPlayer = remember(playback) { mutableStateOf(playback.player) }
    var currentMediaSession by remember(playback) { mutableStateOf<MediaSession?>(null) }
    val decoderEvidence = remember(playback) { PlaybackDecoderEvidence() }
    val player = remember(playback, displayPlayer.value) {
        journey.begin(0, candidates.size, android.os.SystemClock.elapsedRealtime())
        displayPlayer.value.apply {
            val events = object : Player.Listener {
                override fun onPlaybackParametersChanged(playbackParameters: androidx.media3.common.PlaybackParameters) {
                    uiEpoch++
                }
                override fun onTracksChanged(tracks: Tracks) {
                    journey.onTracks(
                        tracks.groups.any { group -> group.type == C.TRACK_TYPE_VIDEO &&
                            (0 until group.length).any { group.isTrackSelected(it) } },
                        tracks.groups.any { group -> group.type == C.TRACK_TYPE_AUDIO &&
                            (0 until group.length).any { group.isTrackSelected(it) } })
                    uiEpoch++
                }
                override fun onVideoSizeChanged(videoSize: androidx.media3.common.VideoSize) {
                    if (videoSize.width > 0 && videoSize.height > 0)
                        HerrinPlaybackDiagnosticJournal.record("MEDIA3", "DECODED_VIDEO_SIZE",
                            "WIDTH=${videoSize.width} HEIGHT=${videoSize.height}")
                    uiEpoch++
                }
                override fun onRenderedFirstFrame() {
                    if (!playback.whole || kernelSelectedEpisode == media.kernelPlayback?.episode) {
                        frameSinceSelection = true
                        DetailPlaybackMetrics.timeline.firstFrame(metricToken)
                    }
                    uiEpoch++
                }
                override fun onIsPlayingChanged(isPlaying: Boolean) { uiEpoch++ }
                override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                    journey.onPlayWhenReady(playWhenReady, android.os.SystemClock.elapsedRealtime())
                    uiEpoch++
                }
                override fun onPlaybackStateChanged(state: Int) {
                    playbackState = state
                    journey.onState(state, android.os.SystemClock.elapsedRealtime())
                    uiEpoch++
                }
                override fun onPlayerError(error: PlaybackException) {
                    if (isReleased || pendingRecovery?.isActive == true) return
                    if (playback.whole) {
                        errorMessage = "原版内核播放失败；可重新解析、切集或返回详情"
                        return
                    }
                    pendingRecovery?.cancel()
                    recoverySession.cancelPending()
                    val httpStatus = PlaybackFailureHints.safeHttpStatus(
                        PlaybackFailureHints.causes(error)
                            .filterIsInstance<HttpDataSource.InvalidResponseCodeException>()
                            .firstOrNull()?.responseCode)
                    journey.onFailure(PlaybackFailureHints.category(error.errorCodeName, httpStatus))
                    val failedUrl = PlaybackFailureHints.causes(error)
                        .filterIsInstance<HttpDataSource.HttpDataSourceException>()
                        .firstOrNull()?.dataSpec?.uri?.toString() ?: retries.current.uri
                    val failure = FongMiPlaybackRecovery.classify(error.errorCodeName,
                        httpStatus, error, failedUrl)
                    val decoderDiagnostic = (this@apply as? ExoPlayer)?.let { decoderEvidence.report(it, error) }
                    if (decoderDiagnostic != null) android.util.Log.i("HerrinDecoderEvidence", decoderDiagnostic)
                    val diagnostic = PlaybackErrorReport.media(error.errorCodeName,
                        error.errorCode, httpStatus, error, failedUrl, activeVariant + 1, candidates.size) +
                        (decoderDiagnostic?.let { "\n$it" } ?: "")
                    HerrinPlaybackDiagnosticJournal.record("MEDIA3", "PLAYBACK_ERROR",
                        "CODE=${error.errorCode}")
                    // FongMi source fallback: a server-side 5xx on one explicitly
                    // authorized URL need not consume two delayed retries while a
                    // separately provided healthy media URL is available. Switch
                    // synchronously before scheduling the per-source retry budget.
                    // This is NEVER allowed for HTTP 401/403/429 denials.
                    // A missing live M3U channel (404/410) is not a valid
                    // reason to ignore a user-authorized TVBox backup. Only
                    // header-free live choices may cross source origins; 401,
                    // 403 and 429 still stop automatic retries.
                    val liveNotFoundBackup = ((isLive && media.headers.isEmpty()) ||
                        media.safeNotFoundFallback) && httpStatus in setOf(404, 410)
                    val failover = if (liveNotFoundBackup ||
                        FongMiPlaybackRecovery.preferAuthorizedAlternate(
                            httpStatus, retries.current.candidateIndex < candidates.lastIndex))
                        retries.next(error.errorCode, httpStatus) else null
                    if (failover != null && recoverySession.replaceMedia()) {
                        val resume = currentPosition.coerceAtLeast(0L)
                        activeVariant = failover.candidateIndex
                        journey.begin(failover.candidateIndex, candidates.size,
                            android.os.SystemClock.elapsedRealtime(),
                            videoDecoderCounters?.renderedOutputBufferCount ?: 0)
                        errorMessage = null
                        android.util.Log.i("HerrinRecovery",
                            "action=authorized-alternate http=5xx index=${failover.candidateIndex}")
                        playback.start(failover.uri, failover.mime,
                            if (!isLive && resume > 0L) resume else C.TIME_UNSET)
                        return
                    }
                    val plan = recoverySession.next(failure, latestRefreshSource != null, isLive)
                    if (plan != null) {
                        pendingRecovery?.cancel()
                        val resumePosition = currentPosition.coerceAtLeast(0L)
                        pendingRecovery = recoveryScope.launch {
                            delay(plan.delayMs)
                            if (!recoverySession.isCurrent(plan) || isReleased) return@launch
                            pendingRecovery = null
                            when (plan.action) {
                                FongMiPlaybackRecovery.Action.REFRESH_SOURCE -> {
                                    latestProgressCallback(resumePosition,
                                        duration.takeIf { it != C.TIME_UNSET && it > 0L } ?: 0L, false)
                                    latestRefreshSource?.invoke()
                                }
                                FongMiPlaybackRecovery.Action.SEEK_LIVE -> {
                                    playback.start(retries.current.uri, retries.current.mime)
                                }
                                FongMiPlaybackRecovery.Action.RETRY_MEDIA -> {
                                    // After a fatal Media3 source error, prepare() alone
                                    // may leave the failed period/loadable attached.
                                    // Reinstall the SAME authorized media candidate and
                                    // MIME before preparing so the next HTTP GET is real;
                                    // retain the original per-source headers and seek.
                                    val current = retries.current
                                    playback.start(current.uri, current.mime,
                                        if (!isLive && resumePosition > 0L) resumePosition else C.TIME_UNSET)
                                }
                            }
                        }
                        errorMessage = null
                        return
                    }
                    val next = if (failure.kind !in setOf(FongMiPlaybackRecovery.Kind.AUTHENTICATION,
                            FongMiPlaybackRecovery.Kind.NETWORK_POLICY,
                            FongMiPlaybackRecovery.Kind.PROXY_CONNECTION))
                        retries.next(error.errorCode, httpStatus) else null
                    if (next != null && recoverySession.replaceMedia()) {
                        // Retry only the exact provider-supplied URLs. The session owns
                        // both the per-address MIME and a finite monotonic retry budget.
                        val recoveryPositionMs = currentPosition.coerceAtLeast(0L)
                        activeVariant = next.candidateIndex
                        journey.begin(next.candidateIndex, candidates.size,
                            android.os.SystemClock.elapsedRealtime(),
                            videoDecoderCounters?.renderedOutputBufferCount ?: 0)
                        errorMessage = null
                        playback.start(next.uri, next.mime,
                            if (!isLive && recoveryPositionMs > 0L) recoveryPositionMs else C.TIME_UNSET)
                    } else {
                        val position = currentPosition.coerceAtLeast(0L)
                        latestProgressCallback(position,
                            duration.takeIf { it != C.TIME_UNSET && it > 0 } ?: 0L, false)
                        if (!isLive && latestSourceExhausted?.invoke(failure, position) == true) {
                            playback.manager.stop()
                            errorMessage = null
                        } else errorMessage = diagnostic
                    }
                }
            }
            addListener(events)
            if (!playback.whole) playback.manager.onTimeout = events::onPlayerError
        }
    }
    DisposableEffect(player) {
        val exo = player as? ExoPlayer
        exo?.addAnalyticsListener(decoderEvidence)
        onDispose { exo?.removeAnalyticsListener(decoderEvidence) }
    }
    fun reportProgress() {
        val duration = player.duration.takeIf { it != C.TIME_UNSET && it > 0L } ?: 0L
        latestProgressCallback(player.currentPosition.coerceAtLeast(0L), duration,
            player.playbackState == Player.STATE_ENDED)
    }
    val latestNextEpisode by rememberUpdatedState(onNextEpisode)
    var endHandled by remember(player) { mutableStateOf(false) }
    LaunchedEffect(player, playbackState) {
        if (playbackState == Player.STATE_ENDED && !endHandled) {
            endHandled = true
            reportProgress()
            if (!isLive && !playback.whole) latestNextEpisode?.invoke()
        }
    }
    fun retryPlayback() {
        pendingRecovery?.cancel()
        recoverySession.userRetry()
        if(onRetryMedia != null) {
            reportProgress()
            playback.manager.stop()
            onRetryMedia()
            return
        }
        val resumePosition = player.currentPosition.coerceAtLeast(0L)
        val first = retries.restart()
        journey.clearPreviousFailure()
        journey.begin(first.candidateIndex, candidates.size,
            android.os.SystemClock.elapsedRealtime(),
            player.videoDecoderCounters?.renderedOutputBufferCount ?: 0)
        activeVariant = first.candidateIndex
        errorMessage = null
        playback.start(first.uri, first.mime,
            if (!isLive && resumePosition > 0L) resumePosition else C.TIME_UNSET)
    }
    LaunchedEffect(player) {
        var tick = 0
        var sustained = false
        val initialPosition = player.currentPosition
        while (true) {
            delay(500)
            playback.snapshot()
            journey.onFrames(player.videoDecoderCounters?.renderedOutputBufferCount ?: 0,
                android.os.SystemClock.elapsedRealtime())
            shownPosition = player.currentPosition.coerceAtLeast(0L)
            shownDuration = player.duration.takeIf { it != C.TIME_UNSET && it > 0L } ?: 0L
            tick++
            if (!sustained && player.isPlaying && shownPosition > initialPosition + 1_000 &&
                (player.videoDecoderCounters?.renderedOutputBufferCount ?: 0) > 3) {
                sustained = true
                HerrinPlaybackDiagnosticJournal.record("MEDIA3", "SUSTAINED_PLAYBACK", "POSITION_MS=${shownPosition.coerceAtMost(99999)}", media.diagnosticSessionId)
            }
            if (tick % 5 == 0 &&
                (player.playbackState == Player.STATE_READY || player.playbackState == Player.STATE_ENDED))
                reportProgress()
        }
    }
    // No network probes on the detail screen. Read only selected Media3 formats
    // after the player itself has opened the exact user-selected source.
    LaunchedEffect(player, uiEpoch) {
        fun selected(type: Int): SelectedTrackEvidence? = player.currentTracks.groups
            .asSequence().filter { it.type == type }.flatMap { group ->
                (0 until group.length).asSequence().filter { group.isTrackSelected(it) }
                    .map { group.getTrackFormat(it) }
            }.firstOrNull()?.let { format ->
                SelectedTrackEvidence(format.sampleMimeType, format.width, format.height,
                    format.colorInfo?.colorTransfer ?: -1)
            }
        val observed = MediaQuality.verified(selected(C.TRACK_TYPE_VIDEO), selected(C.TRACK_TYPE_AUDIO))
        if (observed.isKnown) latestMediaSpecCallback(observed)
    }
    LaunchedEffect(player, showVerification) {
        while (showVerification) {
            verificationTick++
            delay(1_000)
        }
    }
    // Closing a live channel drawer removes its focused node. Restore the
    // player anchor so the very next Left/OK opens the menu without a dead press.
    LaunchedEffect(player, focusRestoreEpoch) {
        if (isLive) initialControl.requestFocus() else playerRootFocus.requestFocus()
    }
    // Only an explicit remote request may move focus into the controls.
    // Visibility/error recomposition alone must not steal focus during seeking.
    LaunchedEffect(focusControlsEpoch) {
        // Focus targets are Compose controls; they do NOT depend on the video
        // decoder producing its first frame. A buffering film must not trap
        // the remote on an unfocusable black screen.
        when (PlayerRemoteFocusPolicy.destination(
            live = isLive, requested = focusControlsEpoch > 0,
            controlsVisible = controlsVisible, errorVisible = errorMessage != null
        )) {
            PlayerRemoteFocusPolicy.Destination.TRANSPORT ->
                runCatching { initialControl.requestFocus() }
            PlayerRemoteFocusPolicy.Destination.RETRY ->
                runCatching { retryControl.requestFocus() }
            PlayerRemoteFocusPolicy.Destination.NONE -> Unit
        }
    }
    LaunchedEffect(player, controlsVisible, player.playbackState, controlsInteractionEpoch, player.isPlaying, errorMessage, showVerification, kernelPanelOpen, kernelRemoteHeld, externalPanelOpen) {
        // A focused button must not pin the overlay forever. Any remote key restarts
        // this timer; while paused the controls remain available for resuming.
        if (!isLive && controlsVisible && player.isPlaying &&
            player.playbackState == Player.STATE_READY && !showVerification && !kernelPanelOpen && !externalPanelOpen && !kernelRemoteHeld && errorMessage == null) {
            // Compact controls clear quickly so they do not obstruct film.
            // An explicitly expanded TV settings sheet gets more time.
            delay(if (testDiagnostics && advancedControlsVisible) 8_000 else 4_000)
            controlsVisible = false
            if (!testDiagnostics) advancedControlsVisible = false
            playerRootFocus.requestFocus()
        }
    }
    var wasExternalPanelOpen by remember { mutableStateOf(false) }
    LaunchedEffect(externalPanelOpen) {
        if (!externalPanelOpen && wasExternalPanelOpen && !isLive) {
            controlsVisible = true; controlsInteractionEpoch++; focusControlsEpoch++
        }
        wasExternalPanelOpen = externalPanelOpen
    }
    val latestReportProgress by rememberUpdatedState({ reportProgress() })
    DisposableEffect(if (playback.whole) playback else player, lifecycle) {
        // Compose/Activity transitions can briefly overlap outgoing and incoming
        // players. Media3's default empty ID is process-global and rejects that
        // valid handoff; each player owns a distinct, credential-free session ID.
        val session = MediaSession.Builder(context, player)
            .setId("herrin-${java.util.UUID.randomUUID()}").build()
        if (playback.whole) currentMediaSession = session
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) {
                discardHoldSeek()
                pendingRecovery?.cancel()
                recoverySession.cancelPending()
                reportProgress()
                playback.pause()
            }
        }
        lifecycle.addObserver(observer)
        // Start only after this composition has committed and the outgoing
        // effect has released its session. Starting inside remember overlaps
        // prepare/play with the previous player's teardown during inline swaps.
        if (!playback.whole) playback.start(candidates.first(),
            PlaybackFormatRetry.candidateMime(candidates.first(), 0, media.declaredMime),
            if (startPositionMs > 0L) startPositionMs.coerceAtMost(12L * 60L * 60_000L) else C.TIME_UNSET)
        onDispose {
            discardHoldSeek()
            pendingRecovery?.cancel()
            recoverySession.cancelPending()
            latestReportProgress()
            lifecycle.removeObserver(observer)
            session.release()
            if (currentMediaSession === session) currentMediaSession = null
            playback.close()
        }
    }
    // Publish the player from the committed composition, after remember/dispose
    // callbacks. A transition must never leave an observer holding a player
    // created by an outgoing or abandoned composition.
    SideEffect {
        (player as? ExoPlayer)?.let(onPlayer)
        if (playback.whole) currentMediaSession?.setPlayer(player)
    }
    LaunchedEffect(playback, media.kernelPlayback, if (playback.whole) media.diagnosticSessionId else null) {
        if (playback.whole) {
            var frameRequest: Long? = null
            playback.observe { state ->
                if (!playback.isClosed && state.phase() in setOf(tv.herrin.kernel.Kernel.Phase.RESOLVING,
                    tv.herrin.kernel.Kernel.Phase.BUFFERING, tv.herrin.kernel.Kernel.Phase.PLAYING,
                    tv.herrin.kernel.Kernel.Phase.PAUSED)) displayPlayer.value = playback.player
                kernelSelectedEpisode = state.selectedEpisodeHandle()
                val belongsToSelection = kernelSelectedEpisode == media.kernelPlayback?.episode
                if (belongsToSelection && !state.renderedFirstFrame()) frameRequest = state.request()
                kernelFirstFrame = belongsToSelection && state.renderedFirstFrame() && frameRequest == state.request()
                if (kernelFirstFrame) DetailPlaybackMetrics.timeline.firstFrame(metricToken)
                uiEpoch++
                if (state.phase() == tv.herrin.kernel.Kernel.Phase.ERROR)
                    errorMessage = "原版内核播放失败；可重新解析、切集或返回详情"
            }
            playback.select(media, if (startPositionMs > 0) startPositionMs else C.TIME_UNSET)?.whenComplete { _, failure ->
                if (failure != null && !playback.isClosed)
                    errorMessage = "原版内核请求失败；请返回详情重新选择"
            }
        }
    }
    val backGate = remember(playback) { PlaybackBackGate() }
    fun requestBack(source: String, physicalKey: Long? = null, closePanel: (() -> Unit)? = null) {
        if (playback.isClosed) return
        if (onRemoteBack != null) {
            resetHoldSeek()
            onRemoteBack(physicalKey, closePanel ?: {
                when {
                    showVerification -> showVerification = false
                    controlsVisible -> {
                        controlsVisible = false
                        playerRootFocus.requestFocus()
                    }
                }
            })
            return
        }
        if (!backGate.accept(physicalKey, android.os.SystemClock.uptimeMillis())) return
        if (closePanel != null) { closePanel(); return }
        android.util.Log.i("HerrinPlayerBack",
            "source=$source focus=${context.javaClass.simpleName} released=${playback.isClosed}")
        onBack()
    }
    fun applyRemoteSeek(deltaMs: Long) {
        // Reflect the actual committed target immediately in the seek bar.
        // Player timeline updates can otherwise lag the remote by one second.
        shownPosition = playback.manager.seekBy(deltaMs)
        if (!isLive) controlsVisible = true
        controlsInteractionEpoch++
    }
    fun holdSeek(direction: Int, key: KeyEvent): Boolean {
        if (!player.isCommandAvailable(Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM)) { resetHoldSeek(); return true }
        when (key.action) {
            KeyEvent.ACTION_DOWN -> {
                if (key.repeatCount == 0 && seekKeyCode != key.keyCode) {
                    if (remoteHoldSeek.isHeld) resetHoldSeek()
                    seekKeyCode = key.keyCode
                }
                if (seekKeyCode != key.keyCode) return true
                val becameHold = remoteHoldSeek.down(direction, key.repeatCount, key.eventTime,
                    player.currentPosition, player.duration, key.downTime)
                if (remoteHoldSeek.isHeld) kernelRemoteHeld = true
                if (becameHold) {
                    if (player.playWhenReady && resumeAfterSeek == null) {
                        resumeAfterSeek = { playback.play() }
                        playback.pause()
                    }
                    seekPreview = remoteHoldSeek.preview(key.eventTime)
                    seekGestureEpoch++
                }
                if (!isLive) controlsVisible = true
            }
            KeyEvent.ACTION_UP -> {
                if (seekKeyCode != key.keyCode || !remoteHoldSeek.owns(direction)) return true
                if (key.isCanceled) { resetHoldSeek(); return true }
                // Virtual keyboard taps can deliver an UP stamped with its own
                // event time. Hardware repeats and releases keep the DOWN time.
                val downTime = key.downTime.takeUnless {
                    key.deviceId == android.view.KeyCharacterMap.VIRTUAL_KEYBOARD && it == key.eventTime
                }
                val target = remoteHoldSeek.up(direction, key.eventTime, player.currentPosition, player.duration, downTime)
                if (target == null) return true
                seekKeyCode = KeyEvent.KEYCODE_UNKNOWN
                seekPreview = null; kernelRemoteHeld = false; seekGestureEpoch++
                shownPosition = playback.manager.seekTo(target)
                controlsInteractionEpoch++
                val resume = resumeAfterSeek; resumeAfterSeek = null; resume?.invoke()
            }
        }
        return true
    }
    BackHandler { requestBack("dispatcher") }
    Box(Modifier.fillMaxSize().background(Color.Black)
        .testTag("player-root-focus")
        .focusRequester(playerRootFocus)
        .onFocusChanged { if (playerRootFocused != it.isFocused) resetHoldSeek(); playerRootFocused = it.isFocused }.focusable()
        .onPreviewKeyEvent { event ->
        val key = event.nativeKeyEvent
        if (!isLive && key.keyCode in setOf(KeyEvent.KEYCODE_DPAD_UP,
                KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_DPAD_LEFT,
                KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_DPAD_CENTER)) {
            kernelRemoteHeld = key.action == KeyEvent.ACTION_DOWN
        }
        if (key.keyCode == KeyEvent.KEYCODE_MEDIA_NEXT || key.keyCode == KeyEvent.KEYCODE_MEDIA_PREVIOUS) {
            if (key.action == KeyEvent.ACTION_DOWN && key.repeatCount == 0) {
                if (key.keyCode == KeyEvent.KEYCODE_MEDIA_NEXT) onNextEpisode?.invoke() else onPreviousEpisode?.invoke()
            }
            return@onPreviewKeyEvent true
        }
        // A held key may generate dozens of native repeat events. Avoid
        // invalidating the whole overlay on every ignored/coalesced repeat.
        if (key.action == KeyEvent.ACTION_DOWN && key.repeatCount == 0)
            controlsInteractionEpoch++
        if (key.keyCode == KeyEvent.KEYCODE_BACK) {
            if (key.action == KeyEvent.ACTION_UP && !key.isCanceled) requestBack("compose-preview", key.downTime)
            true
        } else if (!isLive && transportFocused && mainTransportRowFocused &&
            key.keyCode == KeyEvent.KEYCODE_DPAD_UP) {
            if (key.action == KeyEvent.ACTION_DOWN && key.repeatCount == 0) {
                transportFocused = false
                controlsVisible = false
                playerRootFocus.requestFocus()
            }
            true
        } else if (!isLive && playerRootFocused &&
            (key.keyCode == KeyEvent.KEYCODE_DPAD_LEFT ||
                key.keyCode == KeyEvent.KEYCODE_DPAD_RIGHT)) {
            val direction = if (key.keyCode == KeyEvent.KEYCODE_DPAD_RIGHT) 1 else -1
            holdSeek(direction, key)
        } else if (!isLive && playerRootFocused &&
            key.keyCode in setOf(KeyEvent.KEYCODE_DPAD_DOWN,
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER,
                KeyEvent.KEYCODE_NUMPAD_ENTER)) {
            if (key.action == KeyEvent.ACTION_DOWN && key.repeatCount == 0) {
                controlsVisible = true
                controlsInteractionEpoch++
                focusControlsEpoch++
            }
            true
        } else if (isLive && key.keyCode in setOf(KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_CENTER,
                KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER)) {
            if (key.action == KeyEvent.ACTION_DOWN && key.repeatCount == 0) onLiveMenu()
            true
        } else if (key.keyCode == KeyEvent.KEYCODE_MEDIA_FAST_FORWARD ||
            key.keyCode == KeyEvent.KEYCODE_MEDIA_REWIND) {
            val direction = if (key.keyCode == KeyEvent.KEYCODE_MEDIA_FAST_FORWARD) 1 else -1
            holdSeek(direction, key)
        } else if (key.keyCode in setOf(KeyEvent.KEYCODE_MEDIA_PLAY, KeyEvent.KEYCODE_MEDIA_PAUSE,
                KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)) {
            if (key.action == KeyEvent.ACTION_DOWN && key.repeatCount == 0) {
                when (key.keyCode) {
                    KeyEvent.KEYCODE_MEDIA_PLAY -> playback.play()
                    KeyEvent.KEYCODE_MEDIA_PAUSE -> playback.pause()
                    else -> if (player.playWhenReady) playback.pause() else playback.play()
                }
            }
            true
        } else false
    }) {
        // A PlayerView owns its native video surface and key handlers for one
        // player. Replacing media must replace that surface too: the outgoing
        // decoder can still be detaching while Compose installs the new player.
        key(player) {
        // Track changes invalidate this subtree; the subtitle view retains authored cue geometry.
        val subtitleTracks = remember(player, uiEpoch) { player.currentTracks }
        AndroidView(
            factory = { ctx -> object : PlayerView(ctx) {
                // Native PlayerView otherwise consumes the first Back to hide its controller.
                // The shared handler closes Compose controls before leaving playback.
                override fun dispatchKeyEvent(event: KeyEvent): Boolean {
                    if (event.keyCode == KeyEvent.KEYCODE_BACK) {
                        if (event.action == KeyEvent.ACTION_UP && !event.isCanceled) requestBack("native-player-view", event.downTime)
                        return true
                    }
                    if (event.keyCode == KeyEvent.KEYCODE_MEDIA_FAST_FORWARD ||
                        event.keyCode == KeyEvent.KEYCODE_MEDIA_REWIND) {
                        return holdSeek(if (event.keyCode == KeyEvent.KEYCODE_MEDIA_FAST_FORWARD) 1 else -1, event)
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
            } },
            update = {
                it.resizeMode = viewportMode.resizeMode
                if (playback.whole) playback.bind(it) else it.player = player
                PlaybackSubtitlePresentation.avoidControls(it, subtitleTracks, controlsVisible && !isLive)
            },
            onRelease = { playback.unbind(it); it.subtitleView?.setCues(emptyList()) },
            modifier = Modifier.fillMaxSize()
        )
        }
        if (testDiagnostics && !isLive && !playback.whole) Media3DanmakuOverlay(player, media.uri, media.danmakuSources,
            danmaku.value, Modifier.fillMaxSize())
        val hasDecodedVideo = if (playback.whole) kernelFirstFrame else (player.videoDecoderCounters?.renderedOutputBufferCount ?: 0) > 0
        if (isLive) {
            // A tiny focus anchor lets DPAD_LEFT/OK open the channel drawer while
            // the video remains edge-to-edge. No visible transport controls.
            Box(Modifier.size(1.dp).focusRequester(initialControl).focusable()
                .testTag("live-player-focus"))
            if (errorMessage != null) {
                Column(Modifier.align(Alignment.BottomCenter).padding(bottom = 42.dp)
                    .background(Color(0xD9161B25), RoundedCornerShape(14.dp)).padding(16.dp)) {
                    Text(if (testDiagnostics) errorMessage!! else "暂时无法播放，请重试",
                        color = Color(0xFFFFD0D0),
                        modifier = Modifier.testTag("player-error"))
                    Button(onClick = { retryPlayback() }, modifier = Modifier.testTag("player-retry")) {
                        Text("重试")
                    }
                }
            }
        } else if ((testDiagnostics && showVerification) || errorMessage != null ||
            (testDiagnostics && controlsVisible && activeVariant > 0 && playbackState != Player.STATE_READY) ||
            (controlsVisible && playbackState == Player.STATE_ENDED))
            // No permanent top-left text or buttons over the video.
            // Diagnostics appear only when deliberately opened from the
            // bottom control row; genuine playback errors remain actionable.
            Column(Modifier.align(Alignment.Center).fillMaxWidth(0.72f)
                .background(Color(0xDD101722), RoundedCornerShape(14.dp))
                .padding(22.dp), verticalArrangement = Arrangement.spacedBy(9.dp)) {
            if (testDiagnostics && showVerification) {
                val _observeVerification = verificationTick + uiEpoch
                val counters = player.videoDecoderCounters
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
                Text(if (testDiagnostics) errorMessage!! else "暂时无法播放，请重试或选择其他线路",
                    color = Color(0xFFFFD0D0), modifier = Modifier.testTag("player-error"))
                if (testDiagnostics) Button(onClick = {
                    val clipboard = context.getSystemService(
                        android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                    clipboard.setPrimaryClip(android.content.ClipData.newPlainText(
                        "Herrin 播放诊断", errorMessage!! + "\n" +
                            HerrinPlaybackDiagnosticJournal.export()))
                }, modifier = Modifier.testTag("player-copy-diagnostics")) {
                    Text("复制详细诊断日志")
                }
                Button(onClick = { retryPlayback() },
                    modifier = Modifier.focusRequester(retryControl)
                        .testTag("player-retry")) { Text("重试播放") }
                // A stale signed CDN URL or a dead Spider session cannot be
                // repaired by Media3 retrying that *same* URI. Invoke the
                // source's original playerContent again only on explicit tap.
                onRefreshSource?.let { refresh ->
                    Button(onClick = { recoverySession.userRetry(); refresh() },
                        modifier = Modifier.testTag("player-refresh-source")) {
                        Text("重新解析播放地址")
                    }
                }
                onTryOtherSource?.let { tryAnother ->
                    Button(onClick = tryAnother,
                        modifier = Modifier.testTag("player-try-other-source")) {
                        Text("查找其他片源")
                    }
                }
                // Network errors are often source-specific, not decoder bugs.
                // Offer the original user's actual lines/episodes without
                // forcing another failed retry on the same URL.
                if (onLineSelection != null || onEpisodeSelection != null) {
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        if (onLineSelection != null) Button(onClick = onLineSelection,
                            modifier = Modifier.testTag("player-error-change-line")) {
                            Text("切换线路")
                        }
                        if (onEpisodeSelection != null) Button(onClick = onEpisodeSelection,
                            modifier = Modifier.testTag("player-error-change-episode")) {
                            Text("选集")
                        }
                    }
                }
            } else if (testDiagnostics && activeVariant > 0 && playbackState != Player.STATE_READY) {
                Text("正在尝试备用播放地址 ${activeVariant + 1} / ${candidates.size}",
                    color = Color(0xFFCFD7E4), modifier = Modifier.testTag("player-fallback-status"))

            } else if (playbackState == Player.STATE_ENDED) {
                Text("播放结束 · 可返回详情选择其他集数", color = Color(0xFFCFD7E4))
            }
        }
        // One visible, original HERRIN transport surface; no competing native overlay.
        val controlState = remember(player, uiEpoch) { PlayerControlState.read(player) }
        val audios = controlState.audio
        val captions = controlState.subtitles
        val percent = if (shownDuration > 0L)
            (shownPosition.toDouble() / shownDuration.toDouble()).toFloat().coerceIn(0f, 1f)
            else 0f
        fun elapsed(ms: Long): String {
            val seconds = (ms / 1000L).coerceAtLeast(0L)
            return "%02d:%02d".format(seconds / 60L, seconds % 60L)
        }
        if (!isLive && !testDiagnostics && controlsVisible && errorMessage == null) KernelMinimalControls(
            playback, controlState, media.kernelPlayback?.title ?: media.displayTitle, seekPreview ?: shownPosition, shownDuration,
            initialControl, moreControl, ::applyRemoteSeek,
            { controlsInteractionEpoch++ }, { kernelPanelOpen = it; if (it) resetHoldSeek() },
            { transportFocused = it; mainTransportRowFocused = it }, onEpisodeSelection ?: onLineSelection,
            onHoldSeek = ::holdSeek, resetHoldSeek = ::resetHoldSeek,
            onPanelBack = { downTime, close -> requestBack("control-popup", downTime, close) }, specsReady = if (playback.whole) kernelFirstFrame || frameSinceSelection && kernelSelectedEpisode == media.kernelPlayback?.episode else frameSinceSelection)
        if (testDiagnostics && !playback.whole && PlayerRemoteFocusPolicy.showTransport(
                live = isLive, controlsVisible = controlsVisible,
                errorVisible = errorMessage != null)) Column(
            Modifier.align(Alignment.BottomCenter).fillMaxWidth(0.78f).padding(bottom = 24.dp)
                .onFocusChanged { transportFocused = it.hasFocus }
                .background(Color(0xDE151820), RoundedCornerShape(18.dp))
                .padding(horizontal = 14.dp, vertical = 9.dp),
            verticalArrangement = Arrangement.spacedBy(5.dp)
        ) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(elapsed(shownPosition), color = Color.White, modifier = Modifier.testTag("player-position-label"))
                val format = player.videoFormat
                if (advancedControlsVisible) {
                    Text("画质：" + PlayerQualityLabel.fromDecoded(
                        player.videoSize.width, player.videoSize.height,
                        format?.frameRate ?: -1f, format?.sampleMimeType,
                        format?.colorInfo?.colorTransfer ?: -1,
                        player.videoDecoderCounters?.renderedOutputBufferCount ?: 0),
                        color = Color(0xFFD3E6F7), modifier = Modifier.testTag("player-quality-label"))
                }
                Text(elapsed(shownDuration), color = Color(0xFFD2D5DE), modifier = Modifier.testTag("player-duration-label"))
            }
            Box(Modifier.fillMaxWidth().height(4.dp).background(Color(0xFF434857))) {
                Box(Modifier.fillMaxWidth(percent).fillMaxHeight().background(Color.White))
            }
            Row(Modifier.fillMaxWidth().onFocusChanged {
                    mainTransportRowFocused = it.hasFocus
                }, horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
                verticalAlignment = Alignment.CenterVertically) {
                Button(onClick = { applyRemoteSeek(-10_000L) },
                    modifier = Modifier.testTag("transport-rewind")) { Text("−10s") }
                Button(onClick = { if (player.playWhenReady) playback.pause() else playback.play() },
                    modifier = Modifier.focusRequester(initialControl).focusProperties {
                        down = if (advancedControlsVisible &&
                            (onLineSelection != null || onEpisodeSelection != null))
                            selectionControl else moreControl
                    }.testTag("transport-toggle")) {
                    Text(if (player.playWhenReady) "暂停" else "播放")
                }
                Button(onClick = { applyRemoteSeek(10_000L) },
                    modifier = Modifier.testTag("transport-forward")) { Text("+10s") }
                if (advancedControlsVisible) {
                    Button(onClick = {
                        playback.manager.setSpeed(PlaybackTransport.nextSpeed(player.playbackParameters.speed))
                        uiEpoch++
                    }, modifier = Modifier.testTag("transport-speed")) {
                        Text("倍速: ${player.playbackParameters.speed}×")
                    }
                    Button(
                        onClick = { if (playback.manager.cycleTrack(C.TRACK_TYPE_AUDIO)) uiEpoch++ },
                        enabled = audios.size > 1, modifier = Modifier.testTag("transport-audio")
                    ) { Text("音轨: " + PlaybackTransport.currentLabel(player, C.TRACK_TYPE_AUDIO)) }
                    Button(
                        onClick = { if (playback.manager.cycleTrack(C.TRACK_TYPE_TEXT)) uiEpoch++ },
                        enabled = captions.isNotEmpty(), modifier = Modifier.testTag("transport-subtitle")
                    ) { Text("字幕: " + PlaybackTransport.currentLabel(player, C.TRACK_TYPE_TEXT)) }
                }
                Button(onClick = {
                    advancedControlsVisible = !advancedControlsVisible
                    controlsInteractionEpoch++
                }, modifier = Modifier.focusRequester(moreControl)
                    .testTag("transport-more")) {
                    Text(if (advancedControlsVisible) "收起" else "更多")
                }
            }
            if (advancedControlsVisible && (onNextEpisode != null || onPreviousEpisode != null)) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = { onPreviousEpisode?.invoke() }, enabled = onPreviousEpisode != null,
                        modifier = Modifier.testTag("transport-previous-episode")) { Text("上一集") }
                    Button(onClick = { onNextEpisode?.invoke() }, enabled = onNextEpisode != null,
                        modifier = Modifier.testTag("transport-next-episode")) { Text("下一集") }
                }
            }
            if (advancedControlsVisible && (onLineSelection != null || onEpisodeSelection != null)) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center) {
                    onLineSelection?.let { select ->
                        Button(onClick = select, modifier = Modifier.focusRequester(selectionControl).testTag("transport-lines")) { Text("线路") }
                    }
                    onEpisodeSelection?.let { select ->
                        Button(onClick = select, modifier = Modifier.then(
                            if (onLineSelection == null) Modifier.focusRequester(selectionControl) else Modifier
                        ).testTag("transport-episodes")) { Text("选集") }
                    }
                }
            }
            if (advancedControlsVisible) {
                DanmakuControls(danmaku.value, { danmaku.value = it }, sourceCount = media.danmakuSources.size)
                // Playback options are intentionally collapsed until requested.
                // Removed upper-left Back/Verification text never returns here.
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically) {
                    Text("画面：" + viewportMode.label,
                        modifier = Modifier.testTag("transport-viewport-mode"))
                    if (!isLive) Button(onClick = {
                        playback.manager.setRepeatOne(player.repeatMode != Player.REPEAT_MODE_ONE)
                        uiEpoch++
                    }, modifier = Modifier.testTag("transport-repeat")) {
                        Text("单集循环：" + if (player.repeatMode == Player.REPEAT_MODE_ONE) "开" else "关")
                    }
                    Button(onClick = {
                        playback.manager.setSkipSilenceEnabled(!playback.skipSilenceEnabled)
                        uiEpoch++
                    }, modifier = Modifier.testTag("transport-skip-silence")) {
                        Text("跳过静音：" + if (playback.skipSilenceEnabled) "开" else "关")
                    }
                    if (testDiagnostics) {
                        Button(onClick = { showVerification = !showVerification
                            controlsInteractionEpoch++ },
                            modifier = Modifier.testTag("player-verification-toggle")) {
                            Text(if (showVerification) "收起播放信息" else "播放信息")
                        }
                    }
                }
            }
        }
    }
}
