package tv.herrin.app

import android.net.Uri
import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.*
import androidx.media3.ui.PlayerView
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.io.File

@androidx.annotation.OptIn(markerClass = [androidx.media3.common.util.UnstableApi::class])
class SubtitleTimeline73Test {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val srt = "1\n00:00:00,000 --> 00:00:04,000\nOpening\n\n2\n00:00:19,000 --> 00:00:21,000\nMiddle\n\n3\n00:00:21,000 --> 00:00:28,000\nNext\n"
    @Test fun media3ParsesKnownIntervalsInAllFourFormats() {
        val vtt = "WEBVTT\n\n00:00:19.000 --> 00:00:21.000\nMiddle\n"
        val ass = "[Script Info]\nScriptType: v4.00+\n[Events]\nFormat: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text\nDialogue: 0,0:00:19.00,0:00:21.00,Default,,0,0,0,,Middle\n"
        for ((src, mime) in listOf(srt to MimeTypes.APPLICATION_SUBRIP,vtt to MimeTypes.TEXT_VTT,
            ass to MimeTypes.TEXT_SSA,ass.replace("Layer","Marked").replace("v4.00+","v4.00") to MimeTypes.TEXT_SSA)) {
            val parsed = SubtitleTimeline.parse(src.toByteArray(),mime)
            assertEquals("Middle",parsed.cues(20_000,0).single().text.toString())
            assertTrue(parsed.cues(19_200,500).isEmpty())
            assertEquals("Middle",parsed.cues(18_900,-100).single().text.toString())
        }
    }

    @Test fun attachSeekPauseAndSpeedUsePresentationTimeWithoutReplacingTheItem() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val context = inst.targetContext
        val video = File(context.cacheDir,"subtitle-73.mp4")
        inst.context.assets.open("playback-diagnostics/baseline-72.mp4").use { input ->
            video.outputStream().use { input.copyTo(it) }
        }
        val subFile = File(File(context.cacheDir,"online-subtitles").apply { mkdirs() },"controlled.srt")
        subFile.writeText(srt)
        val sub = AuthorizedSubtitle("en","controlled",Uri.fromFile(subFile).toString(),0,MimeTypes.APPLICATION_SUBRIP)
        val media = PlaybackMedia(Uri.fromFile(video).toString(),subtitleScope = java.util.UUID.randomUUID().toString())
        lateinit var adapter: HerrinPlaybackAdapter
        lateinit var view: PlayerView
        compose.runOnUiThread { adapter = HerrinPlaybackAdapter(context,media,persistTrackPreferences = false) }
        val player = adapter.player
        val clock = adapter.subtitleClock
        fun attach(id: String = "controlled") = runBlocking { withContext(Dispatchers.Main) { clock.attach(id,sub) } }
        fun expect(label: String) {
            compose.waitUntil(5000) {
                var displayed = false
                compose.runOnUiThread {
                    displayed = view.subtitleView?.isShown == true &&
                        player.currentCues.cues.singleOrNull()?.text?.toString() == label
                }
                displayed
            }
        }
        try {
            compose.setContent { AndroidView(factory = { PlayerView(it).also { v ->
                view = v
                v.useController = false
                v.player = player
            } }) }
            compose.runOnUiThread { adapter.start() }
            compose.waitUntil(20000) {
                var rendered = false
                compose.runOnUiThread { rendered = (player.videoDecoderCounters?.renderedOutputBufferCount ?: 0) > 2 }
                rendered
            }
            compose.runOnUiThread { player.pause(); player.seekTo(0) }
            assertTrue(attach())
            expect("Opening")
            var item: MediaItem? = null
            compose.runOnUiThread {
                clock.useNative()
                player.seekTo(20000)
                player.setPlaybackSpeed(1.5f)
                item = player.currentMediaItem
            }
            assertTrue(attach())
            assertTrue(attach())
            expect("Middle")
            compose.runOnUiThread {
                assertSame(item,player.currentMediaItem)
                assertFalse(player.playWhenReady)
                assertEquals(1.5f,player.playbackParameters.speed,0.01f)
                assertEquals(20000L,player.currentPosition)
                clock.adjust(-500)
                clock.adjust(-500)
            }
            expect("Next")
            // Identical bytes with a different provider identifier must not share calibration.
            assertTrue(attach("another-selection"))
            expect("Middle")
            compose.runOnUiThread {
                assertEquals(0L,clock.offset)
                clock.adjust(100)
                assertEquals(100L,clock.offset)
                clock.adjust(null)
            }
            assertTrue(attach())
            expect("Next")
            compose.runOnUiThread {
                assertEquals(-1000L,clock.offset)
                assertEquals(20000L,player.currentPosition)
                assertFalse(player.playWhenReady)
                assertSame(item,player.currentMediaItem)
                clock.adjust(null)
            }
            expect("Middle")
            compose.runOnUiThread { player.play() }
            expect("Next")
            compose.runOnUiThread { player.pause(); player.seekTo(1000) }
            expect("Opening")
            SystemClock.sleep(250)
            expect("Opening")
        } finally {
            compose.runOnUiThread { view.player = null; adapter.close() }
            subFile.delete()
            video.delete()
        }
    }
}
