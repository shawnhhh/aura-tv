package tv.herrin.app

import android.os.SystemClock
import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.io.File
import kotlinx.coroutines.runBlocking
import okhttp3.Credentials
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/** Actual sole decoder; neither root-direction nor focused-button holds may flush it repeatedly. */
class PlayerHoldPreviewTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    @Test fun directionAndButtonHoldPreviewWithoutSeekThenCommitOnceAndResume() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val file = File(inst.targetContext.cacheDir,"hold-original-72.mp4")
        inst.context.assets.open("playback-diagnostics/baseline-72.mp4").use { input -> file.outputStream().use { input.copyTo(it) } }
        try {
            checkTransport(PlaybackMedia(file.toURI().toString(),displayTitle="Original controlled seek fixture"))
        } finally { file.delete() }
    }

    @Test fun encryptedSmb3HoldsOnlySeekOnceOnRelease() = checkSmb(1445)
    @Test fun signedSmb2HoldsOnlySeekOnceOnRelease() = checkSmb(1446)

    private fun checkSmb(port: Int) {
        val account = HerrinSmbAccount("smb://10.0.2.2:$port/media", "herrinfixture",
            "OriginalFixtureOnly123", encryption = port == 1445)
        HerrinSmbSessions().use { sessions ->
            val uri = sessions.media(account,"Hold Timeline.2026.mp4")
            val selected = runBlocking { verifySelectedPersonalMedia(uri) } as PlaybackResult.Ready
            checkTransport(selected.media, pauseOnButton = true)
        }
    }

    @Test fun throttledWebDavSupportsPlayingAndPausedHolds() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val bytes = inst.context.assets.open("playback-diagnostics/baseline-72.mp4").use { it.readBytes() }
        val auth = Credentials.basic("fixture-user", "fixture-password")
        val requests = AtomicInteger()
        MockWebServer().use { server ->
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    if (request.getHeader("Authorization") != auth) return MockResponse().setResponseCode(401)
                    if (request.method == "PROPFIND" && request.path == "/dav/") return MockResponse()
                        .setResponseCode(207).setHeader("Content-Type","application/xml").setBody(
                            """<d:multistatus xmlns:d="DAV:"><d:response>
                                <d:href>/dav/Hold.Timeline.2026.mp4</d:href><d:propstat><d:prop>
                                <d:resourcetype/></d:prop></d:propstat></d:response></d:multistatus>""")
                    if (request.path != "/dav/Hold.Timeline.2026.mp4") return MockResponse().setResponseCode(404)
                    requests.incrementAndGet()
                    val range = request.getHeader("Range")
                    val window = runCatching { SmbByteRange.parse(range, bytes.size.toLong()) }.getOrNull()
                        ?: return MockResponse().setResponseCode(416)
                    val response = MockResponse().setHeader("Content-Type","video/mp4")
                        .setHeader("Accept-Ranges","bytes")
                        .setBody(Buffer().write(bytes,window.start.toInt(),window.length.toInt()))
                        .setHeadersDelay(350,TimeUnit.MILLISECONDS).throttleBody(32 * 1024,125,TimeUnit.MILLISECONDS)
                    if (range != null) response.setResponseCode(206)
                        .setHeader("Content-Range","bytes ${window.start}-${window.end}/${bytes.size}")
                    return response
                }
            }
            server.start()
            val source = HerrinWebDavSource(HerrinWebDavAccount("Controlled",server.url("/dav/").toString(),
                "fixture-user","fixture-password",allowInsecureHttp=true))
            val selected = runBlocking {
                val hit = source.search(HerrinFilmIdentity(73,"movie",listOf("Hold Timeline"),2026)).first()
                verifySelectedPersonalMedia((source.playback(hit) as PlaybackResult.Ready).media)
            } as PlaybackResult.Ready
            checkTransport(selected.media, pauseOnButton = true)
            assertTrue("Expected an authenticated probe and playback",requests.get() >= 2)
        }
    }

    private fun checkTransport(media: PlaybackMedia, pauseOnButton: Boolean = false) {
        val inst = InstrumentationRegistry.getInstrumentation()
        val observed = AtomicReference<ExoPlayer>()
        val seeks = AtomicInteger()
        try {
            compose.setContent { AuthorizedPlaybackPanel(media,onPlayer={ player ->
                if(observed.getAndSet(player) !== player) player.addListener(object:Player.Listener {
                    override fun onPositionDiscontinuity(old:Player.PositionInfo,new:Player.PositionInfo,reason:Int) {
                        if(reason == Player.DISCONTINUITY_REASON_SEEK) seeks.incrementAndGet()
                    }
                })
            },onBack={}) }
            compose.waitUntil(15000) {
                var frames=0
                compose.runOnIdle { frames=observed.get()?.videoDecoderCounters?.renderedOutputBufferCount ?: 0 }
                frames>3
            }
            for(button in listOf(false,true)) {
                val beforeReset = seeks.get()
                compose.runOnIdle { observed.get().seekTo(10000);observed.get().play() }
                compose.waitUntil(5000) {
                    var ready=false
                    compose.runOnIdle { ready=observed.get().playbackState == Player.STATE_READY && observed.get().isPlaying }
                    ready && seeks.get() > beforeReset
                }
                val pausedBefore = button && pauseOnButton
                if (pausedBefore) compose.runOnIdle { observed.get().pause() }
                compose.onNodeWithTag("player-root-focus").performSemanticsAction(SemanticsActions.RequestFocus) { it() }
                if(button) {
                    inst.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_DOWN)
                    compose.waitUntil(3000) { runCatching { compose.onNodeWithTag("transport-toggle").assertIsFocused() }.isSuccess }
                    val beforeMove = seeks.get()
                    inst.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_RIGHT)
                    compose.waitUntil(3000) { runCatching { compose.onNodeWithTag("transport-forward").assertIsFocused() }.isSuccess }
                    assertEquals("Horizontal navigation must not seek",beforeMove,seeks.get())
                }
                val before=seeks.get()
                val code=if(button)KeyEvent.KEYCODE_DPAD_CENTER else KeyEvent.KEYCODE_DPAD_RIGHT
                // A deliberately continuous preview cannot become Espresso-idle
                // while held. Drive its real Compose frames explicitly, then
                // restore ordinary idling after KeyUp; never suppress assertions.
                compose.mainClock.autoAdvance = false
                val down=SystemClock.uptimeMillis()
                inst.sendKeySync(KeyEvent(down,down,KeyEvent.ACTION_DOWN,code,0))
                SystemClock.sleep(100)
                val repeatAt=SystemClock.uptimeMillis()
                inst.sendKeySync(KeyEvent(down,repeatAt,KeyEvent.ACTION_DOWN,code,1))
                var anchor=0L; var duration=0L
                compose.runOnUiThread { anchor=observed.get().currentPosition; duration=observed.get().duration }
                val previews=mutableListOf<String>()
                repeat(10) { index ->
                    SystemClock.sleep(40)
                    inst.sendKeySync(KeyEvent(down,SystemClock.uptimeMillis(),KeyEvent.ACTION_DOWN,code,index+2))
                    compose.mainClock.advanceTimeByFrame()
                    previews += compose.onNodeWithTag("player-position-label").fetchSemanticsNode()
                        .config[androidx.compose.ui.semantics.SemanticsProperties.Text].single().text
                }
                assertTrue("Continuous frames must show advancing preview positions",previews.distinct().size >= 3)
                assertEquals("Holding changes only the preview, never repeated decoder seeks",before,seeks.get())
                compose.onNodeWithTag("seek-acceleration").assertDoesNotExist()
                var paused=false
                compose.runOnUiThread { paused=!observed.get().playWhenReady }
                assertTrue("Actual playback pauses during the continuous preview",paused)
                val releaseAt=SystemClock.uptimeMillis()
                val expected=tv.herrin.kernel.SeekBounds.offset(anchor,(releaseAt-repeatAt)*10,duration)
                inst.sendKeySync(KeyEvent(down,releaseAt,KeyEvent.ACTION_UP,code,0))
                compose.mainClock.autoAdvance = true
                compose.waitUntil(15000) {
                    var resumed=false
                    compose.runOnIdle {
                        val current = observed.get()
                        resumed = current.playWhenReady == !pausedBefore && current.playbackState == Player.STATE_READY &&
                            kotlin.math.abs(current.currentPosition-expected) < 2000
                    }
                    seeks.get()==before+1 && resumed
                }
                val after=seeks.get()
                SystemClock.sleep(300)
                assertEquals("No queued seeks may continue after KeyUp",after,seeks.get())
            }
        } finally { compose.mainClock.autoAdvance = true }
    }
}
