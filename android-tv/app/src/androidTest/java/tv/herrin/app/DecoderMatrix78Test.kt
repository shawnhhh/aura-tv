/* SPDX-License-Identifier: GPL-3.0-only */
package tv.herrin.app

import android.net.Uri
import android.os.SystemClock
import android.view.SurfaceView
import androidx.activity.ComponentActivity
import androidx.media3.common.C
import androidx.media3.common.ColorInfo
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.mediacodec.MediaCodecInfo
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import io.github.anilbeesetti.nextlib.media3ext.ffdecoder.FfmpegVideoRenderer
import java.io.File
import org.junit.Assert.*
import org.junit.Test

/** All fixtures are generated from testsrc2 and a sine wave. Only the test
 * selector removes platform audio/video codecs to model a TV without that decoder. */
@androidx.annotation.OptIn(markerClass = [UnstableApi::class])
class DecoderMatrix78Test {
    @Test fun high10AvcAndAacWithSeek() = decode("high10.mp4", MimeTypes.VIDEO_H264, MimeTypes.AUDIO_AAC, seek = true)
    @Test fun main10HevcAndDts() = decode("main10.mkv", MimeTypes.VIDEO_H265, MimeTypes.AUDIO_DTS)
    @Test fun av1Dav1dAndEac3() = decode("av1.mkv", MimeTypes.VIDEO_AV1, MimeTypes.AUDIO_E_AC3)
    @Test fun vp8AndVorbis() = decode("vp8.webm", MimeTypes.VIDEO_VP8, MimeTypes.AUDIO_VORBIS)
    @Test fun vp9AndOpus() = decode("vp9.webm", MimeTypes.VIDEO_VP9, MimeTypes.AUDIO_OPUS)
    @Test fun mpeg2AndAc3TransportStream() = decode("mpeg2.ts", MimeTypes.VIDEO_MPEG2, MimeTypes.AUDIO_AC3)
    @Test fun avcAndFlac() = decode("avc-flac.mkv", MimeTypes.VIDEO_H264, MimeTypes.AUDIO_FLAC)
    @Test fun avcAndTrueHd() = decode("avc-truehd.mkv", MimeTypes.VIDEO_H264, MimeTypes.AUDIO_TRUEHD)
    @Test fun avcAndMp3() = decode("avc-mp3.mkv", MimeTypes.VIDEO_H264, MimeTypes.AUDIO_MPEG)

    @Test fun failedPlatformInitPreparesSameItemOnceAndProducesFrames() =
        decode("avc-mp3.mkv", MimeTypes.VIDEO_H264, MimeTypes.AUDIO_MPEG, breakInit = true)

    @Test fun defaultSelectorHandlesRealHigh10AndProducesFrames() =
        decode("high10.mp4", MimeTypes.VIDEO_H264, MimeTypes.AUDIO_AAC, automatic = true)

    @Test fun protectedHdrAndDolbyAreNeverClaimedBySdrRenderer() {
        val f = Format.Builder().setSampleMimeType(MimeTypes.VIDEO_H265)
        assertTrue(FfmpegVideoRenderer.canDecode(f.build()))
        assertFalse(FfmpegVideoRenderer.canDecode(f.setCryptoType(C.CRYPTO_TYPE_FRAMEWORK).build()))
        f.setCryptoType(C.CRYPTO_TYPE_NONE)
        for (transfer in listOf(C.COLOR_TRANSFER_HLG, C.COLOR_TRANSFER_ST2084))
            assertFalse(FfmpegVideoRenderer.canDecode(f.setColorInfo(ColorInfo.Builder().setColorTransfer(transfer).build()).build()))
        for (profile in listOf("dvhe.05.06","dvhe.07.06","dvhe.08.06"))
            assertFalse(FfmpegVideoRenderer.canDecode(Format.Builder().setSampleMimeType(MimeTypes.VIDEO_DOLBY_VISION)
                .setCodecs(profile).build()))
    }

    private fun decode(asset: String, video: String, audio: String, seek: Boolean = false,
                       breakInit: Boolean = false, automatic: Boolean = false) {
        val inst = InstrumentationRegistry.getInstrumentation()
        val context = inst.targetContext
        val sample = File.createTempFile("matrix-", "." + asset.substringAfterLast('.'), context.cacheDir)
        try {
            inst.context.assets.open("decoders/$asset").use { input -> sample.outputStream().use { input.copyTo(it) } }
            ActivityScenario.launch(ComponentActivity::class.java).use { scenario ->
                lateinit var surface: SurfaceView
                scenario.onActivity { surface = SurfaceView(it); it.setContentView(surface) }
                var viewReady = false
                val until = SystemClock.elapsedRealtime() + 6000
                while (!viewReady && SystemClock.elapsedRealtime() < until) {
                    scenario.onActivity { viewReady = surface.holder.surface.isValid }
                    if (!viewReady) SystemClock.sleep(25)
                }
                assertTrue(viewReady)
                val platform = MediaCodecSelector { mime, secure, tunnel ->
                    val codecs = MediaCodecSelector.DEFAULT.getDecoderInfos(mime,secure,tunnel)
                    when {
                        secure || tunnel || automatic -> codecs
                        MimeTypes.isAudio(mime) && !breakInit -> emptyList()
                        !MimeTypes.isVideo(mime) -> codecs
                        !breakInit -> emptyList()
                        // Advertise actual capabilities under a nonexistent test-only
                        // name. Android will reject initialization, firing a renderer error.
                        else -> codecs.take(1).map { info -> MediaCodecInfo.newInstance(
                            "OMX.herrin.nonexistent.decoder",mime,info.codecMimeType,info.capabilities,
                            info.hardwareAccelerated,info.softwareOnly,info.vendor,false,false) }
                    }
                }
                val decoders = SessionDecoders(null, platform)
                val controller = AudioSpeedController().apply { setAllowPassthrough(false) }
                val media = PlaybackMedia(Uri.fromFile(sample).toString())
                lateinit var p: ExoPlayer
                var name = ""
                var audioDecoder = ""
                var first = 0
                var retries = 0
                var terminal = 0
                var frames = 0
                var sound = 0
                var actualVideo: String? = null
                var actualAudio: String? = null
                scenario.onActivity { activity ->
                    p = FongMiExoPlayerFactory.create(activity,media,audioController=controller,decoders=decoders)
                    p.setVideoSurfaceView(surface)
                    p.addAnalyticsListener(object : AnalyticsListener {
                        override fun onVideoDecoderInitialized(eventTime: AnalyticsListener.EventTime, decoderName: String,
                                                               initializedTimestampMs: Long, initializationDurationMs: Long) {
                            name = decoderName
                        }
                        override fun onAudioDecoderInitialized(eventTime: AnalyticsListener.EventTime, decoderName: String,
                                                               initializedTimestampMs: Long, initializationDurationMs: Long) {
                            audioDecoder = decoderName
                        }
                    })
                    p.addListener(object : Player.Listener {
                        override fun onRenderedFirstFrame() { first++ }
                        override fun onPlayerError(error: PlaybackException) {
                            if (decoders.recover(p,error,controller)) retries++ else terminal = error.errorCode
                        }
                    })
                    p.setMediaItem(FongMiExoPlayerFactory.mediaItem(media), if (breakInit) 800L else 0L)
                    p.setPlaybackSpeed(1.25f)
                    p.prepare()
                }
                try {
                    val limit = SystemClock.elapsedRealtime() + 15000
                    var sought = false
                    var done = false
                    while (!done && terminal == 0 && SystemClock.elapsedRealtime() < limit) {
                        scenario.onActivity {
                            frames = p.videoDecoderCounters?.renderedOutputBufferCount ?: frames
                            sound = p.audioDecoderCounters?.renderedOutputBufferCount ?: sound
                            actualVideo = p.videoFormat?.sampleMimeType ?: actualVideo
                            actualAudio = p.audioFormat?.sampleMimeType ?: actualAudio
                            if (frames >= 3 && sound > 0 && first > 0) {
                                if (seek && !sought) {
                                    p.seekTo(1750)
                                    sought = true
                                } else done = !seek || (first >= 2 && p.currentPosition >= 1750)
                            }
                        }
                        if (!done) SystemClock.sleep(30)
                    }
                    val evidence = "$asset decoder=$name first=$first frames=$frames audio=$sound audioDecoder=$audioDecoder error=$terminal recoveries=$retries"
                    android.util.Log.i("HerrinFixtureAudit",evidence)
                    assertEquals(evidence,0,terminal)
                    assertTrue(evidence,done)
                    assertEquals(evidence,video,actualVideo)
                    assertEquals(evidence,audio,actualAudio)
                    if (!automatic) assertTrue(evidence,name.startsWith("ffmpeg",true))
                    if (!automatic && !breakInit) assertTrue(evidence,audioDecoder.startsWith("ffmpeg",true))
                    if (breakInit) assertEquals(evidence,1,retries)
                    scenario.onActivity {
                        assertEquals(Uri.fromFile(sample),p.currentMediaItem?.localConfiguration?.uri)
                        assertEquals(1.25f,p.playbackParameters.speed,0.01f)
                        assertTrue(p.playWhenReady)
                        if (breakInit) assertTrue(p.currentPosition >= 800L)
                    }
                } finally { scenario.onActivity { p.release() } }
            }
        } finally { sample.delete() }
    }
}
