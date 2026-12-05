package tv.herrin.app

import android.os.SystemClock
import android.view.KeyEvent
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.MediaType.Companion.toMediaType

class P0ExitAndEntryTest {
    @get:Rule(order=0) val reset=object:ExternalResource(){ override fun before(){
        InstrumentationRegistry.getInstrumentation().targetContext.getSharedPreferences("herrin",0).edit().clear().commit()
    }}
    @get:Rule(order=1) val compose=createAndroidComposeRule<MainActivity>()
    private fun ready(){ compose.waitUntil(15000){ runCatching { compose.onNodeWithTag("splash-curtain").assertDoesNotExist() }.isSuccess } }
    private fun back(){ SystemClock.sleep(320); InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(KeyEvent.KEYCODE_BACK);compose.waitForIdle() }
    @Test fun everyTopLevelCategoryConfirmsAndCancelRetainsItsActualFocus(){
        ready()
        for(cat in listOf("首页","电影","剧集","动漫","综艺","纪录片","Top 250","我的","直播")){
            val nav=compose.onNodeWithTag("nav-$cat")
            nav.performSemanticsAction(SemanticsActions.RequestFocus){it()};nav.performClick()
            back()
            compose.onNodeWithTag("exit-dialog").assertIsDisplayed()
            compose.onNodeWithTag("exit-cancel").assertIsFocused()
            compose.onNodeWithTag("exit-cancel").performClick()
            compose.waitForIdle()
            compose.onNodeWithTag("exit-dialog").assertDoesNotExist()
            nav.assertIsFocused()
            assertFalse(compose.activity.isFinishing)
        }
    }
    @Test fun identicalGrayButtonsNavigateBothWaysAndBackCancels(){
        ready();back()
        val a=compose.onNodeWithTag("exit-confirm"); val b=compose.onNodeWithTag("exit-cancel")
        b.assertIsFocused()
        val left=a.captureToImage().toPixelMap();val right=b.captureToImage().toPixelMap()
        val first=left[(left.width*.2f).toInt(),left.height/2]
        val second=right[(right.width*.2f).toInt(),right.height/2]
        assertEquals(ExitButtonBackground.toArgb(), first.toArgb());assertEquals(first.toArgb(),second.toArgb())
        assertEquals(a.fetchSemanticsNode().boundsInRoot.size,b.fetchSemanticsNode().boundsInRoot.size)
        InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_LEFT);compose.waitForIdle();a.assertIsFocused()
        InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_RIGHT);compose.waitForIdle();b.assertIsFocused()
        val i=InstrumentationRegistry.getInstrumentation()
        i.uiAutomation.executeShellCommand("mkdir -p /data/local/tmp/herrin-test-evidence").close()
        i.uiAutomation.executeShellCommand("screencap -p /data/local/tmp/herrin-test-evidence/exit-confirmation.png").use { fd->java.io.FileInputStream(fd.fileDescriptor).use{it.readBytes()} }
        // Fixed offline demo only. Never export a QR or a user's service form.
        val screen=i.uiAutomation.takeScreenshot()
        val preview=android.graphics.Bitmap.createScaledBitmap(screen,640,360,true)
        val bytes=java.io.ByteArrayOutputStream()
        preview.compress(android.graphics.Bitmap.CompressFormat.JPEG,80,bytes)
        val chunks=android.util.Base64.encodeToString(bytes.toByteArray(),android.util.Base64.NO_WRAP).chunked(3000)
        chunks.forEachIndexed { index,chunk->android.util.Log.i("HerrinExitPreview","EXIT_FRAME ${index+1}/${chunks.size} $chunk") }
        if(preview!==screen) preview.recycle()
        screen.recycle()
        back();compose.onNodeWithTag("exit-dialog").assertDoesNotExist();assertFalse(compose.activity.isFinishing)
    }
    @Test fun explicitExitFinishesActivityWithoutErasingSettings(){
        ready()
        val c=InstrumentationRegistry.getInstrumentation().targetContext
        c.getSharedPreferences("herrin",0).edit().putString("exit-test-marker","preserved").commit()
        back();compose.onNodeWithTag("exit-confirm").performClick()
        InstrumentationRegistry.getInstrumentation().waitForIdleSync()
        assertTrue(compose.activity.isFinishing || compose.activity.isDestroyed)
        assertEquals("preserved",c.getSharedPreferences("herrin",0).getString("exit-test-marker",""))
    }
    @Test fun detailsReturnDoesNotConfirmAndNormalSettingsExposeOneSharedConfigCenter(){
        ready();compose.onNodeWithTag("card-orbit").performClick()
        compose.onNodeWithTag("film-detail-list").assertExists();back()
        compose.onNodeWithTag("exit-dialog").assertDoesNotExist()
        compose.onNodeWithTag("settings").performClick()
        compose.onNodeWithTag("phone-config-main").assertIsDisplayed()
        compose.onNodeWithTag("phone-config-main").performSemanticsAction(SemanticsActions.RequestFocus){it()}
        compose.onNodeWithTag("phone-config-main").performClick()
        compose.onNodeWithTag("phone-config-dialog").assertIsDisplayed()
        compose.onNodeWithTag("phone-config-close").assertIsDisplayed()
        back();compose.onNodeWithTag("phone-config-dialog").assertDoesNotExist()
        compose.onNodeWithTag("exit-dialog").assertDoesNotExist()
        compose.onNodeWithTag("settings-module-海报与资料").performClick()
        compose.onNodeWithTag("phone-config-main").performClick()
        compose.onAllNodesWithTag("phone-config-dialog").assertCountEquals(1)
        back();compose.onNodeWithTag("settings-list").assertExists()
    }
    @Test fun rapidAndRepeatedBackNeverFinishesOrStacksDialogs(){
        ready()
        val i=InstrumentationRegistry.getInstrumentation()
        repeat(5){i.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)}
        compose.waitForIdle()
        assertTrue(compose.onAllNodesWithTag("exit-dialog").fetchSemanticsNodes().size<=1)
        assertFalse(compose.activity.isFinishing)
        val down=SystemClock.uptimeMillis()
        repeat(12){ i.sendKeySync(KeyEvent(down,SystemClock.uptimeMillis(),KeyEvent.ACTION_DOWN,KeyEvent.KEYCODE_BACK,it)) }
        i.sendKeySync(KeyEvent(down,SystemClock.uptimeMillis(),KeyEvent.ACTION_UP,KeyEvent.KEYCODE_BACK,0))
        compose.waitForIdle();assertFalse(compose.activity.isFinishing)
    }

    private class TestPhone(val origin: String, val client: okhttp3.OkHttpClient) {
        var session = ""
        fun post(path: String, data: org.json.JSONObject): org.json.JSONObject =
            client.newCall(okhttp3.Request.Builder().url(origin + path).header("Origin", origin)
                .header("X-Herrin-Session", session).post(data.toString().toRequestBody("application/json".toMediaType())).build())
                .execute().use { assertEquals(200, it.code); org.json.JSONObject(it.body!!.string()) }
    }

    private fun pairPhone(): TestPhone {
        var decoded: String? = null
        compose.waitUntil(5000) {
            decoded = runCatching {
                compose.onNodeWithTag("phone-config-address").assertTextContains("https://", substring=true)
                val pixels = compose.onNodeWithTag("phone-config-qr").assertIsDisplayed().captureToImage().toPixelMap()
                val colors = IntArray(pixels.width * pixels.height) { i -> pixels[i % pixels.width, i / pixels.width].toArgb() }
                com.google.zxing.MultiFormatReader().decode(com.google.zxing.BinaryBitmap(
                    com.google.zxing.common.HybridBinarizer(com.google.zxing.RGBLuminanceSource(pixels.width, pixels.height, colors)))).text
            }.getOrNull()?.takeIf { it.startsWith("https://") }
            decoded != null
    }
    val qr = requireNotNull(decoded)
    val origin = qr.substringBefore("/#")
    val identity=LanTlsIdentity(InstrumentationRegistry.getInstrumentation().targetContext).load(java.net.URI(origin).host)
    val trust=okhttp3.tls.HandshakeCertificates.Builder().addTrustedCertificate(identity.certificate).build()
    val client=okhttp3.OkHttpClient.Builder().sslSocketFactory(trust.sslSocketFactory(),trust.trustManager).build()
    val pair = org.json.JSONObject().put("pairing", qr.substringAfter('#'))
    val phone = TestPhone(origin, client)
    assertTrue(phone.post("/pair", pair).getBoolean("pending"))
    compose.waitUntil(5000) { runCatching { compose.onNodeWithTag("phone-config-approve").assertIsDisplayed() }.isSuccess }
    compose.onNodeWithTag("phone-config-approve").performClick()
    phone.session = phone.post("/pair", pair).getString("session")
    return phone
    }

    @Test fun phoneHttpsSaveOfHttpWarehouseRefreshesTvWithoutRemoteApply() {
        ready()
        okhttp3.mockwebserver.MockWebServer().use { fixture ->
            fixture.start()
            // Concurrent first-node CMS loading must not consume another import's response.
            // Route fixture responses by request path, not a shared FIFO queue.
            fixture.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
                override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest): okhttp3.mockwebserver.MockResponse =
                    when (request.path?.substringBefore('?')) {
                        "/box.json" -> okhttp3.mockwebserver.MockResponse()
                            .setHeader("Content-Type", "application/json")
                            .setBody("""{"sites":[{"name":"扫码刷新样本","api":"${fixture.url("/cms")}"}]}""")
                        "/cms" -> okhttp3.mockwebserver.MockResponse()
                            .setHeader("Content-Type", "application/json")
                            .setBody("""{"list":[{"vod_id":"first","vod_name":"首个影视节点","type_name":"电影"}]}""")
                        "/denied.json" -> okhttp3.mockwebserver.MockResponse().setResponseCode(403)
                        "/invalid.json" -> okhttp3.mockwebserver.MockResponse().setBody("not-json")
                        "/warehouses.json" -> okhttp3.mockwebserver.MockResponse().setBody("""{"urls":[]}""")
                        else -> okhttp3.mockwebserver.MockResponse().setResponseCode(404)
                    }
            }
            compose.onNodeWithTag("settings").performClick()
            compose.onNodeWithTag("phone-config-main").performClick()
            compose.onNodeWithTag("phone-config-http").assertDoesNotExist()
            val phone = pairPhone()
            val submitted = phone.post("/sources", org.json.JSONObject().put("url", fixture.url("/box.json").toString()))
            assertEquals("SAVED", submitted.getString("state"))
            val importId = submitted.getString("importId")
            compose.waitUntil(15000) {
                phone.post("/sources/status", org.json.JSONObject().put("importId", importId)).getString("state") == "ACTIVE"
            }
            assertEquals(fixture.url("/box.json").toString(),
                Preferences(InstrumentationRegistry.getInstrumentation().targetContext).tvBoxWarehouseUrl)
            compose.waitUntil(15000) {
                Preferences(InstrumentationRegistry.getInstrumentation().targetContext)
                    .tvBoxLastWorkingSiteId.isNotBlank()
            }
            assertEquals("Phone import loads exactly its first node", 2, fixture.requestCount)
            val workingRoot = fixture.url("/box.json").toString()
            for ((path, code) in listOf(
                "/denied.json" to "SOURCE_HTTP_403",
                "/invalid.json" to "SOURCE_BODY_INVALID",
                "/warehouses.json" to "SOURCE_WAREHOUSE_PARSE_FAILED"
            )) {
                val failed = phone.post("/sources", org.json.JSONObject().put("url", fixture.url(path).toString()))
                var result = org.json.JSONObject()
                compose.waitUntil(15000) {
                    result = phone.post("/sources/status", org.json.JSONObject().put("importId", failed.getString("importId")))
                    result.optString("state") == "FAILED"
                }
                assertEquals(code, result.getString("code"))
                assertEquals(workingRoot, Preferences(InstrumentationRegistry.getInstrumentation().targetContext).tvBoxWarehouseUrl)
            }
            compose.onNodeWithTag("phone-config-close").performClick()
            assertEquals(workingRoot, Preferences(InstrumentationRegistry.getInstrumentation().targetContext).tvBoxWarehouseUrl)
            compose.onNodeWithTag("settings-source-sites").assertExists()
            val requests = (0 until fixture.requestCount).mapNotNull {
                fixture.takeRequest(1, java.util.concurrent.TimeUnit.SECONDS)?.path?.substringBefore('?')
            }
            assertEquals(listOf("/box.json", "/denied.json", "/invalid.json", "/warehouses.json"),
                requests.filterNot { it == "/cms" })
            assertEquals("Only one first-node CMS request", 1, requests.count { it == "/cms" })
        }
    }
    @Test fun firstPhoneImportSearchesAllApprovedJavaSitesWithoutSelectingAnySite() {
        ready()
        val inst = InstrumentationRegistry.getInstrumentation()
        val context = inst.targetContext
        val bytes = inst.context.assets.open("m467-spider.jar").use { it.readBytes() }
        val hash = java.security.MessageDigest.getInstance("MD5").digest(bytes).joinToString("") { "%02x".format(it) }
        val file = java.io.File(java.io.File(context.codeCacheDir, "herrin-spider").apply { mkdirs() }, "$hash.jar")
        file.delete()
        file.writeBytes(bytes)
        assertTrue(file.setReadOnly())
        val jar = "https://controlled.invalid/phone-fixture.jar;md5;$hash"
        try {
            okhttp3.mockwebserver.MockWebServer().use { fixture ->
                fixture.start()
                val catalog = """{"list":[{"vod_id":"phone-target","vod_name":"Original synthetic fixture","type_name":"电影"}]}"""
                val work = TvBoxVodCodec.decode(catalog).single()
                val root = fixture.url("/box.json").toString()
                fixture.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
                    override fun dispatch(req: okhttp3.mockwebserver.RecordedRequest): okhttp3.mockwebserver.MockResponse =
                        when (req.path?.substringBefore('?')) {
                            "/box.json" -> okhttp3.mockwebserver.MockResponse().setHeader("Content-Type", "application/json").setBody("""{
                                "spider":"$jar","sites":[
                                  {"key":"phone-cms","name":"片库","api":"${fixture.url("/catalog")}"},
                                  {"key":"phone-spider-a","name":"受控甲","api":"csp_Fixture"},
                                  {"key":"phone-spider-b","name":"受控乙","api":"csp_Fixture"},
                                  {"key":"phone-spider-disabled","name":"禁搜样本","api":"csp_Fixture","searchable":0}
                                ]}
                            """)
                            "/catalog" -> okhttp3.mockwebserver.MockResponse().setHeader("Content-Type", "application/json").setBody(catalog)
                            else -> okhttp3.mockwebserver.MockResponse().setResponseCode(404)
                        }
                }
                compose.onNodeWithTag("settings").performClick()
                compose.onNodeWithTag("phone-config-main").performClick()
                val phone = pairPhone()
                val saved = phone.post("/sources", org.json.JSONObject().put("url", root))
                assertEquals("SAVED", saved.getString("state"))
                compose.waitUntil(15_000) {
                    runCatching { compose.onNodeWithTag("phone-runtime-review").assertIsDisplayed() }.isSuccess
                }
                assertFalse(Preferences(context).tvBoxRuntimeGrants(root).approves(root, jar))
                compose.waitUntil(5_000) {
                    runCatching { compose.onNodeWithTag("phone-runtime-later").assertIsFocused() }.isSuccess
                }
                inst.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_RIGHT)
                compose.onNodeWithTag("phone-runtime-allow").assertIsFocused()
                inst.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_CENTER)
                compose.waitUntil(8_000) { Preferences(context).tvBoxRuntimeGrants(root).approves(root, jar) }
                compose.waitUntil(8_000) { Preferences(context).tvBoxLastWorkingSiteId.isNotBlank() }
                compose.onNodeWithTag("phone-config-close").performClick()
                // The real Back key belongs to settings only after the modal
                // window has detached and the Activity can receive input again.
                compose.waitUntil(5_000) {
                    compose.onAllNodesWithTag("phone-config-dialog", useUnmergedTree = true)
                        .fetchSemanticsNodes(atLeastOneRootRequired = false).isEmpty() &&
                        compose.runOnIdle { compose.activity.hasWindowFocus() }
                }
                compose.onNodeWithTag("settings-list").assertExists()
                inst.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
                compose.onNodeWithTag("browse-scroll").assertExists()
                compose.onNodeWithTag("nav-电影").performClick()
                val hero = hasTestTag("hero-title-${work.id}") and hasText(work.title)
                compose.waitUntil(15_000) {
                    compose.onAllNodes(hero, useUnmergedTree = true).fetchSemanticsNodes().size == 1
                }
                val entered = System.currentTimeMillis()
                compose.onNodeWithTag("details").performScrollTo().assertIsDisplayed().performClick()
                compose.onNodeWithTag("film-detail-list").assertIsDisplayed()
                compose.waitUntil(30_000) {
                    RuntimeDiagnostics.read(tail = true).filter {
                        it.optLong("wallMs") >= entered && it.optString("event") == "NODE_COMPLETED_FOUND" &&
                            (it.optJSONObject("fields")?.optInt("READY") ?: 0) > 0
                    }.map { it.optString("object") }.distinct().count() == 2
                }
                compose.onNodeWithTag("source-node-menu").performClick()
                compose.onNodeWithText("受控甲").assertIsDisplayed()
                compose.onNodeWithText("受控乙").assertIsDisplayed()
                compose.onNodeWithText("禁搜样本").assertDoesNotExist()
                assertTrue(Preferences(context).tvBoxRuntimeGrants(root).approves(root, jar))
            }
        } finally { file.delete() }
    }

}
