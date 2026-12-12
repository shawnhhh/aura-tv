package tv.herrin.app

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

@androidx.annotation.OptIn(markerClass = [androidx.media3.common.util.UnstableApi::class])
internal object DiagnosticExport {
    private val sections = linkedMapOf(
        "STARTUP" to "startup.jsonl", "PERFORMANCE" to "performance.jsonl", "NAVIGATION" to "navigation.jsonl",
        "FOCUS" to "focus.jsonl", "DETAIL" to "detail_nodes.jsonl", "AUTHORIZATION" to "authorization.jsonl",
        "PLAYBACK" to "playback.jsonl", "PERSONAL" to "personal.jsonl", "SCRAPING" to "scraping.jsonl",
        "CLASSIFICATION" to "classification.jsonl", "GROUPING" to "grouping.jsonl", "SUBTITLES" to "subtitles.jsonl",
        "SETTINGS" to "settings.jsonl", "EXCEPTIONS" to "exceptions.jsonl"
    )

    fun device(context: Context): JSONObject {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val memory = ActivityManager.MemoryInfo().also(am::getMemoryInfo)
        return JSONObject().put("manufacturer", DiagnosticPrivacy.sample(Build.MANUFACTURER))
            .put("model", DiagnosticPrivacy.sample(Build.MODEL)).put("android", Build.VERSION.RELEASE)
            .put("sdk", Build.VERSION.SDK_INT).put("abis", JSONArray(Build.SUPPORTED_ABIS.toList()))
            .put("processors", Runtime.getRuntime().availableProcessors()).put("totalMemory", memory.totalMem)
            .put("availableMemory", memory.availMem).put("maxHeap", Runtime.getRuntime().maxMemory())
            .put("player", androidx.media3.common.MediaLibraryInfo.VERSION_SLASHY)
            .put("kernel", "Media3 / CatVod compatibility host")
            .put("version", BuildConfig.VERSION_NAME).put("versionCode", BuildConfig.VERSION_CODE)
            .put("sourceCommit", BuildConfig.SOURCE_COMMIT).put("buildType", BuildConfig.BUILD_TYPE)
            .put("debuggable", BuildConfig.DEBUG)
    }

    /** Called on the export worker. No media probe, scanner or provider API is invoked. */
    fun write(context: Context, session: String, includeMedia: Boolean, exportId: String,
              compressing: () -> Unit): File {
        fun active() {
            if (Thread.currentThread().isInterrupted) throw InterruptedException("Export retired")
        }
        val started = System.nanoTime()
        val cache = context.cacheDir
        // A process killed during compression cannot execute its finally block.
        val stale = System.currentTimeMillis() - 60 * 60_000L
        cache.listFiles().orEmpty().filter {
            it.lastModified() < stale &&
                (it.name.startsWith("herrin-report-") && it.extension == "work" ||
                    it.name.startsWith("herrin-diagnostics-") && it.extension == "zip")
        }.forEach { it.deleteRecursively() }
        val scratch = File.createTempFile("herrin-report-", ".work", cache)
        check(scratch.delete() && scratch.mkdir())
        var archive: File? = null
        try {
            val output = File.createTempFile("herrin-diagnostics-", ".zip", cache).also { archive = it }
            val counts = sections.keys.associateWith { 0 }.toMutableMap()
            var first = Long.MAX_VALUE
            var last = 0L
            var dropped = 0L
            var rotations = 0L
            var evictedBytes = 0L
            var unreadableRecords = 0L
            var derivedExceptions = 0
            val playbackCounts = sortedMapOf<String, Int>()
            val paths = sections.values.associateWith { File(scratch, it) }.toMutableMap()
            paths["runtime.log"] = File(scratch, "runtime.log")
            paths["node_search_coverage.jsonl"] = File(scratch, "node_search_coverage.jsonl")
            val writers = paths.mapValues { it.value.bufferedWriter() }
            try {
                RuntimeDiagnostics.withSnapshot { snapshot, events ->
                    RuntimeDiagnostics.record("SETTINGS", "ZIP_SNAPSHOT", "BYTES" to snapshot.bytes, session = exportId)
                    for (event in events) {
                        val isLoss = event.optString("event") == "DIAGNOSTIC_RETENTION"
                        if (isLoss) event.optJSONObject("fields")?.let {
                            dropped += it.optLong("QUEUE_DROPS")
                            rotations += it.optLong("ROTATIONS")
                            evictedBytes += it.optLong("DISCARDED_BYTES")
                        }
                        if (session.isNotEmpty() && event.optString("session") != session &&
                            event.optString("parentSession") != session) continue
                        val module = event.optString("module")
                        val file = sections[module] ?: continue
                        val time = event.optLong("wallMs")
                        first = minOf(first, time)
                        last = maxOf(last, time)
                        counts[module] = (counts[module] ?: 0) + 1
                        if (!includeMedia && module == "DETAIL") event.optJSONObject("evidence")?.remove("query")
                        if (!includeMedia && module == "SCRAPING") {
                            val evidence = event.optJSONObject("evidence")
                            for (key in listOf("original", "relativePath", "directoryTitle", "fileTitle",
                                    "expectedNames", "query", "directoryKey"))
                                evidence?.remove(key)
                            if (event.optString("event") == "NAME_PARSED") {
                                evidence?.remove("title")
                                evidence?.remove("aliases")
                            }
                        }
                        val line = event.toString()
                        writers.getValue("runtime.log").appendLine(line)
                        writers.getValue(file).appendLine(line)
                        val name = event.optString("event")
                        if (module == "PLAYBACK" && (name.startsWith("ROUTE_") || name.startsWith("ADDRESS_") ||
                            name in setOf("SELECTION_STARTED", "PLAYER_CONTENT_REJECTED", "FIRST_VIDEO_FRAME", "PLAYBACK_TERMINAL")))
                            playbackCounts[name] = (playbackCounts[name] ?: 0) + 1
                        if (module == "DETAIL" && (name.startsWith("PLAN_SITE_") || name.startsWith("NODE_") ||
                                name.startsWith("LOOKUP_"))) {
                            writers.getValue("node_search_coverage.jsonl").appendLine(line)
                        }
                        if (module != "EXCEPTIONS" && event.has("causeChain")) {
                            writers.getValue("exceptions.jsonl").appendLine(line)
                            derivedExceptions++
                        }
                    }
                    unreadableRecords = snapshot.unreadableRecords
                }
            } finally { writers.values.forEach { it.close() } }

            val device = device(context)
            val knownMissing = mutableListOf("system_before_application", "provider_owned_membership_and_credentials",
                "panel_photon_latency", "exception_message_text_removed_for_privacy")
            // An empty JSONL is not evidence that this module was exercised.
            // Report coverage explicitly, especially for single-session exports.
            val unobserved = counts.filterValues { it == 0 }.keys.toList()
            if (unobserved.isNotEmpty()) knownMissing += "modules_without_retained_events"
            if (unreadableRecords > 0) knownMissing += "malformed_retained_records"

            val mediaReport = JSONObject().put("status", "not_requested")
            if (includeMedia) {
                val inventory = File(scratch, "media_inventory.csv")
                val matches = File(scratch, "matching_results.csv")
                var rows = 0L
                try {
                    inventory(context, inventory, matches) { rows++ }
                    mediaReport.put("status", "complete").put("rows", rows)
                    RuntimeDiagnostics.record("SETTINGS", "ZIP_PRIVATE_INVENTORY", "ROWS" to rows, session = exportId)
                } catch (cancelled: InterruptedException) {
                    throw cancelled
                } catch (error: Exception) {
                    active()
                    val status = if (rows == 0L) "unavailable" else "partial"
                    mediaReport.put("status", status).put("writtenRows", rows)
                        .put("reason", error.javaClass.simpleName)
                    knownMissing += "private_media_inventory_$status"
                    RuntimeDiagnostics.record("SETTINGS", "ZIP_PRIVATE_INVENTORY_INCOMPLETE", "ROWS" to rows,
                        session = exportId, level = "WARN", error = error)
                }
                if (inventory.isFile) paths[inventory.name] = inventory
                if (matches.isFile) paths[matches.name] = matches
            } else knownMissing += "private_media_inventory_not_requested"
            paths["remote_performance.json"] = File(scratch, "remote_performance.json")
                .apply { writeText(RemoteInteractionDiagnostics.summary().toString(2)) }
            paths["device.json"] = File(scratch, "device.json").apply { writeText(device.toString(2)) }
            paths["summary.txt"] = File(scratch, "summary.txt").apply {
                writeText(buildString {
                    appendLine("HERRIN ${BuildConfig.VERSION_NAME} ${BuildConfig.SOURCE_COMMIT}")
                    appendLine("导出版本 ${BuildConfig.BUILD_TYPE}")
                    if (playbackCounts.isNotEmpty()) {
                        appendLine("播放事件计数，同一会话可含多个事件")
                        playbackCounts.forEach { (name, count) -> appendLine("$name $count") }
                    }
                    appendLine("记录范围：${if (session.isEmpty()) "全部保留日志" else "所选会话"}")
                    counts.forEach { (name, count) -> appendLine("$name $count") }
                    appendLine("异常文件：原始模块 ${counts.getValue("EXCEPTIONS")}，其他模块派生 $derivedExceptions")
                    appendLine("队列丢弃 $dropped，已记录轮转 $rotations，较早文件淘汰字节 $evictedBytes")
                    if (unobserved.isNotEmpty()) appendLine("本次未观测模块：" + unobserved.joinToString("、"))
                    if (includeMedia) appendLine("私人媒体清单 " + mediaReport.toString())
                    appendLine("仅导出应用已观测的数据。")
                })
            }

            compressing()
            val compressionStarted = System.nanoTime()
            ZipOutputStream(output.outputStream().buffered()).use { zip ->
                val fileList = JSONArray()
                for ((name, path) in paths) {
                    zip.putNextEntry(ZipEntry(name))
                    val digest = MessageDigest.getInstance("SHA-256")
                    path.inputStream().use { input ->
                        val buffer = ByteArray(32 * 1024)
                        while (true) {
                            active()
                            val read = input.read(buffer)
                            if (read == -1) break
                            digest.update(buffer, 0, read)
                            zip.write(buffer, 0, read)
                        }
                    }
                    zip.closeEntry()
                    fileList.put(JSONObject().put("name", name).put("bytes", path.length())
                        .put("sha256", digest.digest().joinToString("") { "%02x".format(it) }))
                }
                zip.putNextEntry(ZipEntry("manifest.json"))
                zip.write(JSONObject().put("formatVersion", 1).put("device", device)
                    .put("startedMs", first.takeUnless { it == Long.MAX_VALUE } ?: 0L)
                    .put("endedMs", last).put("exportedMs", System.currentTimeMillis())
                    .put("session", session.ifEmpty { null }).put("moduleCounts", JSONObject(counts))
                    .put("exceptionCounts", JSONObject().put("original", counts.getValue("EXCEPTIONS"))
                        .put("derived", derivedExceptions).put("total", counts.getValue("EXCEPTIONS") + derivedExceptions))
                    .put("unobservedModules", JSONArray(unobserved))
                    .put("knownMissing", JSONArray(knownMissing)).put("reportedDrops", dropped)
                    .put("reportedRotations", rotations).put("reportedEvictedBytes", evictedBytes)
                    .put("coverage", "retained_event_snapshot").put("unreadableRetainedRecords", unreadableRecords)
                    .put("mediaInventory", mediaReport).put("files", fileList).toString(2).toByteArray())
                zip.closeEntry()
            }
            RuntimeDiagnostics.record("SETTINGS", "ZIP_COMPRESSED", "EVENTS" to counts.values.sum().toLong(),
                "BYTES" to output.length(), "MS" to (System.nanoTime() - compressionStarted) / 1_000_000,
                "TOTAL_MS" to (System.nanoTime() - started) / 1_000_000, session = exportId)
            return output
        } catch (failure: Exception) {
            archive?.delete()
            throw failure
        } finally { scratch.deleteRecursively() }
    }

    private fun inventory(context: Context, files: File, matches: File, onRow: () -> Unit) = files.bufferedWriter().use { inventory ->
        matches.bufferedWriter().use { match ->
            inventory.appendLine("file,connection,connection_name,folder,relative_path,name,extension,bytes")
            match.appendLine("file,tmdb,type,title,year,season,episode,confidence,manual,poster,synopsis,work,algorithm,result")
            val connections = PersonalConnections(context).list().associate { it.id to it.name }
            // API 28 SQLiteOpenHelper exposes close() but does not implement AutoCloseable.
            val index = PersonalMediaIndex(context)
            try {
                var after = ""
                while (true) {
                    if (Thread.currentThread().isInterrupted) throw InterruptedException("Export retired")
                    val page = index.mediaAfter(after)
                    if (page.isEmpty()) break
                    for (row in page) {
                        val id = DiagnosticPrivacy.identity(row.getString("id"))
                        val connection = row.getString("connection")
                        val folder = DiagnosticPrivacy.identity(row.getString("folder"))
                        inventory.appendLine(csv(id, DiagnosticPrivacy.identity(connection), connections[connection].orEmpty(),
                            folder, row.getString("path"), row.getString("name"), row.optString("extension"), row.optString("size")))
                        match.appendLine(csv(id, row.optString("tmdb"), row.optString("type"), row.optString("title"),
                            row.optString("year"), row.optString("season"), row.optString("episode"), row.optString("confidence"),
                            row.optString("manual"), row.optString("poster").isNotBlank().toString(),
                            row.optString("synopsis").isNotBlank().toString(),
                            row.optString("work_key").takeIf(String::isNotBlank)?.let(DiagnosticPrivacy::identity).orEmpty(),
                            row.optString("identity_revision"), row.optString("scrape_code")))
                        onRow()
                    }
                    after = page.last().getString("id")
                }
            } finally {
                index.close()
            }
        }
    }

    private fun csv(vararg values: String) = values.joinToString(",") {
        val clean = DiagnosticPrivacy.sample(it)
        val value = if (clean.firstOrNull() in listOf('=', '+', '-', '@')) "'$clean" else clean
        "\"${value.replace("\"", "\"\"")}\""
    }
}
