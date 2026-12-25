package tv.herrin.app

import android.view.KeyEvent
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import okhttp3.mockwebserver.*
import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import java.util.concurrent.atomic.AtomicInteger

class VersionRecovery73Test {
    private val inst get() = InstrumentationRegistry.getInstrumentation()
    @get:Rule(order = 0) val reset = object : ExternalResource() {
        override fun before() {
            inst.targetContext.getSharedPreferences("herrin", 0).edit().clear().commit()
            HerrinPlaybackDiagnosticJournal.clear()
        }
    }
    @get:Rule(order = 1) val compose = createAndroidComposeRule<MainActivity>()

    private fun visible(tag: String) = runCatching { compose.onNodeWithTag(tag).assertIsDisplayed() }.isSuccess
    private fun focused(tag: String) = runCatching { compose.onNodeWithTag(tag).assertIsFocused() }.isSuccess

    @Test fun failedVersionRestoresCardThenDpadPlaysOtherVersionToFirstFrame() {
        MockWebServer().use { server ->
            server.start()
            val entered = AtomicInteger()
            val success = AtomicInteger()
            val bytes = inst.context.assets.open("playback-diagnostics/baseline-72.mp4").use { it.readBytes() }
            val config = JSONObject().put("sites", JSONArray().put(JSONObject().put("key","licensed")
                .put("name","版本回归").put("api",server.url("/cms").toString())))
            val choices = (1..8).joinToString("#") { "版本$it" + 36.toChar() + server.url("/$it.mp4") }
            val film = JSONObject().put("vod_id","version73").put("type_name","电影")
                .put("vod_name","版本回归").put("vod_play_from","授权").put("vod_play_url",choices)
            val listing = JSONObject().put("list",JSONArray().put(film))
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = when (request.requestUrl?.encodedPath) {
                    "/warehouse.json" -> MockResponse().setBody(config.toString())
                    "/cms" -> MockResponse().setBody(listing.toString())
                    "/6.mp4" -> { entered.incrementAndGet(); MockResponse().setResponseCode(400) }
                    "/7.mp4" -> {
                        success.incrementAndGet()
                        MockResponse().setHeader("Content-Type","video/mp4").setBody(Buffer().write(bytes))
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
            compose.waitUntil(15000) { visible("settings") && !visible("splash-curtain") }
            compose.onNodeWithTag("settings").performClick()
            val settings = compose.onNodeWithTag("settings-list")
            settings.performScrollToNode(hasTestTag("tvbox-warehouse-url"))
            compose.onNodeWithTag("tvbox-warehouse-url").editRemoteText(server.url("/warehouse.json").toString())
            settings.performScrollToNode(hasTestTag("tvbox-warehouse-load"))
            compose.onNodeWithTag("tvbox-warehouse-load").performClick()
            compose.awaitAppliedWarehouse(active = false)
            settings.performScrollToNode(hasTestTag("settings-source-sites"))
            compose.onNodeWithTag("settings-source-sites").performClick()
            compose.onNodeWithTag("site-select-0").performClick()
            compose.awaitSelectedWarehouse()
            val tag = "card-tvbox-0-" + "version73".hashCode().toUInt().toString(16)
            compose.waitUntil(15000) { visible(tag) }
            compose.onNodeWithTag(tag).performClick()
            compose.waitUntil(15000) { visible("film-detail-list") }
            compose.waitUntil(15000) {
                runCatching {
                    compose.onNodeWithTag("film-detail-list").performScrollToNode(hasTestTag("episode-1"))
                    compose.onNodeWithTag(DetailEpisodeFocus.ROW).performScrollToIndex(5)
                    compose.onNodeWithTag("episode-6").assertIsDisplayed()
                }.isSuccess
            }
            compose.onNodeWithTag("episode-6").performClick()
            compose.waitUntil(25000) { entered.get() > 0 && focused("episode-6") }
            inst.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_UP)
            compose.waitUntil(8000) { !focused("episode-6") }
            inst.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_DOWN)
            compose.waitUntil(8000) { focused("episode-6") }
            inst.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_RIGHT)
            compose.waitUntil(8000) { focused("episode-7") }
            inst.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_CENTER)
            compose.waitUntil(30000) { success.get() > 0 && HerrinPlaybackDiagnosticJournal.export().contains("CLICK_TO_FIRST_FRAME") }
        }
    }
}
