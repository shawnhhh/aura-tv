/* SPDX-License-Identifier: GPL-3.0-only */
package tv.herrin.app

import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.StuckPlayerException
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

/** The API 28 MStar AC3 component accepts E-AC3 but can withhold
 * all PCM output while HEVC is already presenting its first frame. */
internal fun unreliableEac3Decoder(api: Int, mime: String, name: String?): Boolean =
    api == 28 && (mime == MimeTypes.AUDIO_E_AC3 || mime == MimeTypes.AUDIO_E_AC3_JOC) &&
        name.equals("OMX.MS.AC3.Decoder", ignoreCase = true)

/** Media3 resolves capabilities on its playback thread. Keep the corresponding
 * alternatives so error handling never enumerates vendor codecs on the UI thread. */
@androidx.annotation.OptIn(markerClass = [UnstableApi::class])
internal class SessionDecoders(
    private val session: String?,
    private val platform: MediaCodecSelector = MediaCodecSelector.DEFAULT,
    private val preferSoftwareAudio: (String) -> Boolean = { mime ->
        mime == MimeTypes.AUDIO_FLAC && FfmpegLibrary.supportsFormat(mime)
    }
) : MediaCodecSelector, AnalyticsListener {
    private val attempts = DecoderAttempts()
    private val available = ConcurrentHashMap<String, Set<String>>()
    private var videoCodec: String? = null
    private var audioCodec: String? = null
    private var recovered: PlaybackException? = null
    private var passthroughStuckRecovered = false
    private var audioCodecErrorReports = 0
    private var audioSinkErrorReports = 0

    fun reset() {
        attempts.clear()
        available.clear()
        videoCodec = null
        audioCodec = null
        recovered = null
        passthroughStuckRecovered = false
        audioCodecErrorReports = 0
        audioSinkErrorReports = 0
    }

    override fun getDecoderInfos(mimeType: String, secure: Boolean, tunneling: Boolean): List<MediaCodecInfo> {
        if (secure || tunneling) return platform.getDecoderInfos(mimeType, secure, tunneling)
        // Android 9 OMX.google.flac.decoder caps input buffers at 32 KiB, causing
        // 6ch lossless FLAC frames (~34-36 KiB) to throw InsufficientCapacityException
        // and thrash BUFFERING<->READY 20x/sec. Prefer bundled FFmpeg for FLAC.
        if (MimeTypes.isAudio(mimeType) && preferSoftwareAudio(mimeType)) return emptyList()
        val change = attempts.current(MimeTypes.isVideo(mimeType))
        if (change?.software == true && change.mime == mimeType) return emptyList()
        val codecs = platform.getDecoderInfos(mimeType, false, false)
        if (codecs.isNotEmpty() &&
            unreliableEac3Decoder(android.os.Build.VERSION.SDK_INT, mimeType, codecs.first().name) &&
            FfmpegLibrary.supportsFormat(mimeType)) return emptyList()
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

    override fun onAudioCodecError(eventTime: AnalyticsListener.EventTime, audioCodecError: Exception) {
        if (audioCodecErrorReports < 3) {
            audioCodecErrorReports++
            RuntimeDiagnostics.record("PLAYBACK", "AUDIO_CODEC_ERROR",
                "COUNT" to audioCodecErrorReports.toLong(),
                level = "WARN", session = session, error = audioCodecError)
        }
    }

    override fun onAudioSinkError(eventTime: AnalyticsListener.EventTime, audioSinkError: Exception) {
        if (audioSinkErrorReports < 3) {
            audioSinkErrorReports++
            RuntimeDiagnostics.record("PLAYBACK", "AUDIO_SINK_ERROR",
                "COUNT" to audioSinkErrorReports.toLong(),
                level = "WARN", session = session, error = audioSinkError)
        }
    }

    fun handled(error: PlaybackException) = recovered === error

    fun recover(player: ExoPlayer, error: PlaybackException, audio: AudioSpeedController): Boolean {
        if (player.isReleased || player.playerError !== error ||
            player.currentMediaItem == null || player.isPlayingAd) return false
        // A generic runtime check (1004) is not by itself a decoder failure.
        val stuck = error.cause as? StuckPlayerException
        val stalled = error.errorCode == PlaybackException.ERROR_CODE_TIMEOUT ||
            (error.errorCode == PlaybackException.ERROR_CODE_FAILED_RUNTIME_CHECK &&
                stuck?.stuckType == StuckPlayerException.STUCK_BUFFERING_NOT_LOADING)
        if (stalled &&
            !passthroughStuckRecovered &&
            player.audioFormat?.let { !protected(it) && it.sampleMimeType in
                setOf(MimeTypes.AUDIO_E_AC3, MimeTypes.AUDIO_E_AC3_JOC) } == true &&
            audio.isPassthroughAllowed() &&
            audio.outputMode() in setOf("PASSTHROUGH", "OFFLOAD")) {
            passthroughStuckRecovered = true
            audio.setAllowPassthrough(false)
            RuntimeDiagnostics.record("PLAYBACK", "DECODER_RECOVERY",
                "CODE" to error.errorCode.toLong(), "VIDEO" to 0L,
                "PCM_RETRY" to 1L, "POSITION_MS" to player.currentPosition.coerceAtLeast(0L),
                session = session)
            recovered = error
            player.prepare()
            return true
        }
        if (error !is ExoPlaybackException || error.type != ExoPlaybackException.TYPE_RENDERER ||
            error.errorCode !in 4001..4005) return false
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
