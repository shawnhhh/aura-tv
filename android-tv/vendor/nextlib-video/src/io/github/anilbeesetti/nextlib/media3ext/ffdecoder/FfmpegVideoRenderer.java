/* NextLib v1.11.1-0.17.0 (Anil Kumar Beesetti and contributors), GPL-3.0.
 * HERRIN 2026-12-14, Media3 1.9 video integration. See vendor/nextlib-video/README.md.
 */
package io.github.anilbeesetti.nextlib.media3ext.ffdecoder;

import static java.lang.Runtime.getRuntime;

import android.os.Handler;
import android.view.Surface;
import androidx.annotation.Nullable;
import androidx.media3.common.C;
import androidx.media3.common.Format;
import androidx.media3.common.ColorInfo;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.util.TraceUtil;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.common.util.Util;
import androidx.media3.decoder.CryptoConfig;
import androidx.media3.decoder.Decoder;
import androidx.media3.decoder.DecoderException;
import androidx.media3.decoder.DecoderInputBuffer;
import androidx.media3.decoder.VideoDecoderOutputBuffer;
import androidx.media3.exoplayer.RendererCapabilities;
import androidx.media3.exoplayer.video.DecoderVideoRenderer;
import androidx.media3.exoplayer.video.VideoRendererEventListener;


@UnstableApi
public final class FfmpegVideoRenderer extends DecoderVideoRenderer {

    private static final String TAG = "FfmpegVideoRenderer";

    private static final int DEFAULT_NUM_OF_INPUT_BUFFERS = 4;
    private static final int DEFAULT_NUM_OF_OUTPUT_BUFFERS = 4;
    /* Default size based on 720p resolution video compressed by a factor of two. */
    private static final int DEFAULT_INPUT_BUFFER_SIZE =
            Util.ceilDivide(1280, 64) * Util.ceilDivide(720, 64) * (64 * 64 * 3 / 2) / 2;

    /** The number of input buffers. */
    private final int numInputBuffers;
    /**
     * The number of output buffers. The renderer may limit the minimum possible value due to
     * requiring multiple output buffers to be dequeued at a time for it to make progress.
     */
    private final int numOutputBuffers;

    private final int threads;

    @Nullable private FfmpegVideoDecoder decoder;

    /**
     * Creates a new instance.
     *
     * @param allowedJoiningTimeMs The maximum duration in milliseconds for which this video renderer
     *     can attempt to seamlessly join an ongoing playback.
     * @param eventHandler A handler to use when delivering events to {@code eventListener}. May be
     *     null if delivery of events is not required.
     * @param eventListener A listener of events. May be null if delivery of events is not required.
     * @param maxDroppedFramesToNotify The maximum number of frames that can be dropped between
     *     invocations of {@link VideoRendererEventListener#onDroppedFrames(int, long)}.
     */
    public FfmpegVideoRenderer(
            long allowedJoiningTimeMs,
            @Nullable Handler eventHandler,
            @Nullable VideoRendererEventListener eventListener,
            int maxDroppedFramesToNotify) {
        this(
                allowedJoiningTimeMs,
                eventHandler,
                eventListener,
                maxDroppedFramesToNotify,
                /* threads= */ Math.min(4, getRuntime().availableProcessors()),
                DEFAULT_NUM_OF_INPUT_BUFFERS,
                DEFAULT_NUM_OF_OUTPUT_BUFFERS);
    }

    /**
     * Creates a new instance.
     *
     * @param allowedJoiningTimeMs The maximum duration in milliseconds for which this video renderer
     *     can attempt to seamlessly join an ongoing playback.
     * @param eventHandler A handler to use when delivering events to {@code eventListener}. May be
     *     null if delivery of events is not required.
     * @param eventListener A listener of events. May be null if delivery of events is not required.
     * @param maxDroppedFramesToNotify The maximum number of frames that can be dropped between
     *     invocations of {@link VideoRendererEventListener#onDroppedFrames(int, long)}.
     * @param threads Number of FFmpeg decoder worker threads.
     * @param numInputBuffers Number of input buffers.
     * @param numOutputBuffers Number of output buffers.
     */
    public FfmpegVideoRenderer(
            long allowedJoiningTimeMs,
            @Nullable Handler eventHandler,
            @Nullable VideoRendererEventListener eventListener,
            int maxDroppedFramesToNotify,
            int threads,
            int numInputBuffers,
            int numOutputBuffers) {
        super(allowedJoiningTimeMs, eventHandler, eventListener, maxDroppedFramesToNotify);
        this.threads = threads;
        this.numInputBuffers = numInputBuffers;
        this.numOutputBuffers = numOutputBuffers;
    }

    @Override
    public String getName() {
        return TAG;
    }

    @Override
    @RendererCapabilities.Capabilities
    public final int supportsFormat(Format format) {
        String mimeType = format.sampleMimeType;
        if (!MimeTypes.isVideo(mimeType)) return C.FORMAT_UNSUPPORTED_TYPE;
        if (format.cryptoType != C.CRYPTO_TYPE_NONE || format.drmInitData != null)
            return RendererCapabilities.create(C.FORMAT_UNSUPPORTED_DRM);
        if (!canDecode(format)) {
            return RendererCapabilities.create(C.FORMAT_UNSUPPORTED_SUBTYPE);
        } else {
            return RendererCapabilities.create(
                    C.FORMAT_HANDLED,
                    ADAPTIVE_NOT_SEAMLESS,
                    TUNNELING_NOT_SUPPORTED);
        }
    }


    // Surface YUV output is SDR. Never strip DRM or present HDR as SDR.
    public static boolean canDecode(Format format) {
        String mime = format.sampleMimeType;
        return MimeTypes.isVideo(mime) && !MimeTypes.VIDEO_DOLBY_VISION.equals(mime)
                && format.drmInitData == null && format.cryptoType == C.CRYPTO_TYPE_NONE
                && !ColorInfo.isTransferHdr(format.colorInfo)
                && (format.colorInfo == null || format.colorInfo.hdrStaticInfo == null)
                && FfmpegLibrary.supportsFormat(mime);
    }

    @Override
    protected void renderOutputBufferToSurface(VideoDecoderOutputBuffer outputBuffer, Surface surface)
            throws FfmpegDecoderException {
        try {
            if (decoder == null) {
                throw new FfmpegDecoderException(
                        "Failed to render output buffer to surface: decoder is not initialized.");
            }
            decoder.renderToSurface(outputBuffer, surface);
        } finally {
            outputBuffer.release();
        }
    }

    @Override
    protected Decoder<DecoderInputBuffer, ? extends VideoDecoderOutputBuffer, ? extends DecoderException> createDecoder(Format format, @Nullable CryptoConfig cryptoConfig) throws DecoderException {
        TraceUtil.beginSection("createFfmpegVideoDecoder");
        try {
            if (cryptoConfig != null || !canDecode(format))
                throw new FfmpegDecoderException("Video requires a platform decoder");
            // Let DecoderInputBuffer grow on demand instead of preallocating four
            // copies of a container-supplied maximum packet size.
            int size = format.maxInputSize <= 0 ? DEFAULT_INPUT_BUFFER_SIZE :
                    Math.min(DEFAULT_INPUT_BUFFER_SIZE, format.maxInputSize);
            decoder = new FfmpegVideoDecoder(numInputBuffers, numOutputBuffers, size, threads, format);
            return decoder;
        } finally {
            TraceUtil.endSection();
        }
    }

    @Override
    protected void setDecoderOutputMode(@C.VideoOutputMode int outputMode) {
        if (decoder != null) {
            decoder.setOutputMode(outputMode);
        }
    }

}
