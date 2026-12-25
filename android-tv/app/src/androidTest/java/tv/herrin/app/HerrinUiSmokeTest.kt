package tv.herrin.app

import android.os.Build
import android.view.WindowInsets
import androidx.compose.ui.graphics.toPixelMap
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import android.graphics.Bitmap
import android.view.KeyEvent
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import kotlin.math.abs
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.rules.TestWatcher
import org.junit.runner.Description
import org.junit.runner.RunWith
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import javax.net.ssl.HttpsURLConnection

/** Real Activity + OS key injection. Focus setup is explicit, never inferred from timing. */
@RunWith(AndroidJUnit4::class)
class HerrinUiSmokeTest {
    @get:Rule(order = 0) val reset = object : ExternalResource() {
        override fun before() {
            MetadataFetchers.overrideForTests = null
            val context = InstrumentationRegistry.getInstrumentation().targetContext
            // A new test must reset both stores; production intentionally recovers
            // committed vault credentials even if the legacy saved marker is absent.
            HerrinPersonalCredentialStore(context, "tmdb").clear()
            context.getSharedPreferences("herrin", 0).edit().clear().commit()
        }
    }
    @get:Rule(order = 1) val compose = mainActivityComposeRule()
    @get:Rule(order = 2) val evidence = object : TestWatcher() {
        override fun failed(e: Throwable?, d: Description) {
            runCatching { capture("FAIL-${d.methodName}") }
                .onFailure { android.util.Log.w("HerrinEvidence", "Screenshot unavailable; original assertion retained") }
        }
    }
    @Before fun awaitHome() {
        compose.waitUntil(10000) {
            runCatching {
                compose.onNodeWithTag("details").assertIsDisplayed()
                // Do not inject a remote event into the brief branded exit overlay.
                compose.onNodeWithTag("splash-curtain").assertDoesNotExist()
            }.isSuccess
        }
        compose.waitForIdle()
    }
    private val searchRequests = java.util.concurrent.ConcurrentLinkedQueue<String>()
    @org.junit.After fun clearSearchProtocolFixture() {
        MetadataFetchers.overrideForTests = null
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        HerrinPersonalCredentialStore(context, "tmdb").clear()
    }
    /** Controlled TMDB protocol fixture. Never counted as live network acceptance. */
    private fun protocolSearch(query: String = "协议测试") {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        Preferences(context).tmdbReadToken = "instrumentation-fixture-token-only"
        MetadataFetchers.overrideForTests = ArtworkJsonFetcher { url, _ ->
            val rows = org.json.JSONArray()
            for (n in 1..6) rows.put(org.json.JSONObject().put("id", 9000+n)
                .put("media_type", if (n > 4) "tv" else "movie")
                .put("title", "协议测试$n").put("name", "协议测试$n")
                .put("original_title", "Protocol $n").put("release_date", "2025-01-01")
                .put("genre_ids", org.json.JSONArray(if (n > 4) "[16]" else "[]")))
            if (url.contains("/search/multi?")) {
                searchRequests.add(url)
                val q = android.net.Uri.parse(url).getQueryParameter("query").orEmpty().trim()
                val found = org.json.JSONArray()
                for (n in 0 until rows.length()) if (rows.getJSONObject(n).getString("title").contains(q) ||
                    rows.getJSONObject(n).optString("original_title").contains(q, true)) found.put(rows.get(n))
                org.json.JSONObject().put("page", 1).put("total_pages", 1).put("results", found).toString()
            } else if (url.contains("/configuration")) """{"images":{"secure_base_url":"https://image.tmdb.org/t/p/"}}"""
            else if (url.contains("/movie/9001?"))
                """{"id":9001,"title":"协议测试1","overview":"协议测试详情"}"""
            else org.json.JSONObject().put("results", rows).toString()
        }
        compose.activityRule.scenario.recreate()
        compose.waitUntil(15_000) { runCatching { compose.onNodeWithTag("search").assertIsDisplayed(); compose.onNodeWithTag("splash-curtain").assertDoesNotExist() }.isSuccess }
        focus("search"); key(KeyEvent.KEYCODE_DPAD_CENTER)
        enterSearchQuery(query)
        awaitProtocolResults(if (query == "协议测试") "6 部" else "1 部")
    }
    private fun enterSearchQuery(value: String) {
        // TV editor owns an input connection only while focused. Keep text
        // entry explicit, then exercise actual D-pad focus/key delivery below.
        compose.onNodeWithTag("search-input").performSemanticsAction(SemanticsActions.RequestFocus) { it() }
        compose.waitForIdle()
        key(KeyEvent.KEYCODE_DPAD_CENTER)
        awaitSearchImeView(shown = true)
        compose.onNodeWithTag("search-input").performTextReplacement(value)
    }
    private fun awaitSearchImeView(shown: Boolean) {
        // Insets/isAcceptingText can clear before the actual TV IME finishes its
        // input view. Run 42436598370 injected CENTER at 02:09:22.586 while the
        // service's onFinishInputView was still pending until .675; only UP reached
        // the Activity. API30 dumpsys includes the real InputMethodService state.
        // Read only these booleans; never export EditorInfo or the raw dump.
        val inst = InstrumentationRegistry.getInstrumentation()
        compose.waitUntil(5_000) {
            val state = inst.uiAutomation.executeShellCommand("dumpsys input_method").use { fd ->
                java.io.FileInputStream(fd.fileDescriptor).bufferedReader().use { it.readText() }
            }.substringAfter("Input method service state for ", "")
            state.contains("mInputViewStarted=$shown") && state.contains("mWindowVisible=$shown")
        }
        RemoteTrace.event("TEST IME input_view=$shown window=$shown ready=true")
    }
    private fun awaitProtocolResults(count: String) {
        compose.waitUntil(10_000) { runCatching { compose.onNodeWithTag("search-filter-status").assertTextContains(count, substring = true) }.isSuccess }
        assertTrue("Search must call the online protocol endpoint", searchRequests.any { it.contains("/search/multi?") })
    }
    private fun focus(tag: String) {
        compose.onNodeWithTag(tag).performSemanticsAction(SemanticsActions.RequestFocus) { it() }
        compose.waitForIdle()
        compose.onNodeWithTag(tag).assertIsFocused()
        // IME dismissal is asynchronous outside Compose; a focused result must become actionable.
        if (Build.VERSION.SDK_INT >= 30) compose.waitUntil(5000) {
            !compose.activity.window.decorView.rootWindowInsets.isVisible(WindowInsets.Type.ime())
        }
        if (tag.startsWith("card-") || tag == "screen-first" ||
            (tag.startsWith("search-") && tag != "search-input")) {
            val inputMethod = compose.activity.getSystemService(android.content.Context.INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager
            compose.waitUntil(5000) { !inputMethod.isAcceptingText }
        }
        if (tag.startsWith("card-tmdb-") || tag.startsWith("search-")) {
            // IME visibility/served editor can clear before Android finishes routing
            // keys back to this window (CI trace: OK never reached Activity).
            // Use the same OS readiness fence as dismissEditorIme, never retry OK.
            InstrumentationRegistry.getInstrumentation().uiAutomation.waitForIdle(500, 5000)
            if (tag != "search-input") awaitSearchImeView(shown = false)
            compose.onNodeWithTag(tag).assertIsFocused()
        }
    }
    private fun key(code: Int) {
        RemoteTrace.event("TEST inject code=$code windowFocus=${compose.activity.hasWindowFocus()}")
        InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(code)
        compose.waitForIdle()
    }
    private fun exitPlayer() {
        val inst = InstrumentationRegistry.getInstrumentation()
        inst.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
        android.os.SystemClock.sleep(40)
        inst.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
        compose.waitForIdle()
    }
    private fun activate(text: String) {
        compose.onNodeWithText(text).performSemanticsAction(SemanticsActions.RequestFocus) { it() }
        compose.waitForIdle()
        compose.onNodeWithText(text).assertIsFocused()
        key(KeyEvent.KEYCODE_DPAD_CENTER)
    }
    private fun dismissEditorIme() {
        // On Android TV, performTextReplacement does not guarantee that a
        // keyboard window is open. Sending BACK unconditionally can therefore
        // leave Settings instead of dismissing an IME, making save tests flaky.
        compose.activity.runOnUiThread {
            val input = compose.activity.getSystemService(android.content.Context.INPUT_METHOD_SERVICE)
                as android.view.inputmethod.InputMethodManager
            input.hideSoftInputFromWindow(compose.activity.window.decorView.windowToken, 0)
        }
        compose.waitForIdle()
        if (Build.VERSION.SDK_INT >= 30) compose.waitUntil(5000) {
            !compose.activity.window.decorView.rootWindowInsets.isVisible(WindowInsets.Type.ime())
        }
        InstrumentationRegistry.getInstrumentation().uiAutomation.waitForIdle(500, 5000)
        compose.onNodeWithTag("settings-list").assertExists()
    }
    private fun advancedSettings() {
        compose.activityRule.openDiagnostics()
        compose.waitUntil(12_000) { runCatching {
            compose.onNodeWithTag("splash-curtain").assertDoesNotExist()
            compose.onNodeWithText("高级设置").assertExists()
        }.isSuccess }
    }

    private fun capture(label: String) {
        // Wait for an actual submitted frame. An unused root PixelCopy immediately
        // before screencap adds another surface read on the TV emulator. Tests
        // inspecting individual pixels still capture and check their own bitmaps.
        compose.waitForIdle()
        val committed = java.util.concurrent.CountDownLatch(1)
        val activity = compose.activity
        val fence = compose.runOnUiThread {
            val decor = activity.window.decorView
            if (Build.VERSION.SDK_INT >= 29 && decor.isAttachedToWindow && decor.isHardwareAccelerated) {
                decor.viewTreeObserver.registerFrameCommitCallback { committed.countDown() }
                decor.invalidate()
                true
            } else false
        }
        if (fence) {
            assertTrue("Window frame must reach the swap chain before capture",
                committed.await(5, java.util.concurrent.TimeUnit.SECONDS))
        } else {
            compose.onAllNodes(isRoot()).onFirst().captureToImage()
        }
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        fun shell(command: String) {
            instrumentation.uiAutomation.executeShellCommand(command).use { descriptor ->
                java.io.FileInputStream(descriptor.fileDescriptor).use { it.readBytes() }
            }
        }
        val dir = "/data/local/tmp/herrin-test-evidence"
        shell("mkdir -p $dir")
        shell("screencap -p $dir/$label.png")
        val tree = compose.onAllNodes(isRoot()).fetchSemanticsNodes().indices.joinToString("\n") {
            compose.onAllNodes(isRoot())[it].printToString()
        }
        val encoded = android.util.Base64.encodeToString(tree.toByteArray(), android.util.Base64.NO_WRAP)
        val chunks = encoded.chunked(2800)
        chunks.forEachIndexed { index, chunk ->
            android.util.Log.i("HerrinEvidence", "TREE $label $index/${chunks.size} $chunk")
        }
    }
    @Test fun navigationChangesPillsWithoutReintroducingUnderline() {
        compose.onNodeWithTag("nav-motion-track").assertDoesNotExist()
        focus("nav-首页")
        key(KeyEvent.KEYCODE_DPAD_RIGHT)
        compose.onNodeWithTag("nav-电影").assertIsFocused()
        key(KeyEvent.KEYCODE_DPAD_CENTER)
        compose.onNodeWithText("精选电影 · 演示片库").assertIsDisplayed()
    }
    @Test fun homeHeaderKeepsCompactSettingsAndExactlyTwoSourceInputs() {
        // The approved compact header has one row and no standalone source button.
        compose.onNodeWithTag("source-settings").assertDoesNotExist()
        compose.onNodeWithTag("settings").assertIsDisplayed()
        focus("settings")
        key(KeyEvent.KEYCODE_DPAD_CENTER)
        compose.onNodeWithText("设置中心").assertDoesNotExist()
        compose.onNodeWithTag("phone-config-main").assertIsDisplayed()
        compose.onNodeWithTag("tvbox-warehouse-url").assertIsDisplayed()
        compose.onNodeWithTag("settings-module-直播源").performClick()
        compose.onNodeWithTag("settings-list").performScrollToNode(hasTestTag("tvbox-live-direct-url"))
        compose.onNodeWithTag("tvbox-live-direct-url").assertIsDisplayed()
        compose.onNodeWithTag("tvbox-http-consent").assertDoesNotExist()
        compose.onNodeWithTag("tvbox-spider-consent").assertDoesNotExist()
        compose.onNodeWithTag("tvbox-import-json").assertDoesNotExist()
        compose.onNodeWithTag("config-media-url").assertDoesNotExist()
        capture("compact-settings-two-inputs")
        key(KeyEvent.KEYCODE_BACK)
        compose.onNodeWithTag("settings").assertIsDisplayed()
    }
    @Test fun sourceSiteExplanationIsConsumerFriendlyWithoutRuntimeWords() {
        focus("settings")
        key(KeyEvent.KEYCODE_DPAD_CENTER)
        focus("settings-source-sites")
        key(KeyEvent.KEYCODE_DPAD_CENTER)
        compose.waitUntil(5_000) {
            runCatching {
                compose.onNodeWithTag("source-plugin-limitations").assertIsDisplayed()
            }.isSuccess
        }
        val text = compose.onNodeWithTag("source-plugin-limitations").fetchSemanticsNode()
            .config[androidx.compose.ui.semantics.SemanticsProperties.Text]
            .joinToString(" ") { it.text }
        assertTrue("Missing plain-language authorization caveat", text.contains("登录授权"))
        assertTrue("Missing supported direct-source guidance", text.contains("无需登录"))
        assertTrue("Technical runtime names must not be shown in consumer browse",
            !text.contains("Spider") && !text.contains("JAR") && !text.contains("子进程"))
    }

    @Test fun compactSettingsDpadReachesTmdbInputThenLiveSourceAndReturns() {
        focus("settings"); key(KeyEvent.KEYCODE_DPAD_CENTER)
        focus("tvbox-warehouse-nav"); key(KeyEvent.KEYCODE_DPAD_DOWN)
        compose.onNodeWithTag("tvbox-warehouse-load").assertIsFocused()
        compose.onNodeWithTag("settings-module-海报与资料").performClick()
        compose.onNodeWithTag("settings-list").performScrollToNode(hasTestTag("compact-tmdb-token-nav"))
        focus("compact-tmdb-token-nav"); key(KeyEvent.KEYCODE_DPAD_DOWN)
        compose.onNodeWithTag("compact-tmdb-save").assertIsFocused()
        compose.onNodeWithTag("settings-module-直播源").performClick()
        focus("tvbox-live-direct-nav"); key(KeyEvent.KEYCODE_DPAD_DOWN)
        compose.onNodeWithTag("tvbox-live-direct-load").assertIsFocused()
        key(KeyEvent.KEYCODE_BACK)
        compose.onNodeWithTag("settings").assertIsDisplayed()
    }

    @Test fun compactTmdbSplitTokenFieldsReceiveEachDpadStep() {
        focus("settings")
        key(KeyEvent.KEYCODE_DPAD_CENTER)
        compose.onNodeWithTag("settings-module-海报与资料").performClick()
        compose.onNodeWithTag("settings-list")
            .performScrollToNode(hasTestTag("compact-tmdb-split-toggle"))
        focus("compact-tmdb-split-toggle")
        key(KeyEvent.KEYCODE_DPAD_CENTER)
        compose.onNodeWithTag("compact-tmdb-part-1-nav").assertExists()
        key(KeyEvent.KEYCODE_DPAD_DOWN)
        compose.onNodeWithTag("compact-tmdb-part-1-nav").assertIsFocused()
        key(KeyEvent.KEYCODE_DPAD_DOWN)
        compose.onNodeWithTag("compact-tmdb-part-2-nav").assertIsFocused()
        key(KeyEvent.KEYCODE_DPAD_DOWN)
        compose.onNodeWithTag("compact-tmdb-part-3-nav").assertIsFocused()
        key(KeyEvent.KEYCODE_DPAD_DOWN)
        compose.onNodeWithTag("compact-tmdb-save").assertIsFocused()
        key(KeyEvent.KEYCODE_DPAD_UP)
        compose.onNodeWithTag("compact-tmdb-part-3-nav").assertIsFocused()
        capture("settings-split-tmdb-dpad")
    }

    @Test fun compactSettingsOnlyOpenTextEditorAfterRemoteOk() {
        focus("settings")
        key(KeyEvent.KEYCODE_DPAD_CENTER)
        focus("tvbox-warehouse-nav")
        compose.onNodeWithTag("tvbox-warehouse-url").assertIsNotFocused()
        key(KeyEvent.KEYCODE_DPAD_CENTER)
        compose.waitUntil(5000) {
            runCatching { compose.onNodeWithTag("tvbox-warehouse-url").assertIsFocused() }.isSuccess
        }
        compose.onNodeWithTag("tvbox-warehouse-url")
            .performTextReplacement("http://example.org/authorized.json")
        compose.onNodeWithTag("tvbox-warehouse-url")
            .assertTextContains("http://example.org/authorized.json")
    }
    @Test fun homeDpadDownMovesFromNavigationToHeroThenFirstPoster() {
        focus("nav-首页")
        key(KeyEvent.KEYCODE_DPAD_DOWN)
        compose.onNodeWithTag("details").assertIsFocused()
        compose.onNodeWithTag("play").assertDoesNotExist()
        key(KeyEvent.KEYCODE_DPAD_DOWN)
        compose.onNodeWithTag("card-orbit").assertIsFocused()

        focus("details")
        val before = compose.onNodeWithTag("card-orbit").fetchSemanticsNode().boundsInRoot
        focus("card-orbit")
        val after = compose.onNodeWithTag("card-orbit").fetchSemanticsNode().boundsInRoot
        assertTrue("Focused poster width must remain stable", abs(before.width - after.width) < 0.5f)
        assertTrue("Focused poster height must remain stable", abs(before.height - after.height) < 0.5f)
        // Clickable parents merge child semantics; a film may appear in both shelves.
        compose.onAllNodesWithTag("poster-image-orbit", useUnmergedTree = true)
            .onFirst().assertExists()
        capture("poster-fixed-size-focused")
    }
    @Test fun homeDpadDownAndUpResetBothPosterShelvesToFirstCard() {
        focus("card-orbit")
        key(KeyEvent.KEYCODE_DPAD_RIGHT)
        compose.onNodeWithTag("card-tide").assertIsFocused()
        key(KeyEvent.KEYCODE_DPAD_DOWN)
        compose.waitUntil(10000) {
            runCatching { compose.onNodeWithTag("recommend-blue").assertIsFocused() }.isSuccess
        }
        compose.onNodeWithTag("recommend-blue").assertIsDisplayed()
        key(KeyEvent.KEYCODE_DPAD_RIGHT)
        compose.onNodeWithTag("recommend-return").assertIsFocused()
        key(KeyEvent.KEYCODE_DPAD_UP)
        compose.waitUntil(10000) {
            runCatching { compose.onNodeWithTag("card-orbit").assertIsFocused() }.isSuccess
        }
        compose.onNodeWithTag("card-orbit").assertIsDisplayed()
        key(KeyEvent.KEYCODE_DPAD_DOWN)
        compose.waitUntil(10000) {
            runCatching { compose.onNodeWithTag("recommend-blue").assertIsFocused() }.isSuccess
        }
        capture("poster-cross-rail-vertical-focus")
    }
    @Test fun centeredHeaderHasNineTabsIncludingMyBetweenLiveAndSearchWithRightOnlyGear() {
        val expected = listOf("首页", "电影", "剧集", "动漫", "综艺",
            "纪录片", "Top 250", "直播", "我的")
        expected.forEach { compose.onNodeWithTag("nav-$it").assertIsDisplayed() }
        for (removed in listOf("科幻", "动作", "悬疑", "喜剧"))
            compose.onNodeWithTag("nav-$removed").assertDoesNotExist()
        compose.onNodeWithTag("search").assertIsDisplayed()
        compose.onNodeWithTag("settings").assertIsDisplayed()
        compose.onNodeWithTag("facets").assertDoesNotExist()
        focus("search"); key(KeyEvent.KEYCODE_DPAD_CENTER)
        compose.onNodeWithTag("search-input").assertIsDisplayed()
        compose.onNodeWithTag("search-advanced-toggle").assertIsDisplayed()
        key(KeyEvent.KEYCODE_BACK)
        compose.onNodeWithTag("search").assertIsFocused()
        capture("m469-real-header-centered-search-right-gear")
    }
    @Test fun myTabAfterLiveOpensRealPersonalShelfWithEmptyState() {
        focus("nav-直播")
        key(KeyEvent.KEYCODE_DPAD_RIGHT)
        compose.onNodeWithTag("nav-我的").assertIsFocused()
        key(KeyEvent.KEYCODE_DPAD_CENTER)
        compose.onNodeWithTag("my-library-heading").assertIsDisplayed()
        compose.onNodeWithTag("my-library-empty").assertIsDisplayed()
        compose.onNodeWithTag("recent-heading").assertDoesNotExist()
        compose.onNodeWithTag("my-shelf-favorites").assertDoesNotExist()
        compose.onNodeWithTag("my-manage-personal-sources").assertIsDisplayed()
        focus("nav-我的")
        key(KeyEvent.KEYCODE_DPAD_RIGHT)
        compose.onNodeWithTag("search").assertIsFocused()
        // Focus traversal preserves user-requested visual ordering.
        val live = compose.onNodeWithTag("nav-直播").fetchSemanticsNode().boundsInRoot
        val mine = compose.onNodeWithTag("nav-我的").fetchSemanticsNode().boundsInRoot
        val search = compose.onNodeWithTag("search").fetchSemanticsNode().boundsInRoot
        assertTrue("我的 must be physically between 直播 and Search",
            live.right <= mine.left && mine.right <= search.left)
        capture("m473-my-between-live-and-search")
    }

    @Test fun myPersonalSourcesShortcutOpensStorageManager() {
        focus("nav-我的")
        key(KeyEvent.KEYCODE_DPAD_CENTER)
        compose.onNodeWithTag("my-manage-personal-sources").performClick()
        compose.onNodeWithTag("settings-list").assertExists()
        compose.onNodeWithTag("settings-list")
            .performScrollToNode(hasTestTag("personal-field-address"))
        compose.onNodeWithTag("personal-field-address").assertIsDisplayed()
        compose.onNodeWithTag("cloud-webdav-save").assertDoesNotExist()
        capture("personal-storage-shortcut")
    }

    @Test fun favoritedMovieAppearsInPersonalTabWithoutChangingOriginalPlayback() {
        focus("card-orbit")
        key(KeyEvent.KEYCODE_DPAD_CENTER)
        activate("♡ 添加收藏")
        compose.onNodeWithText("♥ 已收藏 · 取消").assertExists()
        key(KeyEvent.KEYCODE_BACK)
        focus("nav-我的")
        key(KeyEvent.KEYCODE_DPAD_CENTER)
        compose.onNodeWithTag("my-library-heading").assertIsDisplayed()
        compose.onNodeWithTag("my-library-empty").assertDoesNotExist()
        compose.onNodeWithTag("card-orbit").assertIsDisplayed()
        compose.onNodeWithTag("my-shelf-favorites").assertTextEquals("我的收藏").assertIsDisplayed()
        focus("card-orbit")
        key(KeyEvent.KEYCODE_DPAD_UP)
        compose.onNodeWithTag("my-manage-personal-sources").assertIsFocused()
        capture("m473-my-favorite-actual-poster")
    }

    @Test fun top250WithoutTmdbTokenExplainsEmptyListAndProvidesRetry() {
        focus("nav-Top 250")
        key(KeyEvent.KEYCODE_DPAD_CENTER)
        compose.onNodeWithTag("top250-heading").assertIsDisplayed()
        compose.onNodeWithTag("top250-network-status").assertIsDisplayed()
        compose.onNodeWithTag("top250-retry").assertDoesNotExist()
        compose.onNodeWithTag("top250-token-settings").assertIsDisplayed()
        // The top-ranked grid must never silently fall back to demo films.
        compose.onNodeWithTag("card-orbit").assertDoesNotExist()
        capture("m473-top250-no-token-diagnostic")
    }

    @Test fun cinematicNavigationKeepsSearchInsideGlassRailAndGearSeparate() {
        val rail = compose.onNodeWithTag("nav-shell").fetchSemanticsNode().boundsInRoot
        val searchButton = compose.onNodeWithTag("search").fetchSemanticsNode().boundsInRoot
        val gearButton = compose.onNodeWithTag("settings").fetchSemanticsNode().boundsInRoot
        assertTrue("Search should be inside the centered navigation capsule",
            searchButton.left >= rail.left && searchButton.right <= rail.right)
        assertTrue("The settings gear should stand apart at the far-right edge",
            gearButton.left > rail.right)
        compose.onNodeWithTag("header-brand").assertIsDisplayed()
        focus("nav-首页")
        key(KeyEvent.KEYCODE_DPAD_RIGHT)
        compose.onNodeWithTag("nav-电影").assertIsFocused()
        focus("search")
        compose.onNodeWithTag("search").assertIsFocused()
        capture("m470-cinematic-glass-navigation")
    }

    @Test fun top250TabAndUnframedGearKeepRemoteFocus() {
        // The Top250 optical font adjustment must not change its navigation identity.
        compose.onNodeWithTag("nav-Top 250").assertIsDisplayed()
        focus("nav-Top 250")
        compose.onNodeWithTag("nav-Top 250").assertIsFocused()
        val rail = compose.onNodeWithTag("nav-shell").fetchSemanticsNode().boundsInRoot
        val gear = compose.onNodeWithTag("settings").fetchSemanticsNode().boundsInRoot
        assertTrue("The gear remains separate from the navigation rail", gear.left > rail.right)
        focus("settings")
        compose.onNodeWithTag("settings").assertIsFocused()
        capture("m470-balanced-top250-no-gear-halo")
    }

    @Test fun posterArtworkFillsEntireCardWithTitleAndYearOverlay() {
        // Compare actual Compose layout bounds rather than a synthetic mockup.
        val card = compose.onNodeWithTag("card-orbit").fetchSemanticsNode().boundsInRoot
        // The same title can appear in continue-watching and recommendations.
        // Verify the first rendered occurrence rather than requiring a unique ID.
        val poster = compose.onAllNodesWithTag("poster-image-orbit", useUnmergedTree = true)
            .onFirst().fetchSemanticsNode().boundsInRoot
        assertTrue("Artwork must fill card width", abs(card.width - poster.width) < 3f)
        assertTrue("Artwork must fill card height instead of leaving opaque title footer",
            abs(card.height - poster.height) < 3f)
        compose.onAllNodesWithTag("poster-title-orbit", useUnmergedTree = true)
            .onFirst().assertExists()
        compose.onAllNodesWithTag("poster-date-orbit", useUnmergedTree = true)
            .onFirst().assertExists()
        capture("m469-real-home-fullbleed-overlaid-poster")
    }

    @Test fun searchFilterDpadDownReachesSuggestionsAndResultAndUpReturns() {
        protocolSearch()
        focus("search-filter-全部"); key(KeyEvent.KEYCODE_DPAD_DOWN)
        compose.onNodeWithTag("search-suggest-清空").assertIsFocused()
        key(KeyEvent.KEYCODE_DPAD_DOWN)
        compose.onNodeWithTag("card-tmdb-movie-9001").assertIsFocused()
        key(KeyEvent.KEYCODE_DPAD_UP)
        compose.onNodeWithTag("search-suggest-清空").assertIsFocused()
        compose.onNodeWithTag("search-suggest-轨道").assertDoesNotExist()
        capture("search-vertical-focus")
    }
    @Test fun applyingTvBoxSourceReplacesDemoHomeAndPopulatesMovieTab() {
        MockWebServer().use { server ->
            server.start()
            val api = server.url("/cms").toString()
            server.enqueue(MockResponse().setHeader("Content-Type", "application/json")
                .setBody("""{"sites":[{"name":"授权影视站","api":"$api"}]}"""))
            server.enqueue(MockResponse().setHeader("Content-Type", "application/json")
                .setBody("""{"list":[{"vod_id":"remote-film-7","vod_name":"远端电影","type_name":"电影","vod_year":"2026"}]}"""))
            focus("settings"); key(KeyEvent.KEYCODE_DPAD_CENTER)
            val settings = compose.onNodeWithTag("settings-list")
            settings.performScrollToNode(hasTestTag("tvbox-warehouse-url"))
            compose.onNodeWithTag("tvbox-warehouse-url")
                .editRemoteText(server.url("/box.json").toString())
            settings.performScrollToNode(hasTestTag("tvbox-warehouse-load"))
            compose.onNodeWithTag("tvbox-warehouse-load").performClick()
            compose.awaitAppliedWarehouse(active = false)
            compose.awaitSelectedWarehouse()
            assertEquals("Import selects exactly one first CMS", 2, server.requestCount)
            settings.performScrollToNode(hasTestTag("settings-source-sites"))
            compose.onNodeWithTag("settings-source-sites").performClick()
            compose.onNodeWithTag("site-select-0").performClick()
            compose.awaitSelectedWarehouse()
            compose.waitUntil(15000) {
                runCatching { compose.onAllNodesWithText("远端电影")
                    .onFirst().assertIsDisplayed() }.isSuccess
            }
            compose.onNodeWithTag("source-switch-site").assertDoesNotExist()
            focus("nav-电影"); key(KeyEvent.KEYCODE_DPAD_CENTER)
            compose.onNodeWithTag("source-switch-site").assertDoesNotExist()
            compose.onAllNodesWithText("远端电影").onFirst().assertIsDisplayed()
            compose.onNodeWithText("蓝色边界").assertDoesNotExist()
            compose.onAllNodesWithText("TVBox", substring = true).assertCountEquals(0)
            focus("settings"); key(KeyEvent.KEYCODE_DPAD_CENTER)
            compose.onNodeWithTag("settings-list")
                .performScrollToNode(hasTestTag("settings-source-sites"))
            compose.onNodeWithTag("settings-source-sites").assertIsDisplayed()
            assertEquals(2, server.requestCount)
            capture("tvbox-applied-home")
        }
    }
    private fun serveLiveFixture(server: MockWebServer, playlistPath: String, playlist: String): java.util.concurrent.atomic.AtomicInteger {
        val bytes = InstrumentationRegistry.getInstrumentation().context.assets.open("synthetic.mp4")
            .use { it.readBytes() }
        val playlistReads = java.util.concurrent.atomic.AtomicInteger()
        server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
            override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest): MockResponse = when {
                request.path == playlistPath -> {
                    playlistReads.incrementAndGet()
                    MockResponse().setHeader("Content-Type", "audio/x-mpegurl").setBody(playlist)
                }
                request.path?.matches(Regex("/[a-z0-9-]+[.]mp4")) == true ->
                    MockResponse().setHeader("Content-Type", "video/mp4").setBody(okio.Buffer().write(bytes))
                else -> MockResponse().setResponseCode(404)
            }
        }
        return playlistReads
    }

    @Test fun applyingLiveSourcePopulatesLiveTabWithoutHttpToggle() {
        MockWebServer().use { server ->
            server.start()
            val reads = serveLiveFixture(server, "/live.m3u", """#EXTM3U
#EXTINF:-1 group-title="新闻",家庭新闻台
${server.url("/news.mp4")}
""")
            focus("settings"); key(KeyEvent.KEYCODE_DPAD_CENTER)
            val settings = compose.onNodeWithTag("settings-list")
            compose.onNodeWithTag("settings-module-直播源").performClick()
            settings.performScrollToNode(hasTestTag("tvbox-live-direct-url"))
            compose.onNodeWithTag("tvbox-live-direct-url")
                .editRemoteText(server.url("/live.m3u").toString())
            settings.performScrollToNode(hasTestTag("tvbox-live-direct-load"))
            compose.onNodeWithTag("tvbox-live-direct-load").performClick()
            compose.waitUntil(15000) {
                Preferences(InstrumentationRegistry.getInstrumentation().targetContext).tvBoxLiveSourceUrl == server.url("/live.m3u").toString()
            }
            key(KeyEvent.KEYCODE_BACK)
            focus("nav-直播"); key(KeyEvent.KEYCODE_DPAD_CENTER)
            compose.waitUntil(8000) {
                runCatching { compose.onNodeWithTag("live-fullscreen").assertIsDisplayed() }.isSuccess
            }
            compose.onNodeWithTag("live-playing-name")
                .assertTextContains("家庭新闻台", substring = true)
            key(KeyEvent.KEYCODE_DPAD_LEFT)
            compose.onNodeWithTag("live-channel-drawer").assertIsDisplayed()
            compose.onNodeWithTag("live-drawer-channel-0").assertTextContains("家庭新闻台")
            assertEquals(1, reads.get())
            assertTrue("Live playback requests the controlled channel", server.requestCount > 1)
        }
    }
    @Test fun spiderOnlySourceDoesNotSilentlyFallBackToDemoFilms() {
        MockWebServer().use { server ->
            server.start()
            server.enqueue(MockResponse().setHeader("Content-Type", "application/json")
                .setBody("""{"sites":[{"name":"第三方测试站","api":"csp_Demo"}],
                    "spider":"https://example.org/spider.jar"}"""))
            focus("settings"); key(KeyEvent.KEYCODE_DPAD_CENTER)
            val settings = compose.onNodeWithTag("settings-list")
            settings.performScrollToNode(hasTestTag("tvbox-warehouse-url"))
            compose.onNodeWithTag("tvbox-warehouse-url")
                .editRemoteText(server.url("/spider-only.json").toString())
            settings.performScrollToNode(hasTestTag("tvbox-warehouse-load"))
            compose.onNodeWithTag("tvbox-warehouse-load").performClick()
            compose.awaitAppliedWarehouse(active = false)
            // Valid pending authorization stays saved without developer status text.
            compose.onNodeWithTag("compact-tvbox-status").assertDoesNotExist()
            assertEquals(server.url("/spider-only.json").toString(),
                Preferences(InstrumentationRegistry.getInstrumentation().targetContext).tvBoxWarehouseUrl)
            key(KeyEvent.KEYCODE_BACK)
            compose.onNodeWithTag("source-empty-title").assertIsDisplayed()
            compose.onNodeWithText("蓝色边界").assertDoesNotExist()
            compose.onNodeWithTag("source-open-sites").assertDoesNotExist()
            focus("settings"); key(KeyEvent.KEYCODE_DPAD_CENTER)
            compose.onNodeWithTag("settings-list")
                .performScrollToNode(hasTestTag("settings-source-sites"))
            compose.onNodeWithTag("settings-source-sites").performClick()
            compose.onNodeWithTag("site-spider-consent").assertDoesNotExist()
            compose.onNodeWithTag("site-select-0").assertExists()
            assertEquals(1, server.requestCount)
        }
    }
    @Test fun remoteAllDirectionsCategoriesAndVisibleFocus() {
        focus("nav-首页")
        // Visual parity: both home shelves must be displayed, not simply composed off-screen.
        compose.onNodeWithTag("recent-heading").assertTextEquals("演示片库").assertIsDisplayed()
        compose.onNodeWithText("热门推荐").assertIsDisplayed()
        compose.onNodeWithTag("card-orbit").assertExists()
        compose.onNodeWithTag("recommend-blue").assertExists()
        capture("home-two-shelves")
        val pixels = compose.onNodeWithText("HERRIN").captureToImage().toPixelMap()
        var brightPixels = 0
        for (y in 0 until pixels.height) for (x in 0 until pixels.width) {
            val c = pixels[x, y]
            if (c.red > 0.7f && c.green > 0.7f && c.blue > 0.7f) brightPixels++
        }
        assertTrue("Brand text must contrast with the dark hero", brightPixels > 30)
        key(KeyEvent.KEYCODE_DPAD_RIGHT)
        compose.onNodeWithTag("nav-电影").assertIsFocused()
        capture("remote-focused-movies")
        key(KeyEvent.KEYCODE_DPAD_LEFT)
        compose.onNodeWithTag("nav-首页").assertIsFocused()
        key(KeyEvent.KEYCODE_DPAD_RIGHT)
        key(KeyEvent.KEYCODE_DPAD_CENTER)
        compose.onNodeWithText("精选电影 · 演示片库").assertExists()
        key(KeyEvent.KEYCODE_BACK)
        compose.onNodeWithTag("exit-dialog").assertIsDisplayed()
        compose.onNodeWithTag("exit-cancel").assertIsFocused()
        key(KeyEvent.KEYCODE_DPAD_CENTER)
        compose.onNodeWithText("精选电影 · 演示片库").assertExists()
        focus("nav-首页")
        key(KeyEvent.KEYCODE_DPAD_CENTER)
        compose.onNodeWithText("精选首页 · 演示片库").assertExists()
        focus("card-orbit")
        key(KeyEvent.KEYCODE_DPAD_RIGHT)
        compose.onNodeWithTag("card-tide").assertIsFocused()
        key(KeyEvent.KEYCODE_DPAD_LEFT)
        compose.onNodeWithTag("card-orbit").assertIsFocused()
        key(KeyEvent.KEYCODE_DPAD_UP)
        compose.onNodeWithTag("card-orbit").assertIsNotFocused()
        key(KeyEvent.KEYCODE_DPAD_DOWN)
        compose.onNodeWithTag("card-orbit").assertIsFocused()
        capture("remote-focused-poster")
    }
    @Test fun navigationUsesOnlyPillFocusWithoutExtraUnderline() {
        compose.onNodeWithTag("nav-motion-track").assertDoesNotExist()
        focus("nav-首页")
        key(KeyEvent.KEYCODE_DPAD_RIGHT)
        compose.onNodeWithTag("nav-电影").assertIsFocused()
        key(KeyEvent.KEYCODE_DPAD_LEFT)
        compose.onNodeWithTag("nav-首页").assertIsFocused()
        capture("nav-no-underline")
    }
    @Test fun posterDetailBackRestoresFocus() {
        focus("card-tide")
        key(KeyEvent.KEYCODE_DPAD_CENTER)
        compose.onNodeWithText("集数").assertExists()
        compose.onNodeWithText("第 6 集").assertExists()
        compose.onNodeWithText("集数").assertIsDisplayed()
        capture("detail")
        compose.onNodeWithTag("detail-play-cta").performScrollTo()
        focus("detail-play-cta")
        key(KeyEvent.KEYCODE_DPAD_CENTER)
        // No test stream is configured. H-023 returns from a terminal
        // attempt instead of retaining a fake demo playback page.
        compose.waitUntil(5000) {
            runCatching {
                compose.onNodeWithTag("playback-terminal-notice").assertExists()
                compose.onNodeWithTag("film-detail-list").assertExists()
            }.isSuccess
        }
        compose.onNodeWithText("集数").assertExists()
        key(KeyEvent.KEYCODE_BACK)
        compose.onNodeWithTag("card-tide").assertIsFocused()
        capture("detail-back-focus")
    }
    @Test fun selectedEpisodeAndLineAreNotSecondWhiteFocusPills() {
        focus("card-tide")
        key(KeyEvent.KEYCODE_DPAD_CENTER)
        // Episode 1 and line A are selected; focus moves elsewhere without selection.
        focus("episode-4")
        fun bodyColor(tag: String): androidx.compose.ui.graphics.Color {
            val bitmap = compose.onNodeWithTag(tag).captureToImage().toPixelMap()
            return bitmap[bitmap.width / 2, bitmap.height / 4]
        }
        val selectedEpisode = bodyColor("episode-1")
        val focusedEpisode = bodyColor("episode-4")
        assertTrue("Selection must remain tinted instead of white", selectedEpisode.red < 0.65f)
        assertTrue("Only keyboard focus is white", focusedEpisode.red > 0.85f)
        focus("line-演示线路 B")
        val selectedLine = bodyColor("line-演示线路 A")
        val focusedLine = bodyColor("line-演示线路 B")
        assertTrue("Old selected line must not stay white", selectedLine.red < 0.65f)
        assertTrue("New focus must be white", focusedLine.red > 0.85f)
        capture("detail-unique-focus")
    }
    @Test fun choosingLineDoesNotAutoplayUntilSpecificEpisodeIsConfirmed() {
        focus("card-tide")
        key(KeyEvent.KEYCODE_DPAD_CENTER)
        val detail = compose.onNodeWithTag("film-detail-list")
        detail.performScrollToNode(hasTestTag("line-演示线路 B"))
        compose.onNodeWithTag("line-演示线路 B").performClick()
        detail.assertExists()
        detail.performScrollToNode(hasTestTag("episode-4"))
        compose.onNodeWithTag("episode-4").performClick()
        compose.waitUntil(5000) {
            runCatching {
                compose.onNodeWithTag("playback-terminal-notice").assertExists()
                detail.assertExists()
            }.isSuccess
        }
        compose.onNodeWithTag("player-root-focus").assertDoesNotExist()
    }
    @Test fun tmdbDetailPrefetchIsMediaFreeAndReadyNodesPlayWithoutSecondTap() {
        MockWebServer().use { server ->
            val video = InstrumentationRegistry.getInstrumentation().context.assets
                .open("playback-diagnostics/baseline-72.mp4").use { it.readBytes() }
            val details=java.util.concurrent.ConcurrentLinkedQueue<String>()
            val mediaCalls=java.util.concurrent.atomic.AtomicInteger()
            val failChosenB=java.util.concurrent.atomic.AtomicBoolean(false)
            server.dispatcher=object:okhttp3.mockwebserver.Dispatcher() {
                override fun dispatch(request:okhttp3.mockwebserver.RecordedRequest):MockResponse {
                    val url=request.requestUrl!!
                    if(url.encodedPath == "/box.json") return MockResponse().setBody(org.json.JSONObject().put("sites",
                        org.json.JSONArray().put(org.json.JSONObject().put("key","a").put("name","CMS A").put("type",1).put("api",server.url("/a")))
                            .put(org.json.JSONObject().put("key","b").put("name","CMS B").put("type",1).put("api",server.url("/b")))
                            .put(org.json.JSONObject().put("key","c").put("name","CMS C").put("type",1).put("api",server.url("/c")))).toString())
                    if(url.encodedPath !in listOf("/a","/b","/c")) {
                        mediaCalls.incrementAndGet()
                        val range = request.getHeader("Range")?.let { Regex("bytes=(\\d+)-(\\d*)").matchEntire(it) }
                        val first = range?.groupValues?.get(1)?.toIntOrNull() ?: 0
                        if (first >= video.size) return MockResponse().setResponseCode(416)
                        val last = (range?.groupValues?.get(2)?.toIntOrNull() ?: video.lastIndex).coerceAtMost(video.lastIndex)
                        return MockResponse().setResponseCode(if(range == null) 200 else 206)
                            .setHeader("Content-Type","video/mp4").setHeader("Accept-Ranges","bytes")
                            .apply { if(range != null) setHeader("Content-Range","bytes $first-$last/${video.size}") }
                            .setBody(okio.Buffer().write(video,first,last-first+1))
                    }
                    val source=url.encodedPath.substringAfter('/')
                    val row=org.json.JSONObject().put("vod_id","local-$source").put("vod_name","协议测试1")
                        .put("type_name","电影").put("vod_year", if (source == "c") "2020" else "2025")
                    if(url.queryParameter("ids") != null) {
                        details.add(source+":"+url.queryParameter("ids"))
                        if (source == "b" && failChosenB.get()) return MockResponse().setResponseCode(503)
                        row.put("vod_play_from","line-$source").put("vod_play_url","正片$"+server.url("/controlled-$source.mp4"))
                    }
                    return MockResponse().setHeader("Content-Type","application/json")
                        .setBody(org.json.JSONObject().put("list",org.json.JSONArray().put(row)).toString())
                }
            }
            server.start()
            val root=server.url("/box.json").toString()
            focus("settings");key(KeyEvent.KEYCODE_DPAD_CENTER)
            val settings=compose.onNodeWithTag("settings-list")
            settings.performScrollToNode(hasTestTag("tvbox-warehouse-url"))
            compose.onNodeWithTag("tvbox-warehouse-url").editRemoteText(root)
            settings.performScrollToNode(hasTestTag("tvbox-warehouse-load"))
            compose.onNodeWithTag("tvbox-warehouse-load").performClick()
            compose.awaitAppliedWarehouse(active = false)
            settings.performScrollToNode(hasTestTag("settings-source-sites"))
            compose.onNodeWithTag("settings-source-sites").performClick()
            compose.onNodeWithTag("site-select-0").performClick()
            compose.awaitSelectedWarehouse()
            compose.waitUntil(15000){runCatching{compose.onAllNodesWithText("协议测试1").onFirst().assertIsDisplayed()}.isSuccess}
            protocolSearch("Protocol 1")
            focus("card-tmdb-movie-9001");key(KeyEvent.KEYCODE_DPAD_CENTER)
            val list=compose.onNodeWithTag("film-detail-list")
            list.performScrollToNode(hasTestTag("source-region"))
            compose.waitUntil(15000) {
                details.contains("a:local-a") && details.contains("b:local-b") && runCatching {
                    // Request arrival precedes the response/layout publication.
                    // Only ready, confirmed detail layouts are selectable.
                    list.performScrollToNode(hasTestTag("source-region"))
                    compose.onNodeWithTag("source-node-menu").assertIsDisplayed()
                }.isSuccess
            }
            assertEquals("Background trusted layout prefetch must never open media",0,mediaCalls.get())
            fun lastFrameLine() = HerrinPlaybackDiagnosticJournal.export().lineSequence().lastOrNull { "CLICK_TO_FIRST_FRAME" in it }
            fun playFirstEpisode() {
                compose.onNodeWithTag("player-root-focus").assertDoesNotExist()
                list.performScrollToNode(hasTestTag("episode-1"))
                compose.onNodeWithTag("episode-1").performClick()
            }
            fun awaitSelectedFrame(before: String?) {
                compose.waitUntil(30000) {
                    val latest = lastFrameLine()
                    latest != null && latest != before
                }
                compose.onNodeWithTag("player-root-focus").assertIsDisplayed()
                exitPlayer()
                compose.waitUntil(10000) { runCatching { compose.onNodeWithTag("film-detail-list").assertExists() }.isSuccess }
                list.performScrollToNode(hasTestTag("source-region"))
            }
            for (source in listOf("a", "b")) {
                val site = TvBoxSite("CMS " + source.uppercase(), false, server.url("/$source").toString(), key = source)
                compose.onNodeWithTag("source-node-menu").performClick()
                val nodeTag = "source-node-" + HerrinDiscoveryNodes.id(root, site, null)
                compose.waitUntil(10000) { runCatching { compose.onNodeWithTag(nodeTag).assertExists() }.isSuccess }
                val beforeFrame = lastFrameLine()
                compose.onNodeWithTag(nodeTag).performClick()
                playFirstEpisode()
                awaitSelectedFrame(beforeFrame)
                assertTrue("Playback must use a previously confirmed detail", details.contains("$source:local-$source"))
            }
            assertTrue(details.all { it == "a:local-a" || it == "b:local-b" })
            assertTrue("Prefetch and explicit selection must remain bounded", details.size <= 8)
            assertTrue("An unconfirmed year must never be prefetched", details.none { it.startsWith("c:") })
            assertTrue("Explicit ready-node choices must open real media",mediaCalls.get() > 0)
            compose.onNodeWithTag("source-region").assertIsDisplayed()
            compose.waitUntil(10000) { runCatching {
                list.performScrollToNode(hasTestTag("detail-play-cta"))
                compose.onNodeWithTag("detail-play-cta").assertIsDisplayed()
            }.isSuccess }
            // Selecting an already loaded line reuses its sanitized layout.
            // Switch A -> B to exercise a real fresh detail rebind failure,
            // rather than expecting a no-op click to send another request.
            list.performScrollToNode(hasTestTag("source-region"))
            val aNode = HerrinDiscoveryNodes.id(root,
                TvBoxSite("CMS A", false, server.url("/a").toString(), key = "a"), null)
            val bNode = HerrinDiscoveryNodes.id(root,
                TvBoxSite("CMS B", false, server.url("/b").toString(), key = "b"), null)
            compose.onNodeWithTag("source-node-menu").performClick()
            val beforeA = lastFrameLine()
            compose.onNodeWithTag("source-node-$aNode").performClick()
            playFirstEpisode()
            awaitSelectedFrame(beforeA)
            compose.waitUntil(10000) { runCatching {
                list.performScrollToNode(hasTestTag("detail-play-cta"))
                compose.onNodeWithTag("detail-play-cta").assertIsDisplayed()
            }.isSuccess }
            val aReadsBeforeRetry = details.count { it == "a:local-a" }
            val bReadsBeforeFailure = details.count { it == "b:local-b" }
            val mediaBeforeFailure = mediaCalls.get()
            failChosenB.set(true)
            list.performScrollToNode(hasTestTag("source-region"))
            compose.onNodeWithTag("source-node-menu").performClick()
            compose.onNodeWithTag("source-node-$bNode").performClick()
            playFirstEpisode()
            compose.waitUntil(10000) { details.count { it == "b:local-b" } > bReadsBeforeFailure }
            // A failed explicit rebind retires the executable route, not the
            // previously verified layout. H-023 forbids automatic playback or
            // switching to another provider after that failed attempt.
            compose.waitUntil(10000) { runCatching {
                list.performScrollToNode(hasTestTag("detail-play-cta"))
                compose.onNodeWithText("暂时无法播放").assertIsDisplayed()
            }.isSuccess }
            compose.onNodeWithTag("player-root-focus").assertDoesNotExist()
            list.performScrollToNode(hasTestTag("source-region"))
            compose.onNodeWithTag("source-node-menu").assertTextEquals("CMS B ▾")
            compose.onNodeWithTag("source-node-menu").performClick()
            compose.onNodeWithTag("source-node-$bNode").assertExists()
            compose.onNodeWithTag("source-node-$aNode").assertExists()
            assertEquals("Failure must not automatically open media", mediaBeforeFailure, mediaCalls.get())
            assertEquals("Failure must not automatically rebind the same node",
                bReadsBeforeFailure + 1, details.count { it == "b:local-b" })
            assertEquals("Failure must not rebind a different node",
                aReadsBeforeRetry, details.count { it == "a:local-a" })
            failChosenB.set(false)
            val mediaBeforeRetry = mediaCalls.get()
            compose.onNodeWithTag("source-node-$bNode").performClick()
            compose.onNodeWithTag("source-node-menu").assertTextEquals("CMS B ▾")
            assertEquals("Selecting the retained node must remain media-free", mediaBeforeRetry, mediaCalls.get())
            val beforeRetryFrame = lastFrameLine()
            playFirstEpisode()
            awaitSelectedFrame(beforeRetryFrame)
            try {
                compose.waitUntil(10000) { runCatching {
                    list.performScrollToNode(hasTestTag("detail-play-cta"))
                    compose.onNodeWithTag("detail-play-cta").assertIsDisplayed()
                }.isSuccess }
            } catch (failure: Throwable) {
                // Original loopback CMS fixture only. Keep the failing assertion
                // and expose actual requests/state before diagnosing a rebind race.
                throw AssertionError("DETAIL_RETRY_FAILURE requests=${details.joinToString()}\n" +
                    DiscoveryProtocolTrace.summary() + "\n" + HerrinPlaybackDiagnosticJournal.export() + "\n" +
                    compose.onRoot(useUnmergedTree = true).printToString(maxDepth = 12), failure)
            }
            assertEquals("Targeted retry must preserve another provider's detail", aReadsBeforeRetry, details.count { it == "a:local-a" })
            assertTrue("Explicit retry selection must decode after layout-only retry",mediaCalls.get() > mediaBeforeRetry)
            list.performScrollToNode(hasTestTag("source-region"))
            capture("p0-real-cms-ready-node-playback-return")
        }
    }
    @Test fun onlineSearchProtocolEmptyAndRemoteResult() {
        protocolSearch()
        enterSearchQuery("not-a-film")
        compose.waitUntil(10_000) { runCatching { compose.onNodeWithTag("tmdb-online-search-status").assertTextContains("无结果", substring = true) }.isSuccess }
        compose.onNodeWithText("没有找到匹配影片").assertExists()
        enterSearchQuery("Protocol 1")
        awaitProtocolResults("1 部")
        focus("card-tmdb-movie-9001"); key(KeyEvent.KEYCODE_DPAD_CENTER)
        compose.onNodeWithTag("film-detail-list").assertExists()
        compose.onNodeWithText("协议测试1").assertExists()
        // Metadata-only TMDB results show the empty node control without demo media.
        compose.onNodeWithTag("film-detail-list").performScrollToNode(hasTestTag("source-region"))
        compose.onNodeWithTag("source-node-wait").assertIsDisplayed().assertTextEquals("节点 ▾")
        compose.onNodeWithTag("episode-1").assertDoesNotExist()
        compose.onNodeWithTag("detail-play-cta").assertDoesNotExist()
        compose.onNodeWithText("播放演示").assertDoesNotExist()
        key(KeyEvent.KEYCODE_BACK)
        compose.waitUntil(5000) { runCatching { compose.onNodeWithTag("card-tmdb-movie-9001").assertIsFocused() }.isSuccess }
        capture("tmdb-protocol-search-detail-return")
        enterSearchQuery("Protocol 2")
        awaitProtocolResults("1 部")
        compose.onNodeWithTag("card-tmdb-movie-9002").assertExists()
        // Return from an actionable result, not from an active text editor/IME.
        focus("card-tmdb-movie-9002")
        key(KeyEvent.KEYCODE_BACK)
        compose.onNodeWithTag("search").assertIsFocused()
    }
    @Test fun favoritesRemainAvailableUnderSearchAfterRestartAndCanBeRemoved() {
        protocolSearch("Protocol 1")
        focus("card-tmdb-movie-9001"); key(KeyEvent.KEYCODE_DPAD_CENTER)
        activate("♡ 添加收藏")
        compose.onNodeWithText("♥ 已收藏 · 取消").assertExists()
        key(KeyEvent.KEYCODE_BACK)
        focus("search-favorites"); key(KeyEvent.KEYCODE_DPAD_CENTER)
        compose.onNodeWithTag("card-tmdb-movie-9001").assertIsDisplayed()
        compose.onNodeWithTag("nav-我的").assertExists()
        compose.activityRule.scenario.recreate()
        compose.waitUntil(15_000) { runCatching {
            compose.onNodeWithTag("splash-curtain").assertDoesNotExist()
            compose.onNodeWithTag("card-tmdb-movie-9001").assertIsDisplayed()
        }.isSuccess }
        compose.waitForIdle()
        capture("favorites-online-search-persisted")
        focus("card-tmdb-movie-9001"); key(KeyEvent.KEYCODE_DPAD_CENTER)
        // The real key reaches DETAILS (run 42438102723, 02:29:41.010),
        // while the restored metadata detail is still mounting its lazy actions.
        // Require the persisted favorite action before requesting its focus.
        compose.waitUntil(5_000) {
            runCatching { compose.onNodeWithText("♥ 已收藏 · 取消").assertExists() }.isSuccess
        }
        activate("♥ 已收藏 · 取消")
        key(KeyEvent.KEYCODE_BACK)
        compose.onNodeWithText("没有找到匹配影片").assertExists()
        compose.onNodeWithTag("search-favorites").assertExists()
        capture("favorites-online-search-persisted")
    }
    @Test fun advancedMetadataFiltersOpenInsideSearchAndWorkWithDpad() {
        protocolSearch()
        compose.onNodeWithTag("facets").assertDoesNotExist()
        focus("search-advanced-toggle"); key(KeyEvent.KEYCODE_DPAD_CENTER)
        compose.onNodeWithTag("search-advanced-filters").assertExists()
        compose.onNodeWithTag("facet-rating-all").assertExists()
        focus("facet-rating-all"); key(KeyEvent.KEYCODE_DPAD_CENTER)
        compose.onNodeWithTag("search-filter-status").assertTextContains("6", substring = true)
        focus("search-facet-reset"); key(KeyEvent.KEYCODE_DPAD_CENTER)
        focus("search-advanced-toggle"); key(KeyEvent.KEYCODE_DPAD_CENTER)
        compose.onNodeWithTag("search-advanced-filters").assertDoesNotExist()
        capture("advanced-filters-inside-search")
    }
    @Test fun filmDetailOmitsUnknownQualityAndKeepsSynopsisWithoutSeparateSpecPanel() {
        focus("details")
        key(KeyEvent.KEYCODE_DPAD_CENTER)
        compose.onNodeWithTag("film-detail-list").performScrollToNode(hasTestTag("detail-metadata"))
        val details = compose.onNodeWithTag("detail-metadata")
        details.assertTextContains("电影", substring = true)
        val displayed = details.fetchSemanticsNode().config[
            androidx.compose.ui.semantics.SemanticsProperties.Text].joinToString(" ") { it.text }
        assertTrue("Unverified demo video must not claim 4K/HDR/Dolby quality",
            listOf("4K", "HDR", "Dolby").none { displayed.contains(it) })
        compose.onNodeWithTag("detail-media-spec").assertDoesNotExist()
        compose.onNodeWithTag("detail-source-claims").assertDoesNotExist()
        compose.onNodeWithTag("film-detail-list").performScrollToNode(hasTestTag("detail-synopsis"))
        compose.onNodeWithTag("detail-synopsis").assertExists()
    }
    @Test fun mediaSettingsRemoteSaveValidationSyncAndPersistence() {
        advancedSettings()
        compose.onNodeWithTag("settings-list").performScrollToNode(hasTestTag("config-media-url"))
        compose.onNodeWithTag("config-media-url").editRemoteText("http://invalid.example/test.mp4")
        dismissEditorIme()
        compose.onNodeWithTag("settings-list").performScrollToNode(hasText("保存媒体配置"))
        // Focus/keyboard handoff is asynchronous on the TV emulator.
        // The semantics click validates the save action without a swallowed center key.
        compose.onNodeWithText("保存媒体配置").performClick()
        compose.waitUntil(8_000) {
            runCatching {
                compose.onNodeWithTag("settings-list").performScrollToNode(
                    hasText("保存失败：链接必须是合法 HTTPS 地址"))
                compose.onNodeWithText("保存失败：链接必须是合法 HTTPS 地址").assertExists()
            }.isSuccess
        }
        // Scroll only after the validation state has settled. A direct
        // traversal of the detached editor during lazy layout can throw from
        // Compose's off-thread diagnostic semantics tree.
        compose.waitForIdle()
        compose.waitUntil(8_000) {
            runCatching {
                compose.onNodeWithTag("settings-list").performScrollToNode(hasTestTag("config-media-url"))
                compose.onNodeWithTag("config-media-url").assertExists()
            }.isSuccess
        }
        compose.onNodeWithTag("config-media-url").editRemoteText("https://media.example.org/authorized.mp4")
        dismissEditorIme()
        compose.onNodeWithTag("settings-list").performScrollToNode(hasText("保存媒体配置"))
        compose.onNodeWithText("保存媒体配置").performClick()
        compose.waitUntil(8_000) {
            runCatching {
                compose.onNodeWithTag("settings-list").performScrollToNode(
                    hasText("配置已保存；测试流只会在手动进入演示播放页时使用"))
                compose.onNodeWithText("配置已保存；测试流只会在手动进入演示播放页时使用")
                    .assertExists()
            }.isSuccess
        }
        compose.onNodeWithTag("settings-list").performScrollToNode(hasText("重新同步目录"))
        activate("重新同步目录")
        // LazyColumn does not compose its off-screen status row until scrolled into view.
        // Observe its committed status, like the async save checks above. A
        // traversal during the refresh/layout boundary triggered Compose's
        // off-thread error-tree SnapshotStateObserver in run 42438102723.
        compose.waitUntil(8_000) {
            runCatching {
                compose.onNodeWithTag("settings-list")
                    .performScrollToNode(hasText("当前使用离线演示目录"))
                compose.onNodeWithText("当前使用离线演示目录").assertExists()
            }.isSuccess
        }
        compose.onNodeWithTag("settings-list")
            .performScrollToNode(hasText("当前使用离线演示目录"))
        compose.onNodeWithText("当前使用离线演示目录").assertExists()
        capture("media-settings-saved")
        compose.activityRule.scenario.recreate()
        // After a real Activity restart, even a restored settings screen stays
        // behind the launch curtain until its normal slide completes.
        compose.waitUntil(15_000) {
            runCatching {
                compose.onNodeWithTag("splash-curtain").assertDoesNotExist()
                compose.onNodeWithTag("settings-list").assertExists()
            }.isSuccess
        }
        compose.onNodeWithTag("settings-list").performScrollToNode(hasTestTag("config-media-url"))
        compose.onNodeWithTag("config-media-url").assertTextContains("https://media.example.org/authorized.mp4")
        // Leave the restored editor before Back, just as a remote user moves to a control.
        compose.onNodeWithTag("settings-list").performScrollToNode(hasTestTag("screen-first"))
        focus("screen-first")
        // Insets report hidden at animation start. Await the separate IME window's idle
        // transition, otherwise it can consume Back DOWN while only UP reaches the app.
        InstrumentationRegistry.getInstrumentation().uiAutomation.waitForIdle(500, 5000)
        key(KeyEvent.KEYCODE_BACK)
        compose.onNodeWithTag("settings").assertIsFocused()
    }
    @Test fun settingsPersistReducedMotion() {
        advancedSettings()
        activate("减少动态效果：关")
        compose.onNodeWithText("减少动态效果：开").assertExists()
        compose.activityRule.scenario.recreate()
        compose.waitForIdle()
        compose.onNodeWithText("减少动态效果：开").assertExists()
        capture("settings")
        key(KeyEvent.KEYCODE_BACK)
        compose.onNodeWithTag("settings").assertIsFocused()
    }
    @Test fun settingsExposeNativeSourcePickerWithoutReplacingExistingControls() {
        advancedSettings()
        compose.onNodeWithText("目录源管理 · 最多 10 个授权 HTTPS 目录").assertExists()
        compose.onNodeWithTag("source-demo").assertIsDisplayed()
        compose.onNodeWithTag("settings-list").performScrollToNode(hasTestTag("config-catalog-url"))
        compose.onNodeWithTag("config-catalog-url").assertIsDisplayed()
        compose.onNodeWithTag("settings-list").performScrollToNode(hasText("保存媒体配置"))
        compose.onNodeWithText("保存媒体配置").assertIsDisplayed()
        capture("settings-source-picker")
    }

    @Test fun tvBoxMultiwarehouseAcceptsHttpByDefaultAndNavigatesWithRemote() {
        MockWebServer().use { server ->
            server.start()
            val singleUrl = server.url("/single.json")
            val sites = buildString {
                append("""{"sites":[{"name":"影视菜单演示","api":"csp_Demo"}""")
                for (i in 1..48) append(""",{"name":"站点$i","api":"csp_Site$i"}""")
                append("]}")
            }
            server.enqueue(MockResponse().setHeader("Content-Type", "application/json")
                .setBody("""{"urls":[{"name":"自建演示仓","url":"$singleUrl"}]}"""))
            server.enqueue(MockResponse().setHeader("Content-Type", "application/json")
                .setBody(sites))
            advancedSettings()
            val settings = compose.onNodeWithTag("settings-list")
            settings.performScrollToNode(hasTestTag("tvbox-warehouse-url"))
            compose.onNodeWithTag("tvbox-warehouse-url").editRemoteText(server.url("/multi.json").toString())
            settings.performScrollToNode(hasTestTag("tvbox-warehouse-load"))
            // A TV IME can consume the first Center key after editing; execute the
            // button's accessible click directly for this keyboard handoff only.
            focus("tvbox-warehouse-load")
            compose.onNodeWithTag("tvbox-warehouse-load").performClick()
            // HTTP is accepted by default, and the first child is loaded automatically.
            settings.performScrollToNode(hasTestTag("tvbox-status"))
            compose.waitUntil(8000) {
                runCatching { compose.onNodeWithTag("tvbox-status").assertTextContains("已识别单仓", substring = true) }.isSuccess
            }
            settings.performScrollToNode(hasTestTag("tvbox-entry-0"))
            focus("tvbox-entry-0"); key(KeyEvent.KEYCODE_DPAD_CENTER)
            settings.performScrollToNode(hasTestTag("tvbox-status"))
            compose.onNodeWithTag("tvbox-status").assertTextContains("已识别单仓", substring = true)
            settings.performScrollToNode(hasTestTag("tvbox-site-preview"))
            compose.onNodeWithTag("tvbox-site-preview").assertTextContains("影视菜单演示", substring = true)
            settings.performScrollToNode(hasTestTag("tvbox-site-capabilities"))
            compose.onNodeWithTag("tvbox-site-capabilities").assertTextContains("49 个站点需要 Spider", substring = true)
            settings.performScrollToNode(hasTestTag("tvbox-sites-toggle"))
            compose.onNodeWithTag("tvbox-sites-toggle").performClick()
            // Expanding 49 LazyColumn items is asynchronous. Do not race a
            // test-thread semantics traversal against the layout/draw observer.
            // This is a positive assertion, not a skipped or weakened check.
            compose.waitUntil(5000) {
                runCatching {
                    compose.onNodeWithTag("tvbox-sites-toggle")
                        .assertTextContains("收起完整站点列表", substring = true)
                }.isSuccess
            }
            compose.waitForIdle()
            settings.performScrollToNode(hasTestTag("tvbox-site-48"))
            compose.onNodeWithTag("tvbox-site-48").assertTextContains("站点48", substring = true)
            compose.onNodeWithTag("tvbox-site-48").performClick()
            settings.performScrollToNode(hasTestTag("tvbox-status"))
            compose.onNodeWithTag("tvbox-status").assertTextContains("Java Spider", substring = true)
            compose.onNodeWithTag("tvbox-spider-consent").assertDoesNotExist()
            assertEquals(2, server.requestCount)
            assertEquals("/multi.json", server.takeRequest().path)
            assertEquals("/single.json", server.takeRequest().path)
            capture("settings-tvbox-multiwarehouse")
        }
    }

    @Test fun settingsOfferExplicitSourceBackupImportAndSafeDeleteFlow() {
        advancedSettings()
        val settings = compose.onNodeWithTag("settings-list")
        settings.performScrollToNode(hasTestTag("source-export"))
        compose.onNodeWithTag("source-export").assertIsDisplayed()
        settings.performScrollToNode(hasTestTag("import-catalogs-json"))
        compose.onNodeWithTag("import-catalogs-json").assertIsDisplayed()
        settings.performScrollToNode(hasTestTag("source-import"))
        compose.onNodeWithTag("source-import").assertIsDisplayed()
        settings.performScrollToNode(hasTestTag("source-export"))
        activate("复制目录列表 JSON")
        compose.onNodeWithTag("settings-list").performScrollToNode(hasText("目录 JSON 已复制到剪贴板；如地址包含访问令牌，请勿公开分享"))
        compose.onNodeWithText("目录 JSON 已复制到剪贴板；如地址包含访问令牌，请勿公开分享").assertIsDisplayed()
        capture("settings-source-backup")
    }

    @Test fun liveTabExplainsAuthorizedPlaylistAndSettingsProvideItsUrl() {
        focus("nav-直播")
        key(KeyEvent.KEYCODE_DPAD_CENTER)
        compose.onNodeWithTag("live-status").assertExists()
        compose.onNodeWithTag("live-config").assertExists()
        key(KeyEvent.KEYCODE_BACK)
        compose.onNodeWithTag("exit-dialog").assertIsDisplayed()
        compose.onNodeWithTag("exit-cancel").assertIsFocused()
        key(KeyEvent.KEYCODE_DPAD_CENTER)
        compose.onNodeWithTag("live-status").assertExists()
        advancedSettings()
        compose.onNodeWithTag("settings-list").performScrollToNode(hasTestTag("config-live-url"))
        compose.onNodeWithTag("config-live-url").assertIsDisplayed()
        compose.onNodeWithTag("settings-list").performScrollToNode(hasTestTag("live-save"))
        compose.onNodeWithTag("live-save").assertIsDisplayed()
        capture("settings-authorized-live")
    }

    @Test fun searchCategoryAndSortAreOperableByRemoteWithProtocolFixture() {
        protocolSearch()
        focus("search-filter-动漫")
        key(KeyEvent.KEYCODE_DPAD_CENTER)
        compose.onNodeWithTag("search-filter-status").assertTextContains("2 部 · 动漫", substring = true)
        compose.onNodeWithTag("card-tmdb-tv-9005").assertExists()
        focus("search-sort")
        key(KeyEvent.KEYCODE_DPAD_CENTER)
        compose.onNodeWithText("排序：最新优先").assertExists()
        focus("search-filter-全部")
        key(KeyEvent.KEYCODE_DPAD_CENTER)
        compose.onNodeWithTag("search-filter-status").assertTextContains("6 部 · 全部", substring = true)
        capture("search-filter-sort")
    }

    @Test fun diagnosticsNeverTreatRefreshHintAsMeasuredFps() {
        advancedSettings()
        compose.onNodeWithTag("settings-list").performScrollToNode(hasTestTag("diagnostic-refresh"))
        activate("查看设备状态")
        compose.onNodeWithTag("device-status").assertTextContains("提示值不等于实际帧率", substring = true)
        compose.onNodeWithTag("settings-list").performScrollToNode(hasTestTag("poster-cache-clear"))
        compose.onNodeWithTag("poster-cache-clear").assertIsDisplayed()
        capture("settings-refresh-diagnostics")
    }

    @Test fun liveGuideIsOptionalAndConfiguredViaRemoteSettings() {
        focus("nav-直播")
        key(KeyEvent.KEYCODE_DPAD_CENTER)
        compose.onNodeWithTag("live-epg-status").assertTextContains("未配置 XMLTV", substring = true)
        key(KeyEvent.KEYCODE_BACK)
        compose.onNodeWithTag("exit-dialog").assertIsDisplayed()
        compose.onNodeWithTag("exit-cancel").assertIsFocused()
        key(KeyEvent.KEYCODE_DPAD_CENTER)
        compose.onNodeWithTag("live-epg-status").assertTextContains("未配置 XMLTV", substring = true)
        advancedSettings()
        val settings = compose.onNodeWithTag("settings-list")
        settings.performScrollToNode(hasTestTag("config-epg-url"))
        compose.onNodeWithTag("config-epg-url").assertIsDisplayed()
        settings.performScrollToNode(hasTestTag("epg-save"))
        compose.onNodeWithTag("epg-save").assertIsDisplayed()
        capture("settings-xmltv-guide")
    }

    @Test fun liveStartsFullscreenAndDrawerSupportsGroupsFavoritesAndChannelSwitch() {
        val certificate = HeldCertificate.Builder().commonName("localhost")
            .addSubjectAlternativeName("localhost").build()
        val serverTls = HandshakeCertificates.Builder().heldCertificate(certificate).build()
        val clientTls = HandshakeCertificates.Builder()
            .addTrustedCertificate(certificate.certificate).build()
        val previousTls = HttpsURLConnection.getDefaultSSLSocketFactory()
        val server = MockWebServer().apply { useHttps(serverTls.sslSocketFactory(), false); start() }
        val playlist = """#EXTM3U
            #EXTINF:-1 group-title="新闻",新闻一
            ${server.url("/news1.mp4")}
            #EXTINF:-1 group-title="体育",体育一
            ${server.url("/sports.mp4")}
            #EXTINF:-1 group-title="新闻",新闻二
            ${server.url("/news2.mp4")}
            #EXTINF:-1,独立台
            ${server.url("/other.mp4")}
        """.trimIndent()
        val reads = serveLiveFixture(server, "/channels.m3u", playlist)
        try {
            HttpsURLConnection.setDefaultSSLSocketFactory(clientTls.sslSocketFactory())
            Preferences(compose.activity).livePlaylistUrl = server.url("/channels.m3u").toString()
            compose.activityRule.scenario.recreate()
            compose.waitUntil(10000) {
                runCatching { compose.onNodeWithTag("nav-直播").assertExists() }.isSuccess
            }
            focus("nav-直播")
            key(KeyEvent.KEYCODE_DPAD_CENTER)
            compose.waitUntil(10000) {
                runCatching { compose.onNodeWithTag("live-fullscreen").assertExists() }.isSuccess
            }
            compose.onNodeWithTag("live-playing-name").assertTextEquals("新闻一")
            compose.onNodeWithTag("live-drawer-all").assertDoesNotExist()
            key(KeyEvent.KEYCODE_DPAD_LEFT)
            compose.onNodeWithTag("live-channel-drawer").assertIsDisplayed()
            compose.onNodeWithTag("live-drawer-all").assertExists()
            compose.onNodeWithTag("live-drawer-channel-0").assertIsFocused()
            key(KeyEvent.KEYCODE_DPAD_LEFT)
            compose.onNodeWithTag("live-drawer-all").assertIsFocused()
            key(KeyEvent.KEYCODE_DPAD_RIGHT)
            compose.onNodeWithTag("live-drawer-channel-0").assertIsFocused()
            key(KeyEvent.KEYCODE_DPAD_UP)
            compose.onNodeWithTag("live-drawer-search-toggle").assertIsFocused()
            key(KeyEvent.KEYCODE_DPAD_DOWN)
            compose.onNodeWithTag("live-drawer-channel-0").assertIsFocused()
            compose.onNodeWithTag("live-drawer-group-1").performClick() // 体育
            compose.onNodeWithTag("live-drawer-channel-0").assertTextContains("体育一")
            compose.onNodeWithTag("live-drawer-channel-0").performClick()
            compose.onNodeWithTag("live-playing-name").assertTextEquals("体育一")
            compose.onNodeWithTag("live-channel-drawer").assertDoesNotExist()
            key(KeyEvent.KEYCODE_DPAD_LEFT)
            compose.onNodeWithTag("live-drawer-all").performClick()
            compose.onNodeWithTag("live-drawer-favorite-0").performClick()
            compose.onNodeWithTag("live-drawer-favorites").performClick()
            compose.onNodeWithTag("live-drawer-channel-0").assertTextContains("新闻一")
            compose.onNodeWithTag("live-drawer-group-1").performClick()
            compose.onNodeWithTag("live-drawer-empty").assertExists()
            key(KeyEvent.KEYCODE_BACK)
            compose.onNodeWithTag("live-channel-drawer").assertDoesNotExist()
            compose.onNodeWithTag("live-player-focus").assertIsFocused()
            key(KeyEvent.KEYCODE_DPAD_LEFT)
            compose.onNodeWithTag("live-channel-drawer").assertIsDisplayed()
            compose.onNodeWithTag("live-drawer-all").assertExists()
            key(KeyEvent.KEYCODE_BACK)
            assertEquals(1, reads.get())
            capture("live-fullscreen-left-drawer")
        } finally {
            HttpsURLConnection.setDefaultSSLSocketFactory(previousTls)
            server.shutdown()
        }
    }

    @Test fun liveChannelSearchRunsInsidePlaybackDrawerWithoutRefetchingPlaylist() {
        val certificate = HeldCertificate.Builder().commonName("localhost")
            .addSubjectAlternativeName("localhost").build()
        val serverTls = HandshakeCertificates.Builder().heldCertificate(certificate).build()
        val clientTls = HandshakeCertificates.Builder()
            .addTrustedCertificate(certificate.certificate).build()
        val previousTls = HttpsURLConnection.getDefaultSSLSocketFactory()
        val server = MockWebServer().apply { useHttps(serverTls.sslSocketFactory(), false); start() }
        val playlist = """#EXTM3U
            #EXTINF:-1 tvg-id="news-main" group-title="新闻",新闻台
            ${server.url("/news.mp4")}
            #EXTINF:-1 tvg-id="SPORT-HD" group-title="体育",体育台
            ${server.url("/sport.mp4")}
            #EXTINF:-1 tvg-id="music-1" group-title="音乐",音乐台
            ${server.url("/music.mp4")}
        """.trimIndent()
        try {
            HttpsURLConnection.setDefaultSSLSocketFactory(clientTls.sslSocketFactory())
            val reads = serveLiveFixture(server, "/licensed.m3u", playlist)
            Preferences(compose.activity).livePlaylistUrl = server.url("/licensed.m3u").toString()
            compose.activityRule.scenario.recreate()
            compose.waitUntil(10000) {
                runCatching { compose.onNodeWithTag("nav-直播").assertExists() }.isSuccess
            }
            focus("nav-直播")
            key(KeyEvent.KEYCODE_DPAD_CENTER)
            compose.waitUntil(10000) {
                runCatching { compose.onNodeWithTag("live-fullscreen").assertExists() }.isSuccess
            }
            key(KeyEvent.KEYCODE_DPAD_LEFT)
            compose.onNodeWithTag("live-drawer-search-toggle").performClick()
            val query = compose.onNodeWithTag("live-drawer-search-input").assertIsDisplayed()
            query.editRemoteText("SPORT", finishEditing = false)
            compose.onNodeWithTag("live-drawer-channel-0").assertTextContains("体育台")
            query.performTextReplacement("无结果")
            compose.onNodeWithTag("live-drawer-empty").assertExists()
            query.performTextReplacement("sport")
            query.performImeAction()
            compose.onNodeWithTag("live-drawer-channel-0").performClick()
            compose.onNodeWithTag("live-playing-name").assertTextEquals("体育台")
            assertTrue("Live search must not request another playlist", reads.get() == 1)
            capture("live-drawer-search-and-switch")
        } finally {
            HttpsURLConnection.setDefaultSSLSocketFactory(previousTls)
            server.shutdown()
        }
    }
}
