package tv.herrin.app

import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.MediaType.Companion.toMediaType
import java.util.concurrent.TimeUnit

/** HTTP LAN startup/transport & credential boundary check; no live credentials. */
class LanConfigurationTest {
    @Test fun confirmedTrustedSessionCanSwitchModulesAndEnd() {
        val applied = java.util.concurrent.CopyOnWriteArrayList<String>()
        val server = LanConfigServer(InstrumentationRegistry.getInstrumentation().targetContext, "127.0.0.1") { applied.add(it) }
        try {
            server.start(5000, true)
            val client = OkHttpClient.Builder().build()
            fun post(path: String, json: String, session: String = ""): Pair<Int, String> {
                val request = Request.Builder().url(server.origin + path)
                    .header("Origin", server.origin).header("X-Herrin-Session", session)
                    // Browser fetch sends application/json without a charset.
                    // OkHttp's String.toRequestBody would silently add UTF-8
                    // and hide NanoHTTPD's old ASCII decoding defect.
                    .post(object : okhttp3.RequestBody() {
                        private val bytes = json.toByteArray(Charsets.UTF_8)
                        override fun contentType() = "application/json".toMediaType()
                        override fun contentLength() = bytes.size.toLong()
                        override fun writeTo(sink: okio.BufferedSink) { sink.write(bytes) }
                    }).build()
                return client.newCall(request).execute().use { it.code to it.body!!.string() }
            }
            assertEquals(403, post("/status", "{}").first)
            val body = org.json.JSONObject().put("pairing", server.pairing.pairing).toString()
            assertTrue(org.json.JSONObject(post("/pair", body).second).getBoolean("pending"))
            server.pairing.confirm()
            val session = org.json.JSONObject(post("/pair", body).second).getString("session")
            assertTrue(session.isNotBlank())
            assertEquals(403, post("/pair", body).first)
            val state = post("/status", "{}", session)
            assertEquals(200, state.first)
            assertEquals("WebDAV", org.json.JSONObject(state.second).getString("nasProtocol"))
            assertFalse(org.json.JSONObject(state.second).has("token"))
            val prefs = Preferences(InstrumentationRegistry.getInstrumentation().targetContext)
            val previous = prefs.tvBoxWarehouseUrl
            val trustedRoot=prefs.tvBoxTrustedSpiderRootUrl
            val trustedJar=prefs.tvBoxTrustedSpiderJarSpec
            try {
                assertEquals(200, post("/sources", org.json.JSONObject().put("url", "http://www.饭太硬.net/tv").toString(), session).first)
                assertEquals(previous, prefs.tvBoxWarehouseUrl)
                assertEquals(TvBoxUrl.normalize("http://www.饭太硬.net/tv", true), LanSourceImport(InstrumentationRegistry.getInstrumentation().targetContext).current()!!.url)
                val invalid = post("/sources", org.json.JSONObject()
                    .put("url", "ftp://example.invalid/file").toString(), session)
                assertEquals(400, invalid.first)
                assertEquals("SOURCE_URL_INVALID", org.json.JSONObject(invalid.second).getString("code"))
                assertEquals(previous, prefs.tvBoxWarehouseUrl)
                assertEquals(TvBoxUrl.normalize("http://www.饭太硬.net/tv", true), LanSourceImport(InstrumentationRegistry.getInstrumentation().targetContext).current()!!.url)
                assertEquals(listOf("sources"), applied.toList())
                assertEquals(prefs.tvBoxWarehouseUrl, Preferences(InstrumentationRegistry.getInstrumentation().targetContext).tvBoxWarehouseUrl)
                assertEquals(trustedRoot,prefs.tvBoxTrustedSpiderRootUrl)
                assertEquals(trustedJar,prefs.tvBoxTrustedSpiderJarSpec)
                assertFalse(TvBoxSpiderPolicy.mayRun(false,prefs.tvBoxWarehouseUrl,"new.jar",trustedRoot,trustedJar))
            } finally {
                prefs.tvBoxWarehouseUrl = previous
                InstrumentationRegistry.getInstrumentation().targetContext.getSharedPreferences("herrin",0)
                    .edit().remove("phone_source_import").commit()
            }
            assertEquals(200, post("/end", "{}", session).first)
            try { assertEquals(403, post("/status", "{}", session).first) }
            catch (_: java.io.IOException) { assertTrue(server.pairing.expired()) }
        } finally { server.end() }
    }
    @Test fun plainHttpRejectsPlaintextCredentialsAndUsesEmptyFingerprint() {
        val server = LanConfigServer(InstrumentationRegistry.getInstrumentation().targetContext, "127.0.0.1") { }
        try {
            server.start(5000, true)
            assertTrue(server.qr.startsWith("http://127.0.0.1:"))
            assertEquals("", server.fingerprint)
            val client = OkHttpClient.Builder().callTimeout(5, TimeUnit.SECONDS).build()
            val pairBody = org.json.JSONObject().put("pairing", server.pairing.pairing).toString()
            fun post(path: String, json: String, session: String = ""): Pair<Int, String> {
                val request = Request.Builder().url(server.origin + path)
                    .header("Origin", server.origin).header("X-Herrin-Session", session)
                    .post(json.toRequestBody("application/json".toMediaType())).build()
                return client.newCall(request).execute().use { it.code to it.body!!.string() }
            }
            assertTrue(org.json.JSONObject(post("/pair", pairBody).second).getBoolean("pending"))
            server.pairing.confirm()
            val session = org.json.JSONObject(post("/pair", pairBody).second).getString("session")
            val rejected = listOf(
                "/tmdb" to org.json.JSONObject().put("token", "secret-token").toString(),
                "/personal/save" to org.json.JSONObject().put("name", "NAS").put("address", "https://nas.example/dav").put("password", "secret").toString(),
                "/entries/save" to org.json.JSONObject().put("module", "nas").put("name", "NAS").put("url", "https://nas.example/dav").put("password", "secret").toString(),
                "/nas" to org.json.JSONObject().put("url", "https://nas.example/dav").put("username", "user").put("password", "secret").toString()
            )
            for ((path, payload) in rejected) {
                val (code, body) = post(path, payload, session)
                assertEquals("Plaintext credential on $path must be rejected", 403, code)
                assertEquals("CREDENTIAL_REQUIRES_TV_LOCAL_INPUT", org.json.JSONObject(body).getString("code"))
            }
        } finally { server.end() }
    }
}
