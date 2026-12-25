/*
 * Derived from FongMi/TV fongmi@5e191aaced194e5cac5668cc91908ecb65336222:
 * player/exo/{ExoUtil,ExoMediaSourceFactory}.java, player/media/MediaItemFactory.java.
 * Original author: FongMi. GPL-3.0; see android-tv/LICENSE-GPL-3.0.md.
 * 2026-11-01: explicit host Context/settings and published Media3 1.9.4 ABI adapter.
 * This ports the compatible source paths; it does NOT claim the unavailable patched
 * Media3/libass/mpv ABI has been supplied. See docs/m467/player-engine.md.
 */
package tv.herrin.app

import android.content.Context
import io.github.anilbeesetti.nextlib.media3ext.ffdecoder.FfmpegVideoRenderer
import io.github.anilbeesetti.nextlib.media3ext.ffdecoder.FfmpegAudioRenderer
import tv.herrin.app.nativeplayback.FongMiPlaybackAdapter
import android.net.Uri
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.upstream.DefaultAllocator
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import com.fongmi.android.tv.player.exo.ExoMediaSourceFactory
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector

@androidx.annotation.OptIn(markerClass = [UnstableApi::class])
internal object FongMiExoPlayerFactory {
    /** Host settings replace upstream App/PlayerSetting/DecodeSetting globals. */
    data class Settings(
        val bufferMultiplier: Int = 1,
        val preferAac: Boolean = false,
        val tunneling: Boolean = false,
        val preferredTextLanguages: List<String> = listOf("zh", "zho", "chi"),
        // MediaCodec initialization fallback is independent of the software renderers.
        val platformDecoderFallback: Boolean = true
    ) {
        init { require(bufferMultiplier in 1..10) }
    }

    // Media3's automatic streaming target for HEVC + EAC3 exceeds 137 MiB.
    // Leave room for the UI, decoders and the burst that can be delivered
    // between two load-control checks as an MKV audio group catches up.
    internal fun streamingTargetBytes(heapBytes: Long, scheme: String?): Int? {
        if (scheme != "http" && scheme != "https") return null
        val mib = 1024L * 1024
        if (heapBytes !in 1L..256L * mib) return null
        return ((heapBytes / (4 * mib)).coerceIn(8, 64) * mib).toInt()
    }

    fun create(
        context: Context,
        media: PlaybackMedia,
        settings: Settings = Settings(),
        audioController: AudioSpeedController? = null,
        subtitles: SubtitleClock? = null,
        decoders: SessionDecoders = SessionDecoders(media.diagnosticSessionId),
        interleaveBytes: java.util.concurrent.atomic.AtomicLong? = null
    ): ExoPlayer {
        // The existing Compose surface, MediaSession, remote controls and
        // recovery retain sole ownership of this player. Reuse the native
        // adapter's resolved-URI boundary; never allocate a second Exo.
        // Local file fixtures exercise the real decoder in instrumentation.
        // Production Spider/CMS HTTP(S) routes still pass the shared adapter
        // boundary; do not reject Media3's legitimate local test media here.
        val scheme = Uri.parse(media.uri).scheme?.lowercase(java.util.Locale.ROOT)
        when (scheme) {
            "http", "https" -> FongMiPlaybackAdapter.requireResolvedMediaUrl(media.uri)
            "file" -> Unit // Local decoder fixture; not a Spider/playerContent route.
            else -> throw IllegalArgumentException("Unsupported media URI scheme")
        }
        val appContext = context.applicationContext
        val renderers = object : DefaultRenderersFactory(appContext) {
            override fun buildVideoRenderers(
                context: Context, mode: Int,
                selector: androidx.media3.exoplayer.mediacodec.MediaCodecSelector,
                fallback: Boolean, handler: android.os.Handler,
                listener: androidx.media3.exoplayer.video.VideoRendererEventListener,
                joiningMs: Long, out: ArrayList<androidx.media3.exoplayer.Renderer>
            ) {
                super.buildVideoRenderers(context, mode, selector, fallback, handler, listener, joiningMs, out)
                // Media3 maps a handled track to the first capable renderer.
                // Leave platform codecs first, including OEM HDR and secure paths.
                out.add(Profile5Renderer(context, selector, joiningMs, fallback, handler, listener,
                    MAX_DROPPED_VIDEO_FRAME_COUNT_TO_NOTIFY, media.diagnosticSessionId))
                out.add(FfmpegVideoRenderer(
                    joiningMs, handler, listener, MAX_DROPPED_VIDEO_FRAME_COUNT_TO_NOTIFY))
            }

            override fun buildAudioRenderers(
                context: Context, mode: Int,
                selector: androidx.media3.exoplayer.mediacodec.MediaCodecSelector,
                fallback: Boolean, sink: AudioSink, handler: android.os.Handler,
                listener: androidx.media3.exoplayer.audio.AudioRendererEventListener,
                out: ArrayList<androidx.media3.exoplayer.Renderer>
            ) {
                super.buildAudioRenderers(context, mode, selector, fallback, sink, handler, listener, out)
                // Keep hardware and passthrough first. PCM uses the same sink and speed controller.
                out.add(FfmpegAudioRenderer(handler, listener, sink))
            }

            override fun buildTextRenderers(
                context: Context, output: androidx.media3.exoplayer.text.TextOutput, looper: android.os.Looper,
                mode: Int, out: ArrayList<androidx.media3.exoplayer.Renderer>
            ) {
                val first = out.size
                super.buildTextRenderers(context, subtitles?.route(output) ?: output, looper, mode, out)
                if (subtitles != null) for (i in first until out.size) out[i] = subtitles.wrap(out[i])
            }
            override fun buildAudioSink(
                context: Context,
                enableFloatOutput: Boolean,
                enableAudioOutputPlaybackParams: Boolean
            ): AudioSink {
                val sink = DefaultAudioSink.Builder(context)
                    .setEnableFloatOutput(enableFloatOutput)
                    .setEnableAudioOutputPlaybackParameters(enableAudioOutputPlaybackParams)
                    .build()
                return if (audioController != null) SwitchableAudioSink(sink, audioController) else sink
            }
        }
            .setMediaCodecSelector(decoders)
            .setEnableDecoderFallback(settings.platformDecoderFallback)
            .setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON)
        val selector = DefaultTrackSelector(appContext)
        selector.setParameters(selector.buildUponParameters().apply {
            setTunnelingEnabled(settings.tunneling)
            setPreferredTextLanguages(*settings.preferredTextLanguages.toTypedArray())
            if (settings.preferAac) setPreferredAudioMimeType("audio/mp4a-latm")
        }.build())
        val buffer = settings.bufferMultiplier
        // Use the same allocator as Media3's builder. Observe it out of band:
        // Kotlin interface delegation skips Java default LoadControl methods.
        val allocator = DefaultAllocator(true, C.DEFAULT_BUFFER_SEGMENT_SIZE)
        val loadControl = DefaultLoadControl.Builder()
            .setAllocator(allocator)
            .apply {
                val heap = Runtime.getRuntime().maxMemory()
                streamingTargetBytes(heap, scheme)?.let { bytes ->
                    setTargetBufferBytes(bytes)
                    RuntimeDiagnostics.record("PLAYBACK", "STREAM_BUFFER_TARGET",
                        "HEAP" to heap, "BYTES" to bytes.toLong(), session = media.diagnosticSessionId)
                }
            }
            .setBufferDurationsMsForStreaming(
                DefaultLoadControl.DEFAULT_MIN_BUFFER_MS * buffer,
                DefaultLoadControl.DEFAULT_MAX_BUFFER_MS * buffer,
                DefaultLoadControl.DEFAULT_BUFFER_FOR_PLAYBACK_MS,
                DefaultLoadControl.DEFAULT_BUFFER_FOR_PLAYBACK_AFTER_REBUFFER_MS)
            .setBufferDurationsMsForLocalPlayback(
                DefaultLoadControl.DEFAULT_MIN_BUFFER_FOR_LOCAL_PLAYBACK_MS * buffer,
                DefaultLoadControl.DEFAULT_MAX_BUFFER_FOR_LOCAL_PLAYBACK_MS * buffer,
                DefaultLoadControl.DEFAULT_BUFFER_FOR_PLAYBACK_FOR_LOCAL_PLAYBACK_MS,
                DefaultLoadControl.DEFAULT_BUFFER_FOR_PLAYBACK_AFTER_REBUFFER_FOR_LOCAL_PLAYBACK_MS)
            .build()
        return ExoPlayer.Builder(appContext, renderers)
            .setTrackSelector(selector)
            .setLoadControl(loadControl)
            .setMediaSourceFactory(mediaSourceFactory(appContext, media, interleaveBytes))
            .build().apply {
                addAnalyticsListener(decoders)
                addAnalyticsListener(object : AnalyticsListener {
                    private var reports = 0
                    override fun onIsLoadingChanged(eventTime: AnalyticsListener.EventTime, isLoading: Boolean) {
                        if (isLoading || reports >= 3 || eventTime.totalBufferedDurationMs >= 500L) return
                        val allocated = allocator.totalBytesAllocated
                        if (allocated == 0) return
                        reports++
                        RuntimeDiagnostics.record("PLAYBACK", "SHORT_BUFFER_LOAD_STOP",
                            "ALLOCATED" to allocated.toLong(), "BUFFERED_MS" to eventTime.totalBufferedDurationMs,
                            session = media.diagnosticSessionId)
                    }
                })
                setAudioAttributes(AudioAttributes.DEFAULT, true)
                setHandleAudioBecomingNoisy(true)
                playWhenReady = true
            }
    }

    fun mediaSourceFactory(context: Context, media: PlaybackMedia,
                           interleaveBytes: java.util.concurrent.atomic.AtomicLong? = null): ExoMediaSourceFactory {
        // Request credentials remain per playback session. A global shared factory or
        // an upstream shared URL-only cache would cross Herrin's authorization boundary.
        val standard = ExoMediaSourceFactory.createDefaultExtractorsFactory()
        val extractors = PlaybackVideoExtractors(standard, context.applicationContext, media.diagnosticSessionId, interleaveBytes)
        return ExoMediaSourceFactory(DefaultDataSource.Factory(context, httpDataSourceFactory(media)), extractors).apply {
            setLoadErrorHandlingPolicy(object : DefaultLoadErrorHandlingPolicy(4) {
                override fun getRetryDelayMsFor(info: LoadErrorHandlingPolicy.LoadErrorInfo): Long {
                    val status = PlaybackFailureHints.causes(info.exception)
                        .filterIsInstance<HttpDataSource.InvalidResponseCodeException>()
                        .firstOrNull()?.responseCode
                    // A missing asset, revoked credential or another final 4xx
                    // cannot be fixed by reloading the same URL or rendition.
                    if (status != null && status in 400..499 && status != 408) return C.TIME_UNSET
                    return super.getRetryDelayMsFor(info)
                }

                override fun getFallbackSelectionFor(options: LoadErrorHandlingPolicy.FallbackOptions,
                    info: LoadErrorHandlingPolicy.LoadErrorInfo): LoadErrorHandlingPolicy.FallbackSelection? = null
            })
        }
    }

    /** Same HTTP request stack/settings for the player and opt-in real-source diagnostics. */
    internal fun httpDataSourceFactory(media: PlaybackMedia): HttpDataSource.Factory =
        if (media.mediaId?.startsWith("spider/") == true ||
            tv.herrin.app.nativeplayback.NativeFongMiRoute.isNativeProxy(media.uri))
            androidx.media3.datasource.okhttp.OkHttpDataSource.Factory(SpiderMediaTransport(media).client())
        else
        DefaultHttpDataSource.Factory()
            .setAllowCrossProtocolRedirects(media.allowHttpRedirects ||
                tv.herrin.app.nativeplayback.NativeFongMiRoute.isNativeProxy(media.uri))
            .setConnectTimeoutMs(15_000)
            .setReadTimeoutMs(20_000)
            .setDefaultRequestProperties(FongMiPlaybackItemSupport.extractHeaders(mediaItem(media)))

    fun mediaItem(media: PlaybackMedia, uri: String = media.uri,
                  mimeOverride: String? = media.declaredMime): MediaItem =
        com.fongmi.android.tv.player.media.MediaItemFactory.from(
            com.fongmi.android.tv.player.media.PlaySpec(media.mediaId ?: "resolved", media, uri, mimeOverride))
}
