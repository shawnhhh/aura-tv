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
    @Test fun pairedPlainHttpAcceptsCredentialsWithoutLeakingInStatusAndRemovesTmdbTest() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val prefs = Preferences(context)
        val previousToken = prefs.tmdbReadToken
        val previousNasUrl = prefs.nasWebDavUrl
        val previousNasCred = HerrinPersonalCredentialStore(context, "nas").load()
        val applied = java.util.concurrent.CopyOnWriteArrayList<String>()
        val server = LanConfigServer(context, "127.0.0.1") { applied.add(it) }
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
            val validToken = "eyJhbGciOiJIUzI1NiJ9.eyJhdWQiOiJ0ZXN0In0.signature1234567890"
            assertEquals(404, post("/tmdb/test", "{}", session).first)
            assertEquals(200, post("/tmdb", org.json.JSONObject().put("token", validToken).toString(), session).first)
            assertEquals(validToken, Preferences(context).tmdbReadToken)
            val statusJson = org.json.JSONObject(post("/status", "{}", session).second)
            assertTrue(statusJson.getBoolean("tokenConfigured"))
            assertFalse(statusJson.has("token"))
            assertEquals(200, post("/nas", org.json.JSONObject()
                .put("url", "https://nas.example/dav")
                .put("username", "user")
                .put("password", "secret-pass").toString(), session).first)
            assertEquals("user" to "secret-pass", HerrinPersonalCredentialStore(context, "nas").load())
            assertTrue(applied.contains("tmdb"))
            assertTrue(applied.contains("nas"))
        } finally {
            server.end()
            prefs.tmdbReadToken = previousToken
            prefs.nasWebDavUrl = previousNasUrl
            HerrinPersonalCredentialStore(context, "nas").save(previousNasCred.first, previousNasCred.second)
        }
    }
}
