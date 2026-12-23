// SPDX-License-Identifier: GPL-3.0-only
package tv.herrin.app

import android.content.Context
import android.media.MediaCodecInfo.CodecProfileLevel
import android.media.MediaCrypto
import android.media.MediaFormat
import android.os.Handler
import android.os.SystemClock
import android.view.Surface
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.UnstableApi
import androidx.media3.decoder.DecoderInputBuffer
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.RendererCapabilities
import androidx.media3.exoplayer.mediacodec.MediaCodecAdapter
import androidx.media3.exoplayer.mediacodec.MediaCodecInfo
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.video.MediaCodecVideoRenderer
import androidx.media3.exoplayer.video.VideoRendererEventListener

/**
 * Only selected for an unsupported native DV5 track. Media3 retains one clock,
 * one HEVC decoder and the original audio, subtitle and authorization session.
 */
@androidx.annotation.OptIn(markerClass = [UnstableApi::class])
internal class Profile5Renderer(
    private val app: Context, selector: MediaCodecSelector, joiningMs: Long, fallback: Boolean,
    private val events: Handler, private val listener: VideoRendererEventListener, dropped: Int,
    private val session: String?
) : MediaCodecVideoRenderer(app, selector, joiningMs, fallback, events,
    object : VideoRendererEventListener {
        // Java default methods are not forwarded by Kotlin interface delegation.
        override fun onVideoEnabled(counters: androidx.media3.exoplayer.DecoderCounters) =
            listener.onVideoEnabled(counters)
        override fun onVideoDisabled(counters: androidx.media3.exoplayer.DecoderCounters) =
            listener.onVideoDisabled(counters)
        override fun onVideoDecoderInitialized(name: String, startedMs: Long, elapsedMs: Long) =
            listener.onVideoDecoderInitialized(name, startedMs, elapsedMs)
        override fun onVideoDecoderReleased(name: String) = listener.onVideoDecoderReleased(name)
        override fun onVideoInputFormatChanged(format: Format, reuse: androidx.media3.exoplayer.DecoderReuseEvaluation?) =
            listener.onVideoInputFormatChanged(format, reuse)
        override fun onVideoSizeChanged(size: androidx.media3.common.VideoSize) =
            listener.onVideoSizeChanged(size)
        override fun onDroppedFrames(count: Int, elapsedMs: Long) =
            listener.onDroppedFrames(count, elapsedMs)
        override fun onVideoFrameProcessingOffset(totalUs: Long, count: Int) =
            listener.onVideoFrameProcessingOffset(totalUs, count)
        override fun onVideoCodecError(error: Exception) = listener.onVideoCodecError(error)
        override fun onVideoCodecParametersChanged(parameters: androidx.media3.exoplayer.CodecParameters) =
            listener.onVideoCodecParametersChanged(parameters)

        // The codec writes to a private SurfaceTexture. Notify PlayerView only
        // when EGL has swapped the actual output Surface.
        override fun onRenderedFirstFrame(output: Any, renderTimeMs: Long) = Unit
    }, dropped) {
    private var target: Surface? = null
    private var gl: Profile5Surface? = null
    private val reader = Profile5Rpu()
    private val frames = linkedMapOf<Long, Profile5Rpu.Frame>()
    private var stream: Format? = null

    companion object {
        private val supported = Regex("""(?:dvhe|dvh1)\.0?5\.[0-9]{2}""", RegexOption.IGNORE_CASE)
        internal fun accepts(format: Format) = format.sampleMimeType == MimeTypes.VIDEO_DOLBY_VISION &&
            supported.matches(format.codecs.orEmpty()) && format.cryptoType == C.CRYPTO_TYPE_NONE &&
            format.drmInitData == null
    }

    private fun codecs(selector: MediaCodecSelector): List<MediaCodecInfo> =
        selector.getDecoderInfos(MimeTypes.VIDEO_H265, false, false).filter { info ->
            info.hardwareAccelerated && info.capabilities?.profileLevels?.any {
                it.profile == CodecProfileLevel.HEVCProfileMain10 ||
                    it.profile == CodecProfileLevel.HEVCProfileMain10HDR10 ||
                    it.profile == CodecProfileLevel.HEVCProfileMain10HDR10Plus
            } == true
        }

    override fun supportsFormat(selector: MediaCodecSelector, format: Format): Int {
        if (!accepts(format)) return RendererCapabilities.create(C.FORMAT_UNSUPPORTED_TYPE)
        if (selector.getDecoderInfos(MimeTypes.VIDEO_DOLBY_VISION, false, false).isNotEmpty() ||
            codecs(selector).isEmpty()) return RendererCapabilities.create(C.FORMAT_UNSUPPORTED_SUBTYPE)
        return RendererCapabilities.create(C.FORMAT_HANDLED, RendererCapabilities.ADAPTIVE_NOT_SEAMLESS,
            RendererCapabilities.TUNNELING_NOT_SUPPORTED)
    }

    override fun getDecoderInfos(selector: MediaCodecSelector, format: Format, requiresSecureDecoder: Boolean) =
        if (requiresSecureDecoder || !accepts(format)) emptyList() else codecs(selector)

    override fun getMediaCodecConfiguration(codecInfo: MediaCodecInfo, format: Format, crypto: MediaCrypto?,
                                            rate: Float): MediaCodecAdapter.Configuration {
        check(accepts(format) && crypto == null && gl != null)
        stream = format
        // The raw IPT codes must go straight to GL_EXT_YUV_target. Never
        // publish this intermediate format as an HDR10/SDR video track.
        val raw = format.buildUpon().setSampleMimeType(MimeTypes.VIDEO_H265)
            .setCodecs(null).setColorInfo(null).build()
        return super.getMediaCodecConfiguration(codecInfo, raw, null, rate).also {
            it.mediaFormat.setInteger(MediaFormat.KEY_PROFILE, CodecProfileLevel.HEVCProfileMain10)
        }
    }

    override fun handleMessage(messageType: Int, message: Any?) {
        if (messageType != Renderer.MSG_SET_VIDEO_OUTPUT) return super.handleMessage(messageType, message)
        target = message as? Surface
        try { gl?.change(target) } catch (e: Exception) {
            throw createRendererException(e, stream, PlaybackException.ERROR_CODE_VIDEO_FRAME_PROCESSING_FAILED)
        }
    }

    override fun onEnabled(joining: Boolean, mayRenderStartOfStream: Boolean) {
        super.onEnabled(joining, mayRenderStartOfStream)
        val display = Profile5Surface(app, session) { output ->
            val time = SystemClock.elapsedRealtime()
            events.post { if (output.isValid) listener.onRenderedFirstFrame(output, time) }
        }
        gl = display
        try {
            super.handleMessage(Renderer.MSG_SET_VIDEO_OUTPUT, display.open(target))
            RuntimeDiagnostics.record("PLAYBACK", "DV5_DISPLAY_READY", session = session)
        } catch (e: Exception) {
            display.close()
            gl = null
            throw createRendererException(e, stream, PlaybackException.ERROR_CODE_VIDEO_FRAME_PROCESSING_FAILED)
        }
    }

    override fun onQueueInputBuffer(buffer: DecoderInputBuffer) {
        val metadata = buffer.data?.let { reader.read(it) }
        if (metadata == null || gl?.failed != false) {
            RuntimeDiagnostics.record("PLAYBACK", "DV5_FRAME_REJECTED", "STAGE" to reader.stage.toLong(),
                session = session)
            throw createRendererException(IllegalStateException("Profile 5 frame unavailable"),
                stream, PlaybackException.ERROR_CODE_VIDEO_FRAME_PROCESSING_FAILED)
        }
        if (frames.size >= 96) frames.remove(frames.keys.first())
        frames[buffer.timeUs] = metadata
        super.onQueueInputBuffer(buffer)
    }

    private fun schedule(timeUs: Long, releaseNs: Long) {
        val data = frames.remove(timeUs) ?: frames.remove(timeUs + outputStreamOffsetUs)
        if (data == null) {
            RuntimeDiagnostics.record("PLAYBACK", "DV5_TIMESTAMP_MISSING", session = session)
            throw createRendererException(IllegalStateException("Missing frame metadata"),
                stream, PlaybackException.ERROR_CODE_VIDEO_FRAME_PROCESSING_FAILED)
        }
        gl?.enqueue(timeUs, releaseNs, data)
    }

    override fun renderOutputBufferV21(codec: MediaCodecAdapter, index: Int, presentationTimeUs: Long, releaseTimeNs: Long) {
        schedule(presentationTimeUs, releaseTimeNs)
        super.renderOutputBufferV21(codec, index, presentationTimeUs, releaseTimeNs)
    }

    override fun renderOutputBuffer(codec: MediaCodecAdapter, index: Int, presentationTimeUs: Long) {
        schedule(presentationTimeUs, 0L)
        super.renderOutputBuffer(codec, index, presentationTimeUs)
    }

    override fun onPositionReset(positionUs: Long, joining: Boolean, sampleStreamIsResetToKeyFrame: Boolean) {
        super.onPositionReset(positionUs, joining, sampleStreamIsResetToKeyFrame)
        frames.clear()
        reader.reset()
        gl?.flush()
    }

    override fun onDisabled() {
        try {
            super.onDisabled()
            super.handleMessage(Renderer.MSG_SET_VIDEO_OUTPUT, null)
        } finally {
            reader.reset()
            frames.clear()
            gl?.close()
            gl = null
            stream = null
        }
    }

    override fun onRelease() {
        try { super.onRelease() } finally { gl?.close(); gl = null; target = null }
    }
}
