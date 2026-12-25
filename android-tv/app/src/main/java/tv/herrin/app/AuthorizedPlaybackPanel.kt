package tv.herrin.app

import android.view.KeyEvent
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.session.MediaSession
import androidx.media3.ui.PlayerView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext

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
    showBackExitHint: Boolean = false,
    onFailureNotice: ((String) -> Unit)? = null
) {
    // A media replacement owns a fresh composition, including callbacks,
    // effects, focus nodes and native surfaces. No outgoing resource can be
    // retained in a slot that now represents another episode or line.
    key(media.kernelPlayback?.session ?: media) {
        AuthorizedPlaybackSession(
            AuthorizedPlaybackParams(
                media, onPlayer, startPositionMs, onPlaybackProgress,
                onMediaSpecDetected, isLive, onLiveMenu, focusRestoreEpoch,
                onLineSelection, onEpisodeSelection, onRefreshSource, onTryOtherSource,
                onFailure, onBack, testDiagnostics, recoverySession, onNextEpisode,
                onPreviousEpisode, externalPanelOpen, onRetryMedia, onRemoteBack,
                skipIntroMetadata, subtitleOriginalTitle, showBackExitHint, onFailureNotice
            )
        )
    }
}

@androidx.annotation.OptIn(markerClass = [UnstableApi::class])
@Composable
private fun AuthorizedPlaybackSession(params: AuthorizedPlaybackParams) {
    val media = params.media
    val isLive = params.isLive
    val testDiagnostics = params.testDiagnostics
    val startPositionMs = params.startPositionMs
    val focusRestoreEpoch = params.focusRestoreEpoch
    val externalPanelOpen = params.externalPanelOpen
    val skipIntroMetadata = params.skipIntroMetadata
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
    var kernelRemoteHeld by remember(media) { mutableStateOf(false) }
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
    val seekTrace = remember(media) { SeekGestureTrace(media.diagnosticSessionId) }
    var seekKeyCode by remember(media) { mutableIntStateOf(KeyEvent.KEYCODE_UNKNOWN) }
    var seekPreview by remember(media) { mutableStateOf<Long?>(null) }
    var seekGestureEpoch by remember(media) { mutableIntStateOf(0) }
    var resumeAfterSeek by remember(media) { mutableStateOf<(() -> Unit)?>(null) }
    fun discardHoldSeek() {
        seekTrace.finish()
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
            if (remoteHoldSeek.isLongPress && owner == seekGestureEpoch) {
                val now = android.os.SystemClock.uptimeMillis()
                seekPreview = remoteHoldSeek.frame(now)?.also { seekTrace.sample(now, it) }
            }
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
    val latestFailure by rememberUpdatedState(params.onFailure)
    val latestNotice by rememberUpdatedState(params.onFailureNotice)
    var failureNotice by remember(media) { mutableStateOf("暂时无法播放") }
    var missingVideo by remember(media) { mutableStateOf<androidx.media3.common.Format?>(null) }
    LaunchedEffect(errorMessage != null) {
        if (errorMessage != null) latestNotice?.invoke(failureNotice) ?: latestFailure?.invoke()
    }
    val latestProgressCallback by rememberUpdatedState(params.onPlaybackProgress)
    val latestMediaSpecCallback by rememberUpdatedState(params.onMediaSpecDetected)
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
    LaunchedEffect(playback,frameSinceSelection) {
        if (frameSinceSelection && !isLive && !testDiagnostics && !playback.isClosed) {
            playback.subtitleClock?.restore(
                playback.subtitleMatch(params.subtitleOriginalTitle,media.subtitleSeason,media.subtitleEpisode),
                { group,index -> playback.manager.selectTrack(C.TRACK_TYPE_TEXT,group,index) })
        }
    }
    var kernelFirstFrame by remember(playback) { mutableStateOf(false) }
    val displayPlayer = remember(playback) { mutableStateOf(playback.player) }
    var currentMediaSession by remember(playback) { mutableStateOf<MediaSession?>(null) }
    val activePlayerView = remember(playback) { arrayOfNulls<PlayerView>(1) }
    val decoderEvidence = remember(playback) { PlaybackDecoderEvidence(media.diagnosticSessionId) }
    var everReady by remember(playback, displayPlayer.value) { mutableStateOf(false) }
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
                    missingVideo = PlaybackVideoSupport.unselected(tracks)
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
                            "SUPPORT_CODE" to group.getTrackSupport(index).toLong(),
                            "DRM" to if (format.drmInitData == null) 0L else 1L,
                            session = media.diagnosticSessionId, evidence = org.json.JSONObject()
                                .put("mime",format.sampleMimeType?.takeIf { it.matches(Regex("video/[a-z0-9.+-]{1,36}")) } ?: "unknown")
                                .put("codecProfileLevel",PlaybackVideoSupport.profile(format.codecs)))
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
                        everReady = true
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
                    if (state == Player.STATE_READY) everReady = true
                    journey.onState(state, android.os.SystemClock.elapsedRealtime())
                    uiEpoch++
                }
                override fun onPlayerError(error: PlaybackException) {
                    if (playback.isClosed || isReleased) {
                        RuntimeDiagnostics.record("PLAYBACK","PLAYER_RELEASE_ERROR","CODE" to error.errorCode.toLong(),
                            session = media.diagnosticSessionId)
                        return
                    }
                    if (errorMessage != null || playback.recovering(error)) return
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
                    val stuck = error.cause as? androidx.media3.common.util.StuckPlayerException
                    if (stuck != null) RuntimeDiagnostics.record("PLAYBACK", "PLAYER_STUCK",
                        "TYPE" to stuck.stuckType.toLong(), "TIMEOUT_MS" to stuck.timeoutMs.toLong(),
                        "BUFFERED_MS" to this@apply.totalBufferedDuration, "POSITION_MS" to this@apply.currentPosition,
                        session = media.diagnosticSessionId)
                    val deadline = error.cause is com.fongmi.android.tv.player.PlayerManager.LoadingDeadline
                    journey.onFailure(if (deadline) PlaybackFailureHints.Category.UNKNOWN
                        else PlaybackFailureHints.category(error.errorCodeName, httpStatus))
                    failureNotice = when {
                        deadline || stuck != null -> "播放缓冲超时，请稍后重试"
                        httpStatus != null -> PlaybackTermination.httpNotice(httpStatus)
                        error.errorCode in 3001..3004 -> "无法识别此版本的媒体格式"
                        error.errorCode in 4001..4006 -> {
                            val format = (error as? androidx.media3.exoplayer.ExoPlaybackException)?.rendererFormat
                            if (androidx.media3.common.MimeTypes.isAudio(format?.sampleMimeType))
                                "此版本音频解码失败" else "此版本视频解码失败"
                        }
                        else -> "暂时无法播放"
                    }
                    val decoderDiagnostic = (this@apply as? ExoPlayer)?.let { decoderEvidence.report(it, error) }
                    if (decoderDiagnostic != null) android.util.Log.i("HerrinDecoderEvidence", decoderDiagnostic)
                    val failedUrl = PlaybackFailureHints.causes(error)
                        .filterIsInstance<HttpDataSource.HttpDataSourceException>()
                        .firstOrNull()?.dataSpec?.uri?.toString() ?: media.uri
                    errorMessage = if (deadline) failureNotice else PlaybackErrorReport.media(
                        error.errorCodeName, error.errorCode, httpStatus,
                        error, failedUrl, 1, candidateCount) + (decoderDiagnostic?.let { "\n$it" } ?: "")
                    RuntimeDiagnostics.record("PLAYBACK", "PLAYBACK_ERROR", "CODE" to error.errorCode.toLong(),
                        "HTTP_STATUS" to (httpStatus?.toLong() ?: -1L), level = "ERROR",
                        session = media.diagnosticSessionId, error = error)
                    PlaybackTermination.record(media.diagnosticSessionId,
                        if (deadline) "PLAYER_BUFFER_DEADLINE" else if (stuck != null) "PLAYER_STUCK" else PlaybackErrorReport.proxyStage(error, failedUrl)
                            ?: PlaybackFailureHints.category(error.errorCodeName, httpStatus).name,
                        PlaybackFailureHints.safeCode(error.errorCodeName))
                    HerrinPlaybackDiagnosticJournal.record("MEDIA3", "PLAYBACK_ERROR", "CODE=${error.errorCode}", media.diagnosticSessionId)
                    // currentPosition can be the unrendered target of a failed seek.
                    // Keep the last progress recorded while playback was ready.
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
    fun reportProgress(allowBufferingAfterReady: Boolean = false) {
        val duration = player.duration.takeIf { it != C.TIME_UNSET && it > 0L } ?: 0L
        val position = PlaybackProgressReportPolicy.positionToReport(
            hasError = errorMessage != null || player.playerError != null,
            playbackState = player.playbackState,
            everReady = everReady,
            rawPositionMs = player.currentPosition,
            durationMs = duration,
            allowBufferingAfterReady = allowBufferingAfterReady
        ) ?: return
        latestProgressCallback(position, duration, player.playbackState == Player.STATE_ENDED)
    }
    val latestNextEpisode by rememberUpdatedState(params.onNextEpisode)
    var endHandled by remember(player) { mutableStateOf(false) }
    LaunchedEffect(player, playbackState) {
        if (playbackState == Player.STATE_ENDED && !endHandled) {
            endHandled = true
            reportProgress()
            if (!isLive && !playback.whole) latestNextEpisode?.invoke()
        }
    }
    fun retryPlayback() {
        val retryMedia = params.onRetryMedia
        if (retryMedia != null) {
            retryMedia()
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
    LaunchedEffect(player, playbackState, missingVideo, frameSinceSelection, errorMessage != null) {
        val track = missingVideo ?: return@LaunchedEffect
        if (isLive || playback.whole || frameSinceSelection || errorMessage != null || playbackState != Player.STATE_READY)
            return@LaunchedEffect
        // Audio and video groups can be published separately. Never stop on a
        // transient empty track list or an already selected OEM decoder.
        delay(1_500)
        if (playback.isClosed || player.playbackState != Player.STATE_READY || frameSinceSelection ||
            errorMessage != null || PlaybackVideoSupport.unselected(player.currentTracks) != track) return@LaunchedEffect
        journey.onFailure(PlaybackFailureHints.Category.DECODER)
        PlaybackTermination.record(media.diagnosticSessionId,"VIDEO_SELECTION","AUDIO_WITHOUT_VIDEO")
        failureNotice = PlaybackVideoSupport.missingNotice(track.sampleMimeType, track.codecs,
            track.drmInitData != null || track.cryptoType != C.CRYPTO_TYPE_NONE)
        errorMessage = failureNotice
        playback.manager.stop()
    }
    seekTrace.Observe(player)
    DisposableEffect(player, remoteHoldSeek) {
        onDispose { discardHoldSeek() }
    }
    LaunchedEffect(player) {
        var tick = 0
        var sustained = false
        var initialPosition = player.currentPosition
        var previousPosition = initialPosition
        while (true) {
            delay(500)
            playback.snapshot()
            journey.onFrames(player.videoDecoderCounters?.renderedOutputBufferCount ?: 0,
                android.os.SystemClock.elapsedRealtime())
            if (!remoteHoldSeek.isLongPress) shownPosition = player.currentPosition.coerceAtLeast(0L)
            val polledDuration = player.duration.takeIf { it != C.TIME_UNSET && it > 0L }
            if (polledDuration != null) shownDuration = polledDuration
            tick++
            if (!sustained && tick <= 40 && tick % 5 == 0) {
                val audio = (player as? ExoPlayer)?.audioDecoderCounters
                val video = player.videoDecoderCounters
                RuntimeDiagnostics.record("PLAYBACK", "STARTUP_PROGRESS",
                    "STATE" to player.playbackState.toLong(), "POSITION_MS" to shownPosition,
                    "BUFFERED_MS" to player.totalBufferedDuration, "LOADING" to if (player.isLoading) 1L else 0L,
                    "VIDEO_IN" to (video?.queuedInputBufferCount ?: 0).toLong(),
                    "VIDEO_OUT" to (video?.renderedOutputBufferCount ?: 0).toLong(),
                    "AUDIO_IN" to (audio?.queuedInputBufferCount ?: 0).toLong(),
                    "AUDIO_OUT" to (audio?.renderedOutputBufferCount ?: 0).toLong(),
                    session = media.diagnosticSessionId)
            }
            // A seek back from a saved position must not suppress progress
            // sampling until the movie reaches the old resume point again.
            // A forward jump or scrub preview is not sustained playback.
            if (!sustained && (!player.isPlaying || remoteHoldSeek.isHeld ||
                    shownPosition - previousPosition !in 0L..2_000L)) initialPosition = shownPosition
            previousPosition = shownPosition
            if (!sustained && player.isPlaying && !remoteHoldSeek.isHeld && shownPosition > initialPosition + 1_000 &&
                (player.videoDecoderCounters?.renderedOutputBufferCount ?: 0) > 3) {
                sustained = true
                HerrinPlaybackDiagnosticJournal.record("MEDIA3", "SUSTAINED_PLAYBACK", "POSITION_MS=${shownPosition.coerceAtMost(99999)}", media.diagnosticSessionId)
            }
            if (tick % 10 == 0 && sustained && player.isPlaying && !remoteHoldSeek.isHeld) {
                RuntimeDiagnostics.record("PLAYBACK", "RENDER_PROGRESS",
                    "POSITION_MS" to shownPosition,
                    "BUFFERED_MS" to player.totalBufferedDuration,
                    "VIDEO_FRAMES" to (player.videoDecoderCounters?.renderedOutputBufferCount ?: 0).toLong(),
                    "AUDIO_BUFFERS" to ((player as? androidx.media3.exoplayer.ExoPlayer)?.audioDecoderCounters?.renderedOutputBufferCount ?: 0).toLong(),
                    session = media.diagnosticSessionId)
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
    val latestReportProgress by rememberUpdatedState({ reportProgress(allowBufferingAfterReady = true) })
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
                reportProgress(allowBufferingAfterReady = true)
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
        (player as? ExoPlayer)?.let(params.onPlayer)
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
        if (remoteHoldSeek.isHeld) resetHoldSeek()
        if (skipIntroVisible) introDismissed = true
        val remoteBack = params.onRemoteBack
        if (remoteBack != null) {
            resetHoldSeek()
            val modalClose: (() -> Unit)? = when {
                closePanel != null -> closePanel
                showVerification -> ({ showVerification = false })
                else -> null
            }
            if (modalClose != null) {
                if (backGate.accept(physicalKey, android.os.SystemClock.uptimeMillis())) modalClose()
            } else {
                remoteBack(physicalKey) {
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
        params.onBack()
    }
    fun applyRemoteSeek(deltaMs: Long) {
        // Reflect the actual committed target immediately in the seek bar.
        // Player timeline updates can otherwise lag the remote by one second.
        shownPosition = playback.manager.seekBy(deltaMs)
        if (!isLive) controlsVisible = true
        controlsInteractionEpoch++
    }
    fun holdSeek(direction: Int, key: KeyEvent): Boolean {
        if (isLive || playback.isClosed || player !== playback.player ||
            !lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) return true
        if (key.action == KeyEvent.ACTION_DOWN && remoteHoldSeek.isLongPress &&
            key.keyCode == seekKeyCode && remoteHoldSeek.owns(direction)) return true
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
                    val wasPlaying = player.playWhenReady
                    if (wasPlaying && resumeAfterSeek == null) {
                        resumeAfterSeek = { playback.play() }
                        playback.pause()
                    }
                    seekPreview = remoteHoldSeek.frame(key.eventTime)
                    seekTrace.begin(key.eventTime, livePosition, direction, player.playbackState, key.keyCode, wasPlaying) {
                        playback.manager.seekCalls
                    }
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
                val beforeSeekPos = livePosition
                val tap = !remoteHoldSeek.isLongPress
                val target = remoteHoldSeek.up(direction, key.eventTime, livePosition, liveDuration, downTime)
                if (target == null) return true
                seekKeyCode = KeyEvent.KEYCODE_UNKNOWN
                seekPreview = null; kernelRemoteHeld = false; seekGestureEpoch++
                seekTrace.finish(target) { shownPosition = playback.manager.seekTo(target) }
                if (tap) RuntimeDiagnostics.record("PLAYBACK", "REMOTE_SEEK_TAP",
                    "DELTA_MS" to (target - livePosition), session = media.diagnosticSessionId)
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
                if (key.keyCode == KeyEvent.KEYCODE_MEDIA_NEXT) params.onNextEpisode?.invoke() else params.onPreviousEpisode?.invoke()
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
        // The root also receives preview events from focused descendants. Only
        // a direction originating on the root is a direct seek. The controls
        // keep their own D-pad navigation even before their group callback runs.
        val directRemoteReady = !isLive && playerRootFocused && !transportFocused && !kernelPanelOpen &&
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
            if (key.action == KeyEvent.ACTION_DOWN && key.repeatCount == 0) params.onLiveMenu()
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
        PlaybackVideoSurface(
            player = player,
            playback = playback,
            viewportMode = viewportMode,
            uiEpoch = uiEpoch,
            controlsVisible = controlsVisible,
            isLive = isLive,
            activePlayerView = activePlayerView,
            previewing = seekPreview != null,
            onBackKey = { downTime -> requestBack("native-player-view", downTime) },
            onHoldSeek = ::holdSeek
        )
        if (testDiagnostics && !isLive && !playback.whole) Media3DanmakuOverlay(player, media.uri, media.danmakuSources,
            danmaku.value, Modifier.fillMaxSize())
        PlaybackStatusAndErrorOverlay(
            params = params,
            player = player,
            journey = journey,
            errorMessage = errorMessage,
            playbackState = playbackState,
            controlsVisible = controlsVisible,
            showVerification = showVerification,
            verificationTick = verificationTick,
            uiEpoch = uiEpoch,
            initialControl = initialControl,
            retryControl = retryControl,
            onRetry = ::retryPlayback
        )
        // One visible, original HERRIN transport surface; no competing native overlay.
        val controlState = remember(player, uiEpoch) { PlayerControlState.read(player) }
        if (!isLive && !testDiagnostics && controlsVisible && errorMessage == null) KernelMinimalControls(
            playback, controlState, media.kernelPlayback?.title ?: media.displayTitle, seekPreview ?: shownPosition, shownDuration,
            initialControl, moreControl, ::applyRemoteSeek,
            { controlsInteractionEpoch++ }, { kernelPanelOpen = it; if (it) resetHoldSeek() },
            { transportFocused = it; mainTransportRowFocused = it }, params.onEpisodeSelection ?: params.onLineSelection,
            onHoldSeek = ::holdSeek, resetHoldSeek = {
                if (seekKeyCode == KeyEvent.KEYCODE_DPAD_CENTER || seekKeyCode == KeyEvent.KEYCODE_ENTER ||
                    seekKeyCode == KeyEvent.KEYCODE_NUMPAD_ENTER) resetHoldSeek()
            },
            onPanelBack = { downTime, close -> requestBack("control-popup", downTime, close) },
            specsReady = if (playback.whole) kernelFirstFrame || frameSinceSelection && kernelSelectedEpisode == media.kernelPlayback?.episode else frameSinceSelection,
            subtitleOriginalTitle = params.subtitleOriginalTitle,
            subtitleSeason = media.subtitleSeason,
            subtitleEpisode = media.subtitleEpisode)
        if (testDiagnostics && !playback.whole && PlayerRemoteFocusPolicy.showTransport(
                live = isLive, controlsVisible = controlsVisible,
                errorVisible = errorMessage != null)) {
            PlaybackDiagnosticsTransportOverlay(
                params = params,
                playback = playback,
                player = player,
                controlState = controlState,
                viewportMode = viewportMode,
                danmaku = danmaku,
                shownPosition = seekPreview ?: shownPosition,
                shownDuration = shownDuration,
                advancedControlsVisible = advancedControlsVisible,
                showVerification = showVerification,
                initialControl = initialControl,
                selectionControl = selectionControl,
                moreControl = moreControl,
                onTransportFocused = { transportFocused = it },
                onMainRowFocused = { mainTransportRowFocused = it },
                onApplySeek = ::applyRemoteSeek,
                onToggleAdvanced = {
                    advancedControlsVisible = !advancedControlsVisible
                    controlsInteractionEpoch++
                },
                onToggleVerification = {
                    showVerification = !showVerification
                    controlsInteractionEpoch++
                },
                onUiChanged = { uiEpoch++ }
            )
        }
        SkipIntroAndExitOverlays(
            showSkipIntro = skipIntroVisible,
            controlsVisible = controlsVisible && !testDiagnostics && errorMessage == null,
            showExitHint = params.showBackExitHint && !testDiagnostics,
            onSkipIntro = ::performSkipIntro
        )
    }
}
