/* SPDX-License-Identifier: GPL-3.0-only */
package tv.herrin.app

import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.UnstableApi
import io.github.anilbeesetti.nextlib.media3ext.ffdecoder.FfmpegLibrary
import androidx.media3.exoplayer.ExoPlaybackException
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.mediacodec.MediaCodecInfo
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.mediacodec.MediaCodecUtil
import io.github.anilbeesetti.nextlib.media3ext.ffdecoder.FfmpegVideoRenderer
import java.util.concurrent.ConcurrentHashMap

/** A decision is scoped to one media item. It cannot change a URI, stream,
 * rendition or credentials. At most one new decoder per elementary stream type. */
internal data class DecoderChange(val mime: String, val excluded: String? = null) {
    val software get() = excluded == null
}

internal class DecoderAttempts {
    @Volatile private var video: DecoderChange? = null
    @Volatile private var audio: DecoderChange? = null

    fun clear() { video = null; audio = null }

    fun current(videoTrack: Boolean) = if (videoTrack) video else audio

    // Owned by the player application looper. The codec query thread only reads.
    fun choose(videoTrack: Boolean, error: Int, mime: String, protected: Boolean,
               platform: Boolean, softwareAvailable: Boolean, codec: String?,
               candidates: Set<String>): DecoderChange? {
        if (!platform || protected || error !in 4001..4005 || current(videoTrack) != null) return null
        val next = when {
            softwareAvailable -> DecoderChange(mime)
            codec != null && codec in candidates && candidates.any { it != codec } -> DecoderChange(mime, codec)
            else -> return null
        }
        if (videoTrack) video = next else audio = next
        return next
    }
}

/** Media3 resolves capabilities on its playback thread. Keep the corresponding
 * alternatives so error handling never enumerates vendor codecs on the UI thread. */
@androidx.annotation.OptIn(markerClass = [UnstableApi::class])
internal class SessionDecoders(
    private val session: String?,
    private val platform: MediaCodecSelector = MediaCodecSelector.DEFAULT
) : MediaCodecSelector, AnalyticsListener {
    private val attempts = DecoderAttempts()
    private val available = ConcurrentHashMap<String, Set<String>>()
    private var videoCodec: String? = null
    private var audioCodec: String? = null
    private var recovered: PlaybackException? = null

    fun reset() {
        attempts.clear()
        available.clear()
        videoCodec = null
        audioCodec = null
        recovered = null
    }

    override fun getDecoderInfos(mimeType: String, secure: Boolean, tunneling: Boolean): List<MediaCodecInfo> {
        if (secure || tunneling) return platform.getDecoderInfos(mimeType, secure, tunneling)
        val change = attempts.current(MimeTypes.isVideo(mimeType))
        if (change?.software == true && change.mime == mimeType) return emptyList()
        val codecs = platform.getDecoderInfos(mimeType, false, false)
        available[mimeType] = codecs.mapTo(linkedSetOf()) { it.name }
        // A DV decoder can have failed while Media3 was using an alternative
        // HEVC base. Only exclude that exact platform implementation.
        return if (change?.excluded != null) codecs.filterNot { it.name == change.excluded } else codecs
    }

    override fun onVideoDecoderInitialized(eventTime: AnalyticsListener.EventTime, decoderName: String,
                                           initializedTimestampMs: Long, initializationDurationMs: Long) {
        videoCodec = decoderName
        if (decoderName.startsWith("ffmpeg", ignoreCase = true))
            RuntimeDiagnostics.record("PLAYBACK", "VIDEO_SOFTWARE_INITIALIZED", "MS" to initializationDurationMs,
                session = session)
    }

    override fun onAudioDecoderInitialized(eventTime: AnalyticsListener.EventTime, decoderName: String,
                                           initializedTimestampMs: Long, initializationDurationMs: Long) {
        audioCodec = decoderName
        if (decoderName.startsWith("ffmpeg", ignoreCase = true))
            RuntimeDiagnostics.record("PLAYBACK", "AUDIO_SOFTWARE_INITIALIZED", "MS" to initializationDurationMs,
                session = session)
    }

    fun handled(error: PlaybackException) = recovered === error

    fun recover(player: ExoPlayer, error: PlaybackException, audio: AudioSpeedController): Boolean {
        if (error !is ExoPlaybackException || error.type != ExoPlaybackException.TYPE_RENDERER ||
            error.errorCode !in 4001..4005 || player.isReleased || player.playerError !== error ||
            player.currentMediaItem == null || player.isPlayingAd) return false
        val format = error.rendererFormat ?: return false
        val mime = format.sampleMimeType ?: return false
        val video = MimeTypes.isVideo(mime)
        if (!video && !MimeTypes.isAudio(mime)) return false
        val expected = if (video) "MediaCodecVideoRenderer" else "MediaCodecAudioRenderer"
        if (error.rendererName != expected || protected(format) || attempts.current(video) != null) return false
        val alternate = MediaCodecUtil.getAlternativeCodecMimeType(format)
        val candidates = available[mime].orEmpty() + alternate?.let { available[it] }.orEmpty()
        val software = if (video) FfmpegVideoRenderer.canDecode(format) else FfmpegLibrary.supportsFormat(mime)
        val change = attempts.choose(video, error.errorCode, mime, protected(format), error.rendererName == expected,
            software, if (video) videoCodec else audioCodec, candidates) ?: return false
        if (!video && change.software) audio.setAllowPassthrough(false)
        RuntimeDiagnostics.record("PLAYBACK", "DECODER_RECOVERY",
            "CODE" to error.errorCode.toLong(), "VIDEO" to if (video) 1L else 0L,
            "SOFTWARE" to if (change.software) 1L else 0L, "POSITION_MS" to player.currentPosition,
            session = session)
        // On a fatal renderer error ExoPlayer is idle. prepare() reuses the
        // existing playlist, position, track overrides, speed and playWhenReady.
        recovered = error
        player.prepare()
        return true
    }

    private fun protected(format: Format) = format.drmInitData != null || format.cryptoType != C.CRYPTO_TYPE_NONE
}
