package tv.herrin.app

import android.net.Uri
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.C
import androidx.media3.common.MimeTypes
import androidx.media3.ui.PlayerView
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.util.UUID

@androidx.annotation.OptIn(markerClass = [androidx.media3.common.util.UnstableApi::class])
class SubtitleMemory75Test {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun reopenOfflineThenMatchNextEpisodeAndRememberSidecarAndOff() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val context = inst.targetContext
        val channel = SubtitleKey.digest(UUID.randomUUID().toString())
        val video = File(context.cacheDir,"remember-75.mp4")
        inst.context.assets.open("playback-diagnostics/baseline-72.mp4").use { input ->
            video.outputStream().use { input.copyTo(it) }
        }
        val directory = File(context.cacheDir,"online-subtitles").apply { mkdirs() }
        fun subtitle(ep: Int, text: String): AuthorizedSubtitle {
            val file = File(directory,SubtitleKey.digest(channel,ep.toString()).take(20) + ".srt")
            file.writeText("1\n00:00:00,000 --> 00:00:29,000\n$text\n")
            return AuthorizedSubtitle("zh","Fixture",Uri.fromFile(file).toString(),0,MimeTypes.APPLICATION_SUBRIP)
        }
        val one = subtitle(1,"One")
        val two = subtitle(2,"Two")
        val sidecar = subtitle(3,"Sidecar")
        fun media(ep: Int) = PlaybackMedia(Uri.fromFile(video).toString(),subtitles = listOf(sidecar),
            subtitleScope = SubtitleKey.digest("ep",ep.toString()), subtitleChannel = channel,
            subtitleSeason = 1,subtitleEpisode = ep)
        fun release(ep: Int) = SubtitleRelease("Test Show","","",null,null,1,ep,null,null)
        fun sub(ep: Int) = OnlineSubtitleCandidate("xl:test$ep","Other.Release.S01E0$ep.WEB-DL","zh","srt",
            "https://example.org/test.srt","fixture",selectedSeason = 1,selectedEpisode = ep)
        var adapter: HerrinPlaybackAdapter? = null
        lateinit var view: PlayerView
        compose.setContent { AndroidView(factory = { PlayerView(it).also { v -> view = v; v.useController = false } }) }
        fun open(ep: Int): HerrinPlaybackAdapter {
            compose.runOnUiThread {
                view.player = null
                adapter?.close()
                adapter = HerrinPlaybackAdapter(context,media(ep),persistTrackPreferences = false)
                view.player = adapter!!.player
                adapter!!.start()
            }
            val next = requireNotNull(adapter)
            compose.waitUntil(20000) {
                var ready = false
                compose.runOnUiThread {
                    ready = (next.player.videoDecoderCounters?.renderedOutputBufferCount ?: 0) > 1 &&
                        PlaybackTransport.options(next.player,C.TRACK_TYPE_TEXT).isNotEmpty()
                }
                ready
            }
            return next
        }
        fun expect(player: HerrinPlaybackAdapter, text: String?) {
            compose.waitUntil(6000) {
                var match = false
                compose.runOnUiThread {
                    val cues = player.player.currentCues.cues
                    match = if (text == null) cues.isEmpty() else cues.singleOrNull()?.text?.toString() == text
                }
                match
            }
        }
        var searches = 0
        var downloads = 0
        fun restore(a: HerrinPlaybackAdapter, ep: Int) = runBlocking {
            // An IO continuation must not touch ExoPlayer on the calling worker.
            withContext(Dispatchers.Default) {
                a.subtitleClock.restore(release(ep),{ group,index ->
                    assertSame(android.os.Looper.getMainLooper(),android.os.Looper.myLooper())
                    PlaybackTransport.select(a.player,C.TRACK_TYPE_TEXT,group,index,a.manager::setTrack)
                },search = { service ->
                    assertEquals("xl",service)
                    searches++
                    listOf(sub(1),sub(2))
                },download = {
                    downloads++
                    assertEquals(sub(2),it)
                    two
                })
            }
        }
        try {
            val initial = open(1)
            runBlocking {
                withContext(Dispatchers.Default) {
                    assertTrue(initial.subtitleClock.attach(sub(1).id,one,sub(1)))
                }
                withContext(Dispatchers.Main) { initial.subtitleClock.adjust(-500) }
            }
            expect(initial,"One")
            val repeat = open(1)
            restore(repeat,1)
            expect(repeat,"One")
            assertEquals(-500L,repeat.subtitleClock.offset)
            assertEquals(0,searches)
            val second = open(2)
            restore(second,2)
            expect(second,"Two")
            assertEquals(0L,second.subtitleClock.offset)
            assertEquals(1,searches)
            assertEquals(1,downloads)
            assertNull(second.subtitleClock.restoreMessage)

            // The saved service has episodes 1 and 2 only. Do not attach
            // either to 3. Explain the empty result and keep manual tracks usable.
            val third = open(3)
            restore(third,3)
            compose.runOnUiThread {
                assertTrue(third.subtitleClock.candidates.isEmpty())
                assertTrue(third.subtitleClock.restoreMessage.orEmpty().contains("未找到本集字幕"))
                assertNull(third.subtitleClock.selected)
                val item = PlaybackTransport.options(third.player,C.TRACK_TYPE_TEXT).single()
                assertTrue(PlaybackTransport.select(third.player,C.TRACK_TYPE_TEXT,item.groupIndex,item.trackIndex,third.manager::setTrack))
                third.subtitleClock.rememberTrack(item.groupIndex,item.trackIndex)
                assertNull(third.subtitleClock.restoreMessage)
            }
            expect(third,"Sidecar")
            val native = open(1)
            restore(native,1)
            expect(native,"Sidecar")
            compose.runOnUiThread {
                assertTrue(PlaybackTransport.select(native.player,C.TRACK_TYPE_TEXT,-1,-1,native.manager::setTrack))
                native.subtitleClock.rememberTrack(-1,-1)
            }
            val off = open(2)
            restore(off,2)
            expect(off,null)
            assertEquals(2,searches)
            assertEquals(1,downloads)
        } finally {
            compose.runOnUiThread { view.player = null; adapter?.close() }
            listOf(one,two,sidecar).forEach { File(java.net.URI(it.uri)).delete() }
            video.delete()
        }
    }
}
