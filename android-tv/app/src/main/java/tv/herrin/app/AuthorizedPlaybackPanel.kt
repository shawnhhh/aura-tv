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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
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
    onFailure: (() -> Unit)? = null,
    onBack: () -> Unit,
    /** Instrumentation-only diagnostics; never shown in the consumer player. */
    testDiagnostics: Boolean = false,
    /** Budget belongs to the selected episode/line, including refreshed media URLs. */
    recoverySession: FongMiPlaybackRecovery.Session = remember(media) { FongMiPlaybackRecovery.Session() },
    externalPanelOpen: Boolean = false,
    /** Private indexed media must reacquire its saved connection, not replay a signed CDN URL. */
    onRetryMedia: (() -> Unit)? = null,
    onRemoteBack: ((Long?, () -> Unit) -> Unit)? = null,
    skipIntroMetadata: SkipIntroMetadata? = null,
    subtitleOriginalTitle: String = "",
    showBackExitHint: Boolean = false
) {
    // A media replacement owns a fresh composition, including callbacks,
    // effects, focus nodes and native surfaces. No outgoing resource can be
    // retained in a slot that now represents another episode or line.
    key(media.kernelPlayback?.session ?: media) {
        AuthorizedPlaybackSession(media, onPlayer, startPositionMs, onPlaybackProgress,
            onMediaSpecDetected, isLive, onLiveMenu, focusRestoreEpoch,
            onLineSelection, onEpisodeSelection, onRefreshSource, onTryOtherSource, onFailure, onBack,
            testDiagnostics, recoverySession, onNextEpisode, onPreviousEpisode, externalPanelOpen, onRetryMedia, onRemoteBack,
            skipIntroMetadata, subtitleOriginalTitle, showBackExitHint)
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
    onFailure: (() -> Unit)?,
    onBack: () -> Unit,
    testDiagnostics: Boolean,
    recoverySession: FongMiPlaybackRecovery.Session,
    onNextEpisode: (() -> Unit)?,
    onPreviousEpisode: (() -> Unit)?,
    externalPanelOpen: Boolean,
    onRetryMedia: (() -> Unit)?,
    onRemoteBack: ((Long?, () -> Unit) -> Unit)?,
    skipIntroMetadata: SkipIntroMetadata?,
    subtitleOriginalTitle: String,
    showBackExitHint: Boolean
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
    var shownPosition by remember(media.uri, media.headers, media.subtitles) { mutableLongStateOf(0L) }
    var shownDuration by remember(media.uri, media.headers, media.subtitles) { mutableLongStateOf(0L) }
    var showVerification by remember { mutableStateOf(false) }
    var detectedIntro by remember(media, skipIntroMetadata) { mutableStateOf<IntroSegment?>(null) }
    var introDismissed by remember(media, skipIntroMetadata) { mutableStateOf(false) }
    LaunchedEffect(media, skipIntroMetadata, isLive, testDiagnostics) {
        if (isLive || testDiagnostics || skipIntroMetadata == null) return@LaunchedEffect
        val found = SkipIntroDetector.detect(context, media, skipIntroMetadata)
        if (found != null && detectedIntro == null) detectedIntro = found
    }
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
    val playerRootPlaced = remember(playerRootFocus) { PlacedFocusRequester(playerRootFocus) }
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
    val latestFailure by rememberUpdatedState(onFailure)
    LaunchedEffect(errorMessage != null) {
        if (errorMessage != null) latestFailure?.invoke()
    }
    val latestProgressCallback by rememberUpdatedState(onPlaybackProgress)
    val latestMediaSpecCallback by rememberUpdatedState(onMediaSpecDetected)
    val declaredInitialMime = remember(media) { PlaybackFormatRetry.candidateMime(media.uri, 0, media.declaredMime) }
    var initialMime by remember(media) { mutableStateOf(declaredInitialMime) }
    var formatRetryAttempted by remember(media) { mutableStateOf(false) }
    val needsInitialMimeProbe = remember(media) {
        declaredInitialMime == null && PlaybackFormatRetry.needsInitialMimeProbe(media.uri)
    }
    val candidateCount = 1 + media.alternateUris.size
    val journey = remember(media) { PlaybackJourneyTrace() }
    val playback = remember(media.kernelPlayback?.session ?: media, context, lifecycle) {
        HerrinPlayerSession(context, media, persistTrackPreferences = !testDiagnostics)
    }
    var kernelFirstFrame by remember(playback) { mutableStateOf(false) }
    val displayPlayer = remember(playback) { mutableStateOf(playback.player) }
    var currentMediaSession by remember(playback) { mutableStateOf<MediaSession?>(null) }
    val activePlayerView = remember(playback) { arrayOfNulls<PlayerView>(1) }
    val decoderEvidence = remember(playback) { PlaybackDecoderEvidence(media.diagnosticSessionId) }
    val player = remember(playback, displayPlayer.value) {
        journey.begin(0, candidateCount, android.os.SystemClock.elapsedRealtime())
        displayPlayer.value.apply {
            val events = object : Player.Listener {
                override fun onCues(cueGroup: androidx.media3.common.text.CueGroup) {
                    if (cueGroup.cues.size > 1) {
                        val deduped = PlaybackSubtitlePresentation.deduplicate(cueGroup.cues)
                        if (deduped.size < cueGroup.cues.size) {
                            activePlayerView[0]?.let { view ->
                                view.post { view.subtitleView?.setCues(deduped) }
                            }
                        }
                    }
                }
                override fun onMetadata(metadata: androidx.media3.common.Metadata) {
                    if (!isLive && !testDiagnostics) {
                        SkipIntroDetector.extractMedia3ChapterIntro(metadata)?.let { seg ->
                            detectedIntro = seg
                        }
                    }
                }
                override fun onPlaybackParametersChanged(playbackParameters: androidx.media3.common.PlaybackParameters) {
                    uiEpoch++
                }
                override fun onTracksChanged(tracks: Tracks) {
                    journey.onTracks(
                        tracks.groups.any { group -> group.type == C.TRACK_TYPE_VIDEO &&
                            (0 until group.length).any { group.isTrackSelected(it) } },
                        tracks.groups.any { group -> group.type == C.TRACK_TYPE_AUDIO &&
                            (0 until group.length).any { group.isTrackSelected(it) } })
                    val video = tracks.groups.filter { it.type == C.TRACK_TYPE_VIDEO }
                    HerrinPlaybackDiagnosticJournal.record("MEDIA3", "VIDEO_TRACKS_AVAILABLE",
                        "COUNT=${video.sumOf { it.length }} HEIGHT=${video.maxOfOrNull { group ->
                            (0 until group.length).filter { group.isTrackSupported(it) }
                                .maxOfOrNull { group.getTrackFormat(it).height.coerceAtLeast(0) } ?: 0
                        } ?: 0}", media.diagnosticSessionId)
                    video.flatMap { group ->
                        (0 until minOf(group.length, 24)).map { index -> group to index }
                    }.take(32).forEach { (group, index) ->
                        val format = group.getTrackFormat(index)
                        RuntimeDiagnostics.record("PLAYBACK", "VIDEO_TRACK", "WIDTH" to format.width.toLong(),
                            "HEIGHT" to format.height.toLong(), "BITRATE" to format.bitrate.toLong(),
                            "FPS_MILLI" to (format.frameRate * 1_000).toLong(),
                            "SUPPORTED" to if (group.isTrackSupported(index)) 1L else 0L,
                            "SELECTED" to if (group.isTrackSelected(index)) 1L else 0L,
                            session = media.diagnosticSessionId)
                    }
                    uiEpoch++
                }
                override fun onVideoSizeChanged(videoSize: androidx.media3.common.VideoSize) {
                    if (videoSize.width > 0 && videoSize.height > 0)
                        HerrinPlaybackDiagnosticJournal.record("MEDIA3", "DECODED_VIDEO_SIZE",
                            "WIDTH=${videoSize.width} HEIGHT=${videoSize.height}", media.diagnosticSessionId)
                    uiEpoch++
                }
                override fun onRenderedFirstFrame() {
                    if (!playback.whole || kernelSelectedEpisode == media.kernelPlayback?.episode) {
                        val first = !frameSinceSelection
                        frameSinceSelection = true
                        if (first) DetailPlaybackMetrics.timeline.firstFrame(metricToken)
                        RuntimeDiagnostics.record("PLAYBACK",
                            if (first) "FIRST_VIDEO_FRAME" else "VIDEO_OUTPUT_RESUMED", session = media.diagnosticSessionId)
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
                    if (isReleased || errorMessage != null) return
                    val httpStatus = PlaybackFailureHints.safeHttpStatus(
                        PlaybackFailureHints.causes(error)
                            .filterIsInstance<HttpDataSource.InvalidResponseCodeException>()
                            .firstOrNull()?.responseCode)
                    val ambiguousContainer = PlaybackFormatRetry.needsInitialMimeProbe(media.uri) ||
                        tv.herrin.app.nativeplayback.NativeFongMiRoute.isNativeProxy(media.uri)
                    val nextFormatMime = if (!playback.whole && httpStatus == null &&
                        !formatRetryAttempted && ambiguousContainer) {
                        PlaybackFormatRetry.nextMime(media.uri, initialMime, error.errorCode)
                    } else null
                    if (nextFormatMime != null) {
                        formatRetryAttempted = true
                        initialMime = nextFormatMime
                        RuntimeDiagnostics.record("PLAYBACK", "FORMAT_RETRY_ATTEMPT",
                            "CODE" to error.errorCode.toLong(), session = media.diagnosticSessionId,
                            evidence = org.json.JSONObject().put("nextMime", nextFormatMime))
                        HerrinPlaybackDiagnosticJournal.record("MEDIA3", "FORMAT_RETRY",
                            "CODE=${error.errorCode}", media.diagnosticSessionId)
                        playback.start(media.uri, nextFormatMime,
                            currentPosition.takeIf { !isLive && it > 0L } ?: C.TIME_UNSET)
                        return
                    }
                    journey.onFailure(PlaybackFailureHints.category(error.errorCodeName, httpStatus))
                    val decoderDiagnostic = (this@apply as? ExoPlayer)?.let { decoderEvidence.report(it, error) }
                    if (decoderDiagnostic != null) android.util.Log.i("HerrinDecoderEvidence", decoderDiagnostic)
                    val failedUrl = PlaybackFailureHints.causes(error)
                        .filterIsInstance<HttpDataSource.HttpDataSourceException>()
                        .firstOrNull()?.dataSpec?.uri?.toString() ?: media.uri
                    errorMessage = PlaybackErrorReport.media(error.errorCodeName, error.errorCode, httpStatus,
                        error, failedUrl, 1, candidateCount) + (decoderDiagnostic?.let { "\n$it" } ?: "")
                    RuntimeDiagnostics.record("PLAYBACK", "PLAYBACK_ERROR", "CODE" to error.errorCode.toLong(),
                        "HTTP_STATUS" to (httpStatus?.toLong() ?: -1L), level = "ERROR",
                        session = media.diagnosticSessionId, error = error)
                    PlaybackTermination.record(media.diagnosticSessionId,
                        PlaybackFailureHints.category(error.errorCodeName, httpStatus).name,
                        PlaybackFailureHints.safeCode(error.errorCodeName))
                    HerrinPlaybackDiagnosticJournal.record("MEDIA3", "PLAYBACK_ERROR", "CODE=${error.errorCode}", media.diagnosticSessionId)
                    latestProgressCallback(currentPosition.coerceAtLeast(0L),
                        duration.takeIf { it != C.TIME_UNSET && it > 0L } ?: 0L, false)
                    playback.manager.stop()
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
        if (onRetryMedia != null) {
            onRetryMedia()
            return
        }
        val resumePosition = player.currentPosition.coerceAtLeast(0L)
        journey.clearPreviousFailure()
        journey.begin(0, candidateCount, android.os.SystemClock.elapsedRealtime(),
            player.videoDecoderCounters?.renderedOutputBufferCount ?: 0)
        errorMessage = null
        playback.start(media.uri, initialMime,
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
            val polledDuration = player.duration.takeIf { it != C.TIME_UNSET && it > 0L }
            if (polledDuration != null) shownDuration = polledDuration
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
        if (isLive) runCatching { initialControl.requestFocus() }
        else playerRootPlaced.awaitAndRequest()
    }
    // Keep the direct-remote root anchor focused whenever no transport control,
    // popup, or error dialog owns focus so Left/Right/OK never get swallowed by
    // initial focus acquisition on Android TV.
    LaunchedEffect(player, playerRootFocused, transportFocused, kernelPanelOpen, externalPanelOpen, errorMessage, windowFocused, isLive, showVerification) {
        if (!isLive && windowFocused && !playerRootFocused && !transportFocused &&
            !kernelPanelOpen && !externalPanelOpen && !showVerification && errorMessage == null) {
            withFrameNanos { }
            if (!playerRootFocused && !transportFocused && !kernelPanelOpen &&
                !externalPanelOpen && !showVerification && errorMessage == null) {
                playerRootPlaced.awaitAndRequest()
            }
        }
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
            PlayerRemoteFocusPolicy.Destination.TRANSPORT -> {
                if (runCatching { initialControl.requestFocus() }.isFailure) {
                    withFrameNanos { }
                    runCatching { initialControl.requestFocus() }
                }
            }
            PlayerRemoteFocusPolicy.Destination.RETRY -> {
                if (runCatching { retryControl.requestFocus() }.isFailure) {
                    withFrameNanos { }
                    runCatching { retryControl.requestFocus() }
                }
            }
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
            transportFocused = false
            mainTransportRowFocused = false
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
                reportProgress()
                playback.pause()
            }
        }
        lifecycle.addObserver(observer)
        // Start only after this composition has committed and the outgoing
        // effect has released its session. Starting inside remember overlaps
        // prepare/play with the previous player's teardown during inline swaps.
        if (!playback.whole && !needsInitialMimeProbe) playback.start(media.uri, initialMime,
            if (startPositionMs > 0L) startPositionMs.coerceAtMost(12L * 60L * 60_000L) else C.TIME_UNSET)
        onDispose {
            discardHoldSeek()
            latestReportProgress()
            lifecycle.removeObserver(observer)
            session.release()
            if (currentMediaSession === session) currentMediaSession = null
            playback.close()
        }
    }
    // Resolve the selected extensionless URL before its first prepare. The
    // composition owns this job, so a Back/episode change cannot start an old
    // player. Never re-probe or change formats in the player error callback.
    LaunchedEffect(playback, player, lifecycle) {
        if (!playback.whole && needsInitialMimeProbe) {
            val resolvedMime = withContext(Dispatchers.IO) {
                PlaybackFormatRetry.probeInitialMime(media.uri, media.headers)
            }
            // Compose's instrumentation continuation interceptor can resume
            // an effect on the IO worker. Explicitly return to the player's
            // application thread before touching lifecycle/UI/player state.
            withContext(Dispatchers.Main.immediate) {
                lifecycle.currentStateFlow.first { it.isAtLeast(Lifecycle.State.STARTED) }
                kotlinx.coroutines.currentCoroutineContext().ensureActive()
                if (!playback.isClosed) {
                    initialMime = resolvedMime
                    playback.start(media.uri, resolvedMime,
                        if (startPositionMs > 0L) startPositionMs.coerceAtMost(12L * 60L * 60_000L) else C.TIME_UNSET)
                }
            }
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
    val introWindow = detectedIntro
    val skipIntroVisible = !isLive && !testDiagnostics && !introDismissed &&
        errorMessage == null && !kernelPanelOpen && !externalPanelOpen &&
        (playbackState == Player.STATE_READY || frameSinceSelection || kernelFirstFrame) &&
        introWindow != null &&
        shownPosition in (introWindow.startMs - 1_500L).coerceAtLeast(0L)..(introWindow.endMs - 2_000L)
    fun performSkipIntro() {
        val segment = detectedIntro ?: return
        introDismissed = true
        shownPosition = playback.manager.seekTo(segment.endMs)
        controlsInteractionEpoch++
        if (skipIntroMetadata?.isSeries == true && segment.source != IntroSegment.Source.SERIES_MEMORY) {
            SkipIntroStore(context).saveSeriesIntro(
                SkipIntroStore.seriesKey(skipIntroMetadata.title, skipIntroMetadata.tmdbId),
                segment.endMs, segment.startMs
            )
        }
    }
    fun requestBack(source: String, physicalKey: Long? = null, closePanel: (() -> Unit)? = null) {
        if (playback.isClosed) return
        if (skipIntroVisible) introDismissed = true
        if (onRemoteBack != null) {
            resetHoldSeek()
            val modalClose: (() -> Unit)? = when {
                closePanel != null -> closePanel
                showVerification -> ({ showVerification = false })
                else -> null
            }
            if (modalClose != null) {
                if (backGate.accept(physicalKey, android.os.SystemClock.uptimeMillis())) modalClose()
            } else {
                onRemoteBack(physicalKey) {
                    if (controlsVisible) {
                        controlsVisible = false
                        transportFocused = false
                        mainTransportRowFocused = false
                        playerRootFocus.requestFocus()
                    }
                }
            }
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
        val livePosition = player.currentPosition.coerceAtLeast(0L).let { pos ->
            if (pos > 0L || shownPosition <= 0L) pos else shownPosition
        }
        val liveDuration = player.duration.takeIf { it != C.TIME_UNSET && it > 0L } ?: shownDuration
        if (!remoteHoldSeek.isHeld &&
            !player.isCommandAvailable(Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM) &&
            liveDuration <= 0L) {
            resetHoldSeek()
            return true
        }
        when (key.action) {
            KeyEvent.ACTION_DOWN -> {
                if (key.repeatCount == 0 && seekKeyCode != key.keyCode) {
                    if (remoteHoldSeek.isHeld) resetHoldSeek()
                    seekKeyCode = key.keyCode
                }
                if (seekKeyCode != key.keyCode) return true
                val becameHold = remoteHoldSeek.down(direction, key.repeatCount, key.eventTime,
                    livePosition, liveDuration, key.downTime)
                if (remoteHoldSeek.isHeld) kernelRemoteHeld = true
                if (becameHold) {
                    if (player.playWhenReady && resumeAfterSeek == null) {
                        resumeAfterSeek = { playback.play() }
                        playback.pause()
                    }
                    seekPreview = remoteHoldSeek.preview(key.eventTime)
                    seekGestureEpoch++
                } else if (remoteHoldSeek.isLongPress) {
                    seekPreview = remoteHoldSeek.preview(key.eventTime)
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
                val beforeSeekPos = livePosition
                val target = remoteHoldSeek.up(direction, key.eventTime, livePosition, liveDuration, downTime)
                if (target == null) return true
                seekKeyCode = KeyEvent.KEYCODE_UNKNOWN
                seekPreview = null; kernelRemoteHeld = false; seekGestureEpoch++
                shownPosition = playback.manager.seekTo(target)
                controlsInteractionEpoch++
                val resume = resumeAfterSeek; resumeAfterSeek = null; resume?.invoke()
                // Tier 3 Skip Intro auto-learning for series without embedded chapters or IntroDB data.
                if (direction > 0 && skipIntroMetadata?.isSeries == true && detectedIntro == null &&
                    beforeSeekPos in 0L..45_000L && target in 35_000L..240_000L &&
                    target - beforeSeekPos >= 25_000L) {
                    SkipIntroStore(context).saveSeriesIntro(
                        SkipIntroStore.seriesKey(skipIntroMetadata.title, skipIntroMetadata.tmdbId),
                        target, 0L
                    )
                }
            }
        }
        return true
    }
    BackHandler { requestBack("dispatcher") }
    Box(Modifier.fillMaxSize().background(Color.Black)
        .testTag("player-root-focus")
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
        val activeHoldSeek = !isLive && !kernelPanelOpen && !externalPanelOpen && errorMessage == null &&
            remoteHoldSeek.isHeld && key.keyCode == seekKeyCode &&
            (key.keyCode == KeyEvent.KEYCODE_DPAD_LEFT || key.keyCode == KeyEvent.KEYCODE_DPAD_RIGHT)
        val directRemoteReady = !isLive && !transportFocused && !kernelPanelOpen &&
            !externalPanelOpen && errorMessage == null
        if (key.keyCode == KeyEvent.KEYCODE_BACK) {
            if (key.action == KeyEvent.ACTION_UP && !key.isCanceled) requestBack("compose-preview", key.downTime)
            true
        } else if (activeHoldSeek) {
            val direction = if (key.keyCode == KeyEvent.KEYCODE_DPAD_RIGHT) 1 else -1
            holdSeek(direction, key)
        } else if (!isLive && !kernelPanelOpen && !externalPanelOpen &&
            key.keyCode == KeyEvent.KEYCODE_DPAD_UP &&
            ((transportFocused && mainTransportRowFocused) || (!transportFocused && controlsVisible))) {
            if (key.action == KeyEvent.ACTION_DOWN && key.repeatCount == 0) {
                transportFocused = false
                mainTransportRowFocused = false
                controlsVisible = false
                runCatching { playerRootFocus.requestFocus() }
            }
            true
        } else if (directRemoteReady &&
            (key.keyCode == KeyEvent.KEYCODE_DPAD_LEFT ||
                key.keyCode == KeyEvent.KEYCODE_DPAD_RIGHT)) {
            val direction = if (key.keyCode == KeyEvent.KEYCODE_DPAD_RIGHT) 1 else -1
            holdSeek(direction, key)
        } else if (directRemoteReady && key.keyCode == KeyEvent.KEYCODE_DPAD_DOWN) {
            if (key.action == KeyEvent.ACTION_DOWN && key.repeatCount == 0) {
                controlsVisible = true
                controlsInteractionEpoch++
                focusControlsEpoch++
            }
            true
        } else if (directRemoteReady &&
            key.keyCode in setOf(KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER,
                KeyEvent.KEYCODE_NUMPAD_ENTER)) {
            if (key.action == KeyEvent.ACTION_DOWN && key.repeatCount == 0) {
                if (testDiagnostics) {
                    controlsVisible = true
                    controlsInteractionEpoch++
                    focusControlsEpoch++
                } else if (skipIntroVisible) {
                    performSkipIntro()
                } else {
                    if (player.playWhenReady) playback.pause() else playback.play()
                    controlsVisible = true
                    controlsInteractionEpoch++
                }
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
                if (!isLive) {
                    controlsVisible = true
                    controlsInteractionEpoch++
                }
            }
            true
        } else false
    }
        .then(playerRootPlaced.modifier())
        .onFocusChanged {
            if (playerRootFocused && !it.isFocused &&
                seekKeyCode !in setOf(KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT,
                    KeyEvent.KEYCODE_MEDIA_FAST_FORWARD, KeyEvent.KEYCODE_MEDIA_REWIND)) {
                resetHoldSeek()
            }
            playerRootFocused = it.isFocused
        }.focusable()) {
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
                activePlayerView[0] = this
            } },
            update = {
                it.resizeMode = viewportMode.resizeMode
                if (playback.whole) playback.bind(it) else it.player = player
                PlaybackSubtitlePresentation.avoidControls(it, subtitleTracks, controlsVisible && !isLive)
            },
            onRelease = { if (activePlayerView[0] === it) activePlayerView[0] = null; playback.unbind(it); it.subtitleView?.setCues(emptyList()) },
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
            onPanelBack = { downTime, close -> requestBack("control-popup", downTime, close) },
            specsReady = if (playback.whole) kernelFirstFrame || frameSinceSelection && kernelSelectedEpisode == media.kernelPlayback?.episode else frameSinceSelection,
            subtitleOriginalTitle = subtitleOriginalTitle,
            subtitleSeason = skipIntroMetadata?.season,
            subtitleEpisode = skipIntroMetadata?.episode)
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
        SkipIntroAndExitOverlays(
            showSkipIntro = skipIntroVisible,
            controlsVisible = controlsVisible && !testDiagnostics && errorMessage == null,
            showExitHint = showBackExitHint && !testDiagnostics,
            onSkipIntro = ::performSkipIntro
        )
    }
}
