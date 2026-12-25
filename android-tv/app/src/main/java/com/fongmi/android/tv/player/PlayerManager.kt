/* SPDX-License-Identifier: GPL-3.0-only
 * FongMi/TV 305dff233cde512e2c83f71529b7c3ecfd61fefc PlayerManager.java:
 * start/startMediaItem, beginPlaybackAttempt, listener, controls and release.
 * Original author: FongMi. HERRIN 2026-11-05 host adaptation: injected real Exo,
 * main Handler in place of App, isolated ParseJob, no MPV/disc/custom-fork stubs.
 */
package com.fongmi.android.tv.player

import android.os.Handler
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionParameters
import androidx.media3.common.Tracks
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.audio.AudioSink
import com.fongmi.android.tv.player.media.MediaItemFactory
import com.fongmi.android.tv.player.media.PlaySpec
import com.fongmi.android.tv.bean.Track
import com.fongmi.android.tv.player.track.TrackUtil
import tv.herrin.app.AudioSpeedController
import tv.herrin.app.PlaybackTransport
import tv.herrin.app.RuntimeDiagnostics
import java.util.UUID
import kotlin.math.abs
import kotlin.math.roundToLong

/** Owns the sole decoder. UI renders this player's events/surface, never a second engine. */
@androidx.annotation.OptIn(markerClass = [UnstableApi::class])
class PlayerManager(
    val player: ExoPlayer,
    private val audioController: AudioSpeedController? = null
) : AutoCloseable {
    private val handler = Handler(player.applicationLooper)
    private var released = false
    private var timeoutMs = 15_000L
    private var spec: PlaySpec? = null
    var playbackId: String = UUID.randomUUID().toString(); private set
    var playbackAttempt = 0L; private set
    var videoSize: VideoSize = VideoSize.UNKNOWN; private set
    var tracks: Tracks = Tracks.EMPTY; private set
    var lastError: PlaybackException? = null; private set
    internal var recoverDecoder: ((PlaybackException) -> Boolean)? = null
    var onTimeout: ((PlaybackException) -> Unit)? = null
    var onDiagnostic: ((String, String) -> Unit)? = null
    var onTrackPreference: ((Track) -> Unit)? = null
    fun restorePreferredTracks(values: List<Track>) { check(!released); values.forEach { selectedTracks[it.type] = it } }
    private val selectedTracks = mutableMapOf<Int, Track>()
    private var pendingExternalSubtitleId: String? = null
    private var restoringTracks = false
    private var speedBeforePress: Float? = null
    var requestedSpeed: Float = 1.0f; private set
    private var pcmFallbackUsedForAttempt = false
    private var internalSpeedSwitchInProgress = false
    fun audioOutputMode(): String = audioController?.outputMode() ?: "UNKNOWN"

    class LoadingDeadline : java.util.concurrent.TimeoutException()

    internal var queuedMatroskaBytes: () -> Long = { 0L }
    private val progress = VideoBufferProgress()
    private fun armLoadingDeadline() {
        handler.removeCallbacks(timeout)
        progress.begin(player.totalBufferedDuration, queuedMatroskaBytes())
        handler.postDelayed(timeout, timeoutMs)
    }
    private val timeout = object : Runnable {
        override fun run() {
            if (released || !player.playWhenReady || player.playbackState != Player.STATE_BUFFERING) return
            if (timeoutMs == 15_000L && progress.takeExtension(player.totalBufferedDuration, queuedMatroskaBytes())) {
                // Keep the same request and decoder. A late track or a frame can
                // arrive just before the first deadline on a slow range server.
                onDiagnostic?.invoke("BUFFER_PROGRESS_GRACE", "MS=15000")
                handler.postDelayed(this, timeoutMs)
                return
            }
            player.stop()
            val error = PlaybackException("Playback loading deadline",
                LoadingDeadline(), PlaybackException.ERROR_CODE_TIMEOUT)
            lastError = error
            onTimeout?.invoke(error)
        }
    }
    private val analytics = object : AnalyticsListener {
        override fun onBandwidthEstimate(
            eventTime: AnalyticsListener.EventTime,
            totalLoadTimeMs: Int,
            totalBytesLoaded: Long,
            bitrateEstimate: Long
        ) {
            if (totalBytesLoaded > 0L) progress.bytesLoaded(totalBytesLoaded)
        }
        override fun onLoadCompleted(
            eventTime: AnalyticsListener.EventTime,
            loadEventInfo: androidx.media3.exoplayer.source.LoadEventInfo,
            mediaLoadData: androidx.media3.exoplayer.source.MediaLoadData
        ) {
            if (loadEventInfo.bytesLoaded > 0L) progress.bytesLoaded(loadEventInfo.bytesLoaded)
        }
        override fun onAudioTrackInitialized(
            eventTime: AnalyticsListener.EventTime,
            audioTrackConfig: AudioSink.AudioTrackConfig
        ) {
            audioController?.recordOutputConfig(audioTrackConfig)
            RuntimeDiagnostics.record(
                "PLAYBACK", "AUDIO_OUTPUT_MODE",
                "REQUESTED_MILLI" to (requestedSpeed * 1000).roundToLong(),
                "ACTUAL_MILLI" to (player.playbackParameters.speed * 1000).roundToLong(),
                "ENCODING" to audioTrackConfig.encoding.toLong(),
                "OFFLOAD" to if (audioTrackConfig.offload) 1L else 0L,
                session = spec?.media?.diagnosticSessionId,
                evidence = org.json.JSONObject().put("audioMode", audioOutputMode())
            )
            if (!released && !internalSpeedSwitchInProgress && !pcmFallbackUsedForAttempt &&
                abs(requestedSpeed - 1.0f) > 0.01f && audioOutputMode() in setOf("PASSTHROUGH", "OFFLOAD")) {
                handler.post {
                    if (!released && abs(requestedSpeed - 1.0f) > 0.01f) {
                        reprepareForPcmSpeed(requestedSpeed)
                    }
                }
            }
        }
    }
    private val listener = object : Player.Listener {
        override fun onPlaybackParametersChanged(playbackParameters: PlaybackParameters) {
            val actual = playbackParameters.speed
            val session = spec?.media?.diagnosticSessionId
            RuntimeDiagnostics.record(
                "PLAYBACK", "PLAYBACK_SPEED_EFFECTIVE",
                "REQUESTED_MILLI" to (requestedSpeed * 1000).roundToLong(),
                "ACTUAL_MILLI" to (actual * 1000).roundToLong(),
                "POSITION_MS" to player.currentPosition.coerceAtLeast(0L),
                session = session,
                evidence = org.json.JSONObject().put("audioMode", audioOutputMode())
            )
            if (!internalSpeedSwitchInProgress && abs(requestedSpeed - 1.0f) > 0.01f && abs(actual - 1.0f) < 0.01f) {
                RuntimeDiagnostics.record(
                    "PLAYBACK", "PLAYBACK_SPEED_RESET_DETECTED",
                    "REQUESTED_MILLI" to (requestedSpeed * 1000).roundToLong(),
                    "ACTUAL_MILLI" to (actual * 1000).roundToLong(),
                    "POSITION_MS" to player.currentPosition.coerceAtLeast(0L),
                    level = "WARN",
                    session = session,
                    evidence = org.json.JSONObject()
                        .put("audioMode", audioOutputMode())
                        .put("resetSource", "AUDIO_PASSTHROUGH_CLAMP")
                )
                if (!pcmFallbackUsedForAttempt) {
                    reprepareForPcmSpeed(requestedSpeed)
                }
            }
        }
        override fun onPlaybackStateChanged(state: Int) {
            onDiagnostic?.invoke("PLAYBACK_STATE", "STATE=$state")
            handler.removeCallbacks(timeout)
            if (state == Player.STATE_BUFFERING && player.playWhenReady)
                armLoadingDeadline()
            if (state == Player.STATE_READY && abs(requestedSpeed - 1.0f) > 0.01f &&
                abs(player.playbackParameters.speed - requestedSpeed) > 0.01f &&
                player.isCommandAvailable(Player.COMMAND_SET_SPEED_AND_PITCH)) {
                player.playbackParameters = player.playbackParameters.withSpeed(requestedSpeed)
            }
        }
        override fun onPlayWhenReadyChanged(ready: Boolean, reason: Int) {
            if (!ready) handler.removeCallbacks(timeout)
            else if (player.playbackState == Player.STATE_BUFFERING) {
                armLoadingDeadline()
            }
        }
        override fun onVideoSizeChanged(size: VideoSize) { videoSize = size }
        override fun onTracksChanged(value: Tracks) {
            tracks = value
            if (value.isTypeSelected(C.TRACK_TYPE_VIDEO)) progress.videoSelected()
            if (!value.isEmpty) restoreTrackSelection()
            onDiagnostic?.invoke("TRACKS_CHANGED", "AUDIO=${if (value.isTypeSelected(C.TRACK_TYPE_AUDIO)) 1 else 0}")
        }
        override fun onRenderedFirstFrame() {
            progress.frame()
            onDiagnostic?.invoke("FIRST_FRAME", "")
        }
        override fun onPlayerError(error: PlaybackException) {
            handler.removeCallbacks(timeout)
            lastError = if (!released && recoverDecoder?.invoke(error) == true) null else error
        }
    }
    init {
        player.addListener(listener)
        player.addAnalyticsListener(analytics)
    }

    fun start(next: PlaySpec, startPositionMs: Long = C.TIME_UNSET, timeout: Long = 15_000L) {
        check(!released) { "PlayerManager released" }
        require(timeout > 0)
        if (spec?.key != next.key) {
            playbackId = UUID.randomUUID().toString(); playbackAttempt = 0
            requestedSpeed = 1.0f
            pcmFallbackUsedForAttempt = false
            audioController?.setAllowPassthrough(true)
            audioController?.resetOutputMode()
            if (spec != null) resetTrack()
        }
        endSpeedPress()
        playbackAttempt++
        spec = next; timeoutMs = timeout; lastError = null
        handler.removeCallbacks(this.timeout)
        val item = MediaItemFactory.from(next)
        onDiagnostic?.invoke("PLAYBACK_INITIALIZING", "ATTEMPT=${playbackAttempt.coerceAtMost(99999)}")
        if (startPositionMs == C.TIME_UNSET) player.setMediaItem(item)
        else player.setMediaItem(item, startPositionMs.coerceAtLeast(0L))
        player.prepare()
        player.play()
        // Upstream startMediaItem arms every attempt, including replacement
        // while STATE_BUFFERING itself does not change.
        if (player.playbackState == Player.STATE_BUFFERING) {
            armLoadingDeadline()
        }
    }

    fun play() { check(!released); player.play() }
    fun pause() { check(!released); handler.removeCallbacks(timeout); player.pause() }
    fun seekTo(positionMs: Long) { check(!released); player.seekTo(positionMs.coerceAtLeast(0L)) }
    fun seekToDefaultPosition() { check(!released); player.seekToDefaultPosition() }
    fun stop() { check(!released); handler.removeCallbacks(timeout); endSpeedPress(); player.stop() }

    private fun disableAudioOffload() {
        if (!player.isCommandAvailable(Player.COMMAND_SET_TRACK_SELECTION_PARAMETERS)) return
        val offloadPrefs = TrackSelectionParameters.AudioOffloadPreferences.Builder()
            .setAudioOffloadMode(TrackSelectionParameters.AudioOffloadPreferences.AUDIO_OFFLOAD_MODE_DISABLED)
            .build()
        val updated = player.trackSelectionParameters.buildUpon()
            .setAudioOffloadPreferences(offloadPrefs)
            .build()
        if (updated != player.trackSelectionParameters) {
            player.trackSelectionParameters = updated
        }
    }

    private fun reprepareForPcmSpeed(targetSpeed: Float): Boolean {
        if (released || pcmFallbackUsedForAttempt) return false
        val currentItem = player.currentMediaItem ?: return false
        pcmFallbackUsedForAttempt = true
        internalSpeedSwitchInProgress = true
        return try {
            audioController?.setAllowPassthrough(false)
            disableAudioOffload()
            val pos = player.currentPosition.coerceAtLeast(0L)
            val wasPlaying = player.playWhenReady
            player.setMediaItem(currentItem, pos)
            player.prepare()
            if (player.isCommandAvailable(Player.COMMAND_SET_SPEED_AND_PITCH)) {
                player.playbackParameters = player.playbackParameters.withSpeed(targetSpeed)
            }
            player.playWhenReady = wasPlaying
            RuntimeDiagnostics.record(
                "PLAYBACK", "AUDIO_PCM_SPEED_SWITCH",
                "REQUESTED_MILLI" to (targetSpeed * 1000).roundToLong(),
                "POSITION_MS" to pos,
                session = spec?.media?.diagnosticSessionId
            )
            true
        } finally {
            internalSpeedSwitchInProgress = false
        }
    }

    // Published Media3 supports these controls directly. The fork's audio/text
    // offsets, secondary subtitles and disc APIs are deliberately not emulated.
    fun setSpeed(speed: Float): Float {
        check(!released)
        require(speed.isFinite())
        val target = speed.coerceIn(0.1f, 5.0f)
        requestedSpeed = target
        RuntimeDiagnostics.record(
            "PLAYBACK", "PLAYBACK_SPEED_REQUESTED",
            "REQUESTED_MILLI" to (target * 1000).roundToLong(),
            "ACTUAL_MILLI" to (player.playbackParameters.speed * 1000).roundToLong(),
            session = spec?.media?.diagnosticSessionId,
            evidence = org.json.JSONObject().put("audioMode", audioOutputMode())
        )
        if (abs(target - 1.0f) > 0.01f) {
            audioController?.setAllowPassthrough(false)
            disableAudioOffload()
            if (audioOutputMode() in setOf("PASSTHROUGH", "OFFLOAD") && !pcmFallbackUsedForAttempt) {
                reprepareForPcmSpeed(target)
            }
        }
        if (player.isCommandAvailable(Player.COMMAND_SET_SPEED_AND_PITCH))
            player.playbackParameters = player.playbackParameters.withSpeed(target)
        return player.playbackParameters.speed
    }
    fun startSpeedPress(speed: Float): Boolean {
        check(!released)
        require(speed.isFinite())
        if (!player.isCommandAvailable(Player.COMMAND_SET_SPEED_AND_PITCH)) return false
        if (speedBeforePress == null) speedBeforePress = player.playbackParameters.speed
        setSpeed(speed)
        return true
    }
    fun endSpeedPress() {
        check(!released)
        val speed = speedBeforePress ?: return
        speedBeforePress = null
        setSpeed(speed)
    }
    fun setRepeatOne(repeat: Boolean) {
        check(!released)
        player.repeatMode = if (repeat) Player.REPEAT_MODE_ONE else Player.REPEAT_MODE_OFF
    }
    fun setSkipSilenceEnabled(enabled: Boolean) { check(!released); player.skipSilenceEnabled = enabled }
    fun replay(positionMs: Long) {
        check(!released)
        if (positionMs == C.TIME_UNSET) seekToDefaultPosition() else seekTo(positionMs)
        play()
    }
    fun seekBy(deltaMs: Long): Long { check(!released); return PlaybackTransport.seekBy(player, deltaMs) }
    fun cycleTrack(type: Int): Boolean {
        check(!released)
        return PlaybackTransport.cycle(player, type, ::setTrack)
    }
    fun expectExternalSubtitleId(trackId: String) {
        check(!released)
        selectedTracks.remove(C.TRACK_TYPE_TEXT)
        pendingExternalSubtitleId = trackId
        if (player.isCommandAvailable(Player.COMMAND_SET_TRACK_SELECTION_PARAMETERS)) {
            player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
                .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                .clearOverridesOfType(C.TRACK_TYPE_TEXT)
                .build()
        }
    }

    fun selectExternalSubtitleById(trackId: String): Boolean {
        check(!released)
        if (!player.isCommandAvailable(Player.COMMAND_GET_TRACKS) ||
            !player.isCommandAvailable(Player.COMMAND_SET_TRACK_SELECTION_PARAMETERS)) return false
        val override = findExternalSubtitleOverride(trackId) ?: return false
        selectedTracks.remove(C.TRACK_TYPE_TEXT)
        pendingExternalSubtitleId = trackId
        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
            .clearOverridesOfType(C.TRACK_TYPE_TEXT)
            .setOverrideForType(override)
            .build()
        return true
    }

    private fun findExternalSubtitleOverride(trackId: String): androidx.media3.common.TrackSelectionOverride? {
        for (group in player.currentTracks.groups) {
            if (group.type != C.TRACK_TYPE_TEXT) continue
            for (index in 0 until group.length) {
                if (group.isTrackSupported(index) && group.getTrackFormat(index).id == trackId) {
                    return androidx.media3.common.TrackSelectionOverride(group.mediaTrackGroup, index)
                }
            }
        }
        return null
    }

    fun setTrack(track: Track): Boolean {
        check(!released)
        if (track.isSecondary || track.type !in setOf(C.TRACK_TYPE_AUDIO, C.TRACK_TYPE_TEXT)) return false
        if (track.isSelected && TrackUtil.findSelection(player, track) == null) return false
        if (track.type == C.TRACK_TYPE_TEXT) pendingExternalSubtitleId = null
        // Snapshot the mutable upstream value; never keep a UI-owned Track.
        selectedTracks[track.type] = Track(track.type, track.name, track.format).apply {
            label = track.label; language = track.language; mimeType = track.mimeType
            ordinal = track.ordinal; isSelected = track.isSelected
        }
        restoreTrackSelection()
        onTrackPreference?.invoke(selectedTracks.getValue(track.type))
        return true
    }
    fun resetTrack() { check(!released); pendingExternalSubtitleId = null; selectedTracks.clear(); TrackUtil.reset(player) }

    private fun restoreTrackSelection() {
        if (restoringTracks) return
        val externalId = pendingExternalSubtitleId
        if (selectedTracks.isEmpty() && externalId == null) return
        restoringTracks = true
        try {
            val current = player.trackSelectionParameters
            val builder = current.buildUpon()
            for ((type, track) in selectedTracks) {
                if (type == C.TRACK_TYPE_TEXT && externalId != null) continue
                builder.clearOverridesOfType(type).setTrackTypeDisabled(type, !track.isSelected)
                if (track.isSelected) TrackUtil.findSelection(player, track)?.let(builder::setOverrideForType)
                // Missing tracks remain pending for the next manifest update;
                // never substitute an unrelated language by ordinal.
            }
            if (externalId != null) {
                builder.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                findExternalSubtitleOverride(externalId)?.let { override ->
                    builder.clearOverridesOfType(C.TRACK_TYPE_TEXT).setOverrideForType(override)
                }
            }
            val next = builder.build()
            if (next != current) player.trackSelectionParameters = next
        } finally { restoringTracks = false }
    }

    override fun close() {
        if (released) return
        endSpeedPress()
        released = true
        handler.removeCallbacks(timeout)
        onTimeout = null
        onDiagnostic?.invoke("PLAYBACK_RELEASED", "")
        onDiagnostic = null
        pendingExternalSubtitleId = null
        selectedTracks.clear()
        onTrackPreference = null
        player.removeListener(listener)
        player.removeAnalyticsListener(analytics)
        player.stop()
        player.release()
        spec = null
    }
}

/** One ordinary grace interval. Only ongoing MKV queue writes can earn more time. */
internal class VideoBufferProgress {
    private var baseline = 0L
    private var selected = false
    private var rendered = false
    private var transferredBytes = 0L

    private var lastQueued = 0L
    private var extensions = 0

    fun begin(bufferedMs: Long, queuedBytes: Long = 0L) {
        lastQueued = queuedBytes
        extensions = 0
        baseline = bufferedMs.coerceAtLeast(0)
        selected = false
        rendered = false
        transferredBytes = 0L
    }
    fun videoSelected() { selected = true }
    fun frame() { rendered = true }
    fun bytesLoaded(bytes: Long) {
        if (bytes > 0L) transferredBytes = (transferredBytes + bytes).coerceAtMost(Long.MAX_VALUE / 2)
    }

    fun takeExtension(bufferedMs: Long, queuedBytes: Long = 0L): Boolean {
        // A large, poorly interleaved MKV can require hundreds of MiB of real
        // video before its second audio packet. Beyond the ordinary grace,
        // require fresh complete frames in every interval. Hard cap at 60 s.
        val advancing = queuedBytes - lastQueued >= 16L * 1024 * 1024
        lastQueued = queuedBytes
        if (extensions >= 3) return false
        val normal = extensions == 0 &&
            (selected || rendered || bufferedMs - baseline >= 500L || transferredBytes >= 65_536L)
        if (!normal && !advancing) return false
        extensions++
        return true
    }
}
