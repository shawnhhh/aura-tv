package tv.herrin.app

import androidx.test.platform.app.InstrumentationRegistry
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.tls.HandshakeCertificates
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.security.MessageDigest
import java.util.UUID
import java.util.zip.ZipInputStream

class PhoneDiagnosticExportTest {
    @Test fun pairedHttpsDownloadsRealChecksummedZipWithRedactedExceptionsAndPersistedMedia() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val operation = UUID.randomUUID().toString()
        val server = LanConfigServer(context, "127.0.0.1") { fail("Export changed application settings") }
        val library = PersonalMediaIndex(context)
        val connection = UUID.randomUUID().toString()
        val folder = library.folder(connection, "影片", "auto")
        val path = "影片/恶搞之家/S10E09.mkv"
        library.record(library.folders(connection).single(), PersonalRemoteFile(path, false, 12, "controlled"), 1)
        try {
            server.start(5000, true)
            val trust = HandshakeCertificates.Builder().addTrustedCertificate(server.certificate.certificate).build()
            val client = OkHttpClient.Builder().sslSocketFactory(trust.sslSocketFactory(), trust.trustManager).build()
            fun request(route: String, session: String = "", data: JSONObject = JSONObject()) =
                client.newCall(Request.Builder().url(server.origin + route)
                    .header("Origin", server.origin).header("X-Herrin-Session", session)
                    .post(data.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
                    .build()).execute()
            client.newCall(Request.Builder().url(server.origin).build()).execute().use {
                assertTrue(it.body!!.string().contains("诊断中心"))
            }
            request("/diagnostics/export").use { assertEquals(403, it.code) }
            val pair = JSONObject().put("pairing", server.pairing.pairing)
            request("/pair", data = pair).use { assertTrue(JSONObject(it.body!!.string()).getBoolean("pending")) }
            server.pairing.confirm()
            val session = request("/pair", data = pair).use { JSONObject(it.body!!.string()).getString("session") }
            val sensitive = "fixture-signed-credentials"
            RuntimeDiagnostics.record("PLAYBACK", "FIXTURE_PREPARE", "ATTEMPT" to 1L, session = operation)
            RuntimeDiagnostics.record("PLAYBACK", "FIXTURE_FAILURE", level = "ERROR", session = operation,
                error = java.io.IOException("https://private.invalid/?token=$sensitive",
                    IllegalStateException("Cookie=$sensitive")))
            val filters = JSONObject().put("operation", operation).put("includeMedia", true)
            val deadline = android.os.SystemClock.elapsedRealtime() + 5000
            var visible = false
            while (!visible && android.os.SystemClock.elapsedRealtime() < deadline) {
                visible = request("/diagnostics/view", session, filters).use {
                    it.body!!.string().contains("FIXTURE_FAILURE")
                }
                if (!visible) Thread.sleep(25)
            }
            assertTrue("Expected diagnostic event was actually persisted", visible)
            val zip = request("/diagnostics/export", session, filters).use {
                assertEquals(200, it.code)
                assertEquals("application/zip", it.header("Content-Type"))
                assertTrue(it.header("Content-Disposition")!!.contains("HERRIN-diagnostics.zip"))
                it.body!!.bytes()
            }
            val files = mutableMapOf<String, ByteArray>()
            ZipInputStream(ByteArrayInputStream(zip)).use { input ->
                while (true) {
                    val entry = input.nextEntry ?: break
                    files[entry.name] = input.readBytes()
                    input.closeEntry()
                }
            }
            val manifest = JSONObject(files.getValue("manifest.json").decodeToString())
            assertEquals(BuildConfig.SOURCE_COMMIT, manifest.getJSONObject("device").getString("sourceCommit"))
            val counts = manifest.getJSONObject("moduleCounts")
            assertTrue(counts.getInt("PLAYBACK") >= 2)
            assertEquals(0, counts.getInt("GROUPING"))
            val unobserved = manifest.getJSONArray("unobservedModules")
            assertTrue((0 until unobserved.length()).any { unobserved.getString(it) == "GROUPING" })
            assertFalse((0 until unobserved.length()).any { unobserved.getString(it) == "PLAYBACK" })
            val entries = manifest.getJSONArray("files")
            repeat(entries.length()) { i ->
                val file = entries.getJSONObject(i)
                val bytes = files.getValue(file.getString("name"))
                assertEquals(file.getString("sha256"), MessageDigest.getInstance("SHA-256").digest(bytes)
                    .joinToString("") { "%02x".format(it) })
            }
            assertTrue(files.getValue("media_inventory.csv").decodeToString().contains(path))
            assertTrue(files.getValue("playback.jsonl").decodeToString().contains("FIXTURE_PREPARE"))
            val errors = files.getValue("exceptions.jsonl").decodeToString()
            assertTrue(errors.contains("IllegalStateException") && errors.contains("frames"))
            assertFalse(files.values.any { it.decodeToString().contains(sensitive) })
            request("/diagnostics/clear", session).use { assertEquals(403, it.code) }
            // Publish the actual HTTPS response from this controlled test session.
            val sample = request("/diagnostics/export", session, JSONObject().put("operation", operation)).use {
                assertEquals(200, it.code)
                it.body!!.bytes()
            }
            val encoded = android.util.Base64.encodeToString(sample, android.util.Base64.NO_WRAP)
            val inst = InstrumentationRegistry.getInstrumentation()
            for (command in listOf("mkdir -p /data/local/tmp/herrin-test-evidence",
                "printf %s '$encoded' | base64 -d > /data/local/tmp/herrin-test-evidence/herrin-diagnostic-sample.zip")) {
                inst.uiAutomation.executeShellCommand(command).use { fd ->
                    java.io.FileInputStream(fd.fileDescriptor).use { it.readBytes() }
                }
            }
        } finally {
            library.removeFolder(folder)
            library.close()
            server.end()
        }
    }
}
