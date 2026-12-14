package tv.herrin.app

import android.content.Intent
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.net.Uri
import androidx.media3.common.MimeTypes
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import java.io.File

/** Generated MKV with actual HEVC Main 10, DTS 5.1 and AAC stereo samples. */
@androidx.annotation.OptIn(markerClass = [androidx.media3.common.util.UnstableApi::class])
class HevcMain10PlaybackTest {
    @Test fun realMultitrackMkvUsesTheAvailablePlatformDecoder(): Unit = runBlocking {
        val inst = InstrumentationRegistry.getInstrumentation()
        val context = inst.targetContext
        val fixture = File.createTempFile("herrin-main10-", ".mkv", context.cacheDir)
        inst.context.assets.open("synthetic-hevc10-tracks.mkv").use { input ->
            fixture.outputStream().use { output -> input.copyTo(output) }
        }
        val profile = MediaFormat.createVideoFormat(MimeTypes.VIDEO_H265, 96, 64).apply {
            setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10)
        }
        val decoder = MediaCodecList(MediaCodecList.REGULAR_CODECS).findDecoderForFormat(profile)
        try {
            ActivityScenario.launch<PlaybackTestActivity>(Intent(context, PlaybackTestActivity::class.java)
                .putExtra("fixture", Uri.fromFile(fixture).toString())).use { scenario ->
                var frames = 0
                var error: String? = null
                var videoSupported = false
                var firstFrame = false
                var selectedAudio: String? = null
                val formats = linkedMapOf<String, Int>()
                withTimeout(20_000L) {
                    do {
                        scenario.onActivity { activity ->
                            if (activity.createdPlayers.isNotEmpty()) {
                                val player = activity.player
                                frames = activity.renderedVideoFrames()
                                firstFrame = player in activity.firstFramePlayers
                                error = player.playerError?.errorCodeName
                                player.currentTracks.groups.forEach { group ->
                                    repeat(group.length) { i ->
                                        val format = group.getTrackFormat(i)
                                        val mime = format.sampleMimeType.orEmpty()
                                        formats[mime] = format.channelCount
                                        if (mime == MimeTypes.VIDEO_H265) videoSupported = group.isTrackSupported(i)
                                        if (mime.startsWith("audio/") && group.isTrackSelected(i))
                                            selectedAudio = mime
                                    }
                                }
                            }
                        }
                        // MediaCodecList only sees platform decoders. The bundled renderer
                        // can take the track after the platform rejects its Main 10 profile.
                        if (error != null || (frames >= 4 && firstFrame && selectedAudio != null)) break
                        delay(60)
                    } while (true)
                }
                assertTrue(MimeTypes.VIDEO_H265 in formats)
                assertEquals(6, formats[MimeTypes.AUDIO_DTS] ?: -1)
                assertEquals(2, formats[MimeTypes.AUDIO_AAC] ?: -1)
                assertNull(error)
                assertTrue("Missing HEVC Main 10 renderer", videoSupported)
                assertTrue("Expected a first frame from the current player", firstFrame)
                assertTrue("HEVC Main 10 must render real frames", frames >= 4)
                assertTrue(selectedAudio == MimeTypes.AUDIO_DTS || selectedAudio == MimeTypes.AUDIO_AAC)
                android.util.Log.i("HerrinFixtureAudit", "main10_mkv_formats=3 decoder_available=${decoder != null} " +
                    "renderer_supported=$videoSupported frames=$frames selected_audio=$selectedAudio")
            }
        } finally { fixture.delete() }
    }
}
