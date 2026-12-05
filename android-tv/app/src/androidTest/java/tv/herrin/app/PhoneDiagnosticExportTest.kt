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
    @Test fun exportsRetainedLogsAtFourteenMiBAndNearThePerProcessLimit() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val dir = java.io.File(context.noBackupFilesDir, "runtime-diagnostics")
        assertTrue(dir.isDirectory || dir.mkdirs())
        val operation = UUID.randomUUID().toString()
        val exportId = UUID.randomUUID().toString()
        val fixtures = List(4) { java.io.File(dir, "export-test-$operation-$it.jsonl") }
        val fixture = fixtures.first()
        val row = JSONObject().put("wallMs", System.currentTimeMillis()).put("module", "PLAYBACK")
            .put("event", "VOLUME_TEST").put("session", operation)
            .put("evidence", JSONObject().put("payload", "视频轨道数据".repeat(245))).toString()
        try {
            fixture.bufferedWriter().use { out ->
                repeat(3200) { out.appendLine(row) }
            }
            assertTrue(fixture.length() >= 13_900_000L)
            fun exportAndCheck(count: Int, afterSnapshot: () -> Unit = {}) {
                val archive = DiagnosticExport.write(context, operation, false, exportId, afterSnapshot)
                try {
                    java.util.zip.ZipFile(archive).use { zip ->
                        val manifest = zip.getInputStream(zip.getEntry("manifest.json")).use {
                            JSONObject(it.bufferedReader().readText())
                        }
                        assertEquals(count, manifest.getJSONObject("moduleCounts").getInt("PLAYBACK"))
                        val playback = zip.getEntry("playback.jsonl")
                        val crc = java.util.zip.CRC32()
                        val bytes = java.util.zip.CheckedInputStream(zip.getInputStream(playback), crc).use {
                            val buffer = ByteArray(32 * 1024)
                            var total = 0L
                            while (true) {
                                val got = it.read(buffer)
                                if (got < 0) break
                                total += got
                            }
                            total
                        }
                        assertEquals(playback.size, bytes)
                        assertEquals(playback.crc, crc.value)
                        assertEquals(zip.size() - 1, manifest.getJSONArray("files").length())
                        assertNull(zip.getEntry("media_inventory.csv"))
                        assertNull(zip.getEntry("matching_results.csv"))
                    }
                } finally { archive.delete() }
            }
            exportAndCheck(3200) {
                fixture.appendText(row + "\n")
                assertTrue(RuntimeDiagnostics.recent("PLAYBACK", "", operation, 0, "").getJSONArray("events").length() > 0)
            }
            for (part in fixtures) part.bufferedWriter().use { out ->
                repeat(4500) { out.appendLine(row) }
            }
            assertTrue(fixtures.sumOf { it.length() } > 76_000_000L)
            exportAndCheck(18_000)
        } finally { fixtures.forEach { it.delete() } }
    }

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
            fun ready(data: JSONObject): String {
                val job = request("/diagnostics/export", session, data).use {
                    assertEquals(202, it.code)
                    JSONObject(it.body!!.string()).getString("job")
                }
                val args = JSONObject().put("job", job)
                val until = android.os.SystemClock.elapsedRealtime() + 30_000
                while (android.os.SystemClock.elapsedRealtime() < until) {
                    request("/diagnostics/view", session, filters).close()
                    val phase = request("/diagnostics/export/status", session, args).use {
                        assertEquals(200, it.code)
                        JSONObject(it.body!!.string()).getString("phase")
                    }
                    check(phase != "FAILED")
                    if (phase == "READY") return request("/diagnostics/export/ticket", session, args).use {
                        assertEquals(200, it.code)
                        JSONObject(it.body!!.string()).getString("download")
                    }
                    Thread.sleep(30)
                }
                error("Report generation did not reach READY")
            }
            fun get(route: String) = client.newCall(Request.Builder().url(server.origin + route).build()).execute()
            val ticket = ready(filters)
            val zip = get(ticket).use {
                assertEquals(200, it.code)
                assertEquals("application/zip", it.header("Content-Type"))
                assertTrue(it.header("Content-Disposition")!!.contains("HERRIN-diagnostics.zip"))
                val length = it.header("Content-Length")!!.toLong()
                it.body!!.bytes().also { bytes -> assertEquals(length, bytes.size.toLong()) }
            }
            get(ticket).use { assertEquals(410, it.code) }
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
            val exceptions = manifest.getJSONObject("exceptionCounts")
            assertEquals(counts.getInt("EXCEPTIONS"), exceptions.getInt("original"))
            assertTrue(exceptions.getInt("derived") >= 1)
            assertEquals(files.getValue("exceptions.jsonl").decodeToString().lineSequence().count { it.isNotBlank() },
                exceptions.getInt("total"))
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
            assertEquals("complete", manifest.getJSONObject("mediaInventory").getString("status"))
            assertTrue(manifest.getJSONObject("mediaInventory").getLong("rows") >= 1L)
            assertTrue(files.containsKey("remote_performance.json"))
            assertTrue(files.containsKey("node_search_coverage.jsonl"))
            assertTrue(files.getValue("media_inventory.csv").decodeToString().contains(path))
            assertTrue(files.getValue("playback.jsonl").decodeToString().contains("FIXTURE_PREPARE"))
            val errors = files.getValue("exceptions.jsonl").decodeToString()
            assertTrue(errors.contains("IllegalStateException") && errors.contains("frames"))
            assertFalse(files.values.any { it.decodeToString().contains(sensitive) })
            request("/diagnostics/clear", session).use { assertEquals(403, it.code) }
            // Publish the actual HTTPS response from this controlled test session.
            val sample = get(ready(JSONObject().put("operation", operation))).use {
                assertEquals(200, it.code)
                it.body!!.bytes()
            }
            ZipInputStream(ByteArrayInputStream(sample)).use { input ->
                val filenames = mutableSetOf<String>()
                while (true) {
                    val entry = input.nextEntry ?: break
                    filenames += entry.name
                    input.closeEntry()
                }
                assertFalse("Private inventory requires opt-in", "media_inventory.csv" in filenames)
                assertFalse("Private matching requires opt-in", "matching_results.csv" in filenames)
            }
            val revoked = ready(filters)
            request("/end", session).use { assertEquals(200, it.code) }
            assertTrue(runCatching { get(revoked).use { it.code != 200 } }.getOrDefault(true))
            val encoded = android.util.Base64.encodeToString(sample, android.util.Base64.NO_WRAP)
            // Emit only this controlled, non-private test sample. The CI extracts
            // it after instrumentation; the app may already have been uninstalled.
            val chunks = encoded.chunked(1_800)
            chunks.forEachIndexed { index, chunk ->
                android.util.Log.i("HerrinZipFixture", "ZIP_SAMPLE $index ${chunks.size} $chunk")
            }

        } finally {
            library.removeFolder(folder)
            library.close()
            server.end()
        }
    }
}
