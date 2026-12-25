package tv.herrin.app

import android.content.Context
import android.os.SystemClock
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.RandomAccessFile
import java.util.UUID
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** Numeric fields and fixed codes are the only general-purpose event payloads. */
internal object DiagnosticPrivacy {
    private val code = Regex("[A-Z][A-Z0-9_]{1,63}")
    private val member = Regex("[A-Za-z0-9_.$<>-]{1,180}")
    private val signed = Regex("(?i)://|[?&]|%3[adf]|%26|(?:bearer|cookie|token|password|authorization|signature|api.?key|session.?id|access.?key)\\s*[:=]|[A-Za-z0-9_-]{32,}|(?:^|[^A-Za-z])[A-Za-z0-9_-]{12,}\\.[A-Za-z0-9_-]{12,}\\.")
    fun code(value: String): String = value.takeIf(code::matches) ?: "UNCLASSIFIED"
    fun identity(value: String): String = SourceHealthIndex.digest(value).take(24)
    fun sample(value: String): String = if (signed.containsMatchIn(value)) "[已隐去]"
        else value.replace(Regex("[\\p{Cc}\\p{Cf}]"), " ").take(2048)
    fun throwable(error: Throwable): JSONArray {
        val result = JSONArray()
        val seen = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<Throwable, Boolean>())
        var cause: Throwable? = error
        while (cause != null && seen.add(cause) && result.length() < 12) {
            val frames = cause.stackTrace.take(120).map { frame ->
                val name = frame.className.takeIf(member::matches) ?: "unknown"
                val method = frame.methodName.takeIf(member::matches) ?: "unknown"
                "$name.$method:${frame.lineNumber.coerceAtLeast(0)}"
            }
            result.put(JSONObject().put("type", cause.javaClass.name.takeIf(member::matches) ?: "unknown")
                .put("frames", JSONArray(frames)).put("framesOmitted", (cause.stackTrace.size - frames.size).coerceAtLeast(0)))
            cause = cause.cause
        }
        return result
    }
}

internal object RuntimeDiagnostics {
    private const val FILE_LIMIT = 20L * 1024 * 1024
    private const val PAGE_BYTES = 192 * 1024
    private data class Record(val time: Long, val json: String, val critical: Boolean)
    private val queue = ArrayBlockingQueue<Record>(768)
    private val rejected = AtomicLong()
    private val sequence = AtomicLong()
    private val processSession = UUID.randomUUID().toString()
    private val mutex = ReentrantLock()
    private val modules = setOf("STARTUP", "PERFORMANCE", "NAVIGATION", "FOCUS", "DETAIL", "AUTHORIZATION",
        "PLAYBACK", "PERSONAL", "SCRAPING", "CLASSIFICATION", "GROUPING", "SUBTITLES", "SETTINGS", "EXCEPTIONS")

    @Volatile private var root: File? = null
    @Volatile private var lane: String = "main"
    @Volatile private var recording = false
    private val started = System.currentTimeMillis()
    private val uuid = Regex("[a-f0-9-]{36}")

    @Synchronized fun start(context: Context, worker: Boolean) {
        if (recording) return
        lane = if (worker) "spider" else "main"
        recording = true
        Thread({
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
            root = File(context.noBackupFilesDir, "runtime-diagnostics")
            while (!Thread.currentThread().isInterrupted) {
                val first = try { queue.take() } catch (_: InterruptedException) { break }
                val batch = mutableListOf(first)
                queue.drainTo(batch, 63)
                try { write(batch) } catch (_: Exception) { rejected.addAndGet(batch.size.toLong()) }
            }
        }, "herrin-diagnostics").apply { isDaemon = true; start() }
    }

    fun record(module: String, event: String, vararg values: Pair<String, Long>,
               level: String = "INFO", session: String? = PlaybackDiagnosticSession.id(),
               parent: String? = null, identity: String? = null, error: Throwable? = null,
               evidence: JSONObject? = null) {
        if (!recording || module !in modules) return
        // Reject free-form diagnostic text at the entry point. A few private
        // metadata call sites construct bounded evidence with DiagnosticPrivacy.sample.
        if (error == null && level != "ERROR" && queue.remainingCapacity() == 0) {
            rejected.incrementAndGet()
            return
        }
        val now = System.currentTimeMillis()
        val number = sequence.incrementAndGet()
        val thread = Thread.currentThread().name
        val fields = JSONObject()
        values.take(24).forEach { (name, value) -> fields.put(DiagnosticPrivacy.code(name), value) }
        val row = JSONObject().put("id", "$processSession:$number").put("wallMs", now)
            .put("elapsedMs", SystemClock.elapsedRealtime()).put("pid", android.os.Process.myPid())
            .put("component", lane).put("thread", if (thread == "main") "main" else DiagnosticPrivacy.identity(thread))
            .put("threadId", Thread.currentThread().id).put("module", module)
            .put("event", DiagnosticPrivacy.code(event)).put("level", DiagnosticPrivacy.code(level))
            .put("session", session?.takeIf(uuid::matches) ?: processSession)
            .put("parentSession", parent?.takeIf(uuid::matches)).put("fields", fields)
        identity?.let { row.put("object", DiagnosticPrivacy.identity(it)) }
        if (error != null) row.put("causeChain", DiagnosticPrivacy.throwable(error))
        if (evidence != null && evidence.length() <= 40 && evidence.toString().length <= 12_000)
            row.put("evidence", evidence)
        val record = Record(now, row.toString(), error != null || level == "ERROR")
        if (!queue.offer(record)) {
            if (record.critical) {
                queue.firstOrNull { !it.critical }?.let { if (queue.remove(it)) queue.offer(record) }
            }
            rejected.incrementAndGet()
        }
    }

    private val groupingLock = Any()
    private val projectedWorks = object : LinkedHashMap<String, Int>(128, .75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Int>?) = size > 4096
    }
    private var groupingWindowStart = 0L
    private var groupingUnchanged = 0L

    fun workProjected(identity: String, signature: Int, parts: Int, episodes: Int, versions: Int,
                      category: String, conflicting: Boolean) {
        if (!recording) return
        val now = SystemClock.elapsedRealtime()
        var first = 0L
        var count = 0L
        val changed = synchronized(groupingLock) {
            if (groupingWindowStart == 0L) groupingWindowStart = now
            val state = 31 * (31 * signature + parts) + conflicting.hashCode()
            val emit = projectedWorks.put(identity, state) != state
            if (!emit) groupingUnchanged++
            if (groupingUnchanged > 0 && now - groupingWindowStart >= 60_000L) {
                first = groupingWindowStart
                count = groupingUnchanged
                groupingUnchanged = 0L
                groupingWindowStart = now
            }
            emit
        }
        if (count > 0) record("GROUPING", "UNCHANGED_PROJECTIONS", "COUNT" to count,
            "FIRST_UPTIME_MS" to first, "LAST_UPTIME_MS" to now)
        if (changed) record("GROUPING", "PERSONAL_WORK_PROJECTED",
            "PARTS" to parts.toLong(), "EPISODES" to episodes.toLong(), "VERSIONS" to versions.toLong(),
            identity = identity, evidence = JSONObject().put("matched", identity.startsWith("tmdb-"))
                .put("category", DiagnosticPrivacy.sample(category)).put("conflictingLocalIdentities", conflicting))
    }

    private inline fun <T> locked(block: (File) -> T): T = mutex.withLock {
        val dir = checkNotNull(root)
        dir.mkdirs()
        RandomAccessFile(File(dir, "write.lock"), "rw").use { handle ->
            handle.channel.lock().use { block(dir) }
        }
    }

    private fun write(batch: List<Record>) = locked { dir ->
        val clearAt = File(dir, "cleared").lastModified()
        val current = File(dir, "$lane-current.jsonl")
        val rows = batch.filter { it.time > clearAt }
        if (rows.isEmpty()) return@locked
        var rotated = 0L
        var discardedBytes = 0L
        val payload = rows.sumOf { it.json.toByteArray(Charsets.UTF_8).size.toLong() + 1 }
        if (current.length() + payload > FILE_LIMIT) {
            val previous = File(dir, "$lane-previous.jsonl")
            discardedBytes = previous.length()
            previous.delete()
            check(current.renameTo(previous))
            rotated = 1
        }
        current.appendText(buildString {
            val drops = rejected.getAndSet(0)
            if (rotated > 0 || drops > 0) append(JSONObject().put("id", "$processSession:loss:${sequence.incrementAndGet()}")
                .put("wallMs", System.currentTimeMillis()).put("elapsedMs", SystemClock.elapsedRealtime())
                .put("pid", android.os.Process.myPid()).put("module", "PERFORMANCE").put("component", lane)
                .put("event", "DIAGNOSTIC_RETENTION").put("level", "WARN").put("session", processSession)
                .put("fields", JSONObject().put("ROTATIONS", rotated).put("DISCARDED_BYTES", discardedBytes).put("QUEUE_DROPS", drops)))
                .append('\n')
            rows.forEach { append(it.json).append('\n') }
        })
        Unit
    }

    fun clear() = locked { dir ->
        synchronized(groupingLock) {
            projectedWorks.clear()
            groupingWindowStart = 0L
            groupingUnchanged = 0L
        }
        File(dir, "cleared").writeText("")
        check(File(dir, "cleared").setLastModified(System.currentTimeMillis()))
        dir.listFiles().orEmpty().filter { it.extension == "jsonl" }.forEach { check(it.delete()) }
    }

    /** Read a bounded tail for interactive refresh. Full retention is exported separately. */
    fun recent(module: String, level: String, session: String, earliest: Long, query: String): JSONObject {
        val items = read(tail = true).filter {
            (module.isBlank() || it.optString("module") == module) &&
                (level.isBlank() || it.optString("level") == level) &&
                (session.isBlank() || it.optString("session") == session || it.optString("parentSession") == session) &&
                it.optLong("wallMs") >= earliest && (query.isBlank() || it.toString().contains(query, ignoreCase = true))
        }.sortedByDescending { it.optLong("wallMs") }.take(200)
        return JSONObject().put("events", JSONArray(items.toList())).put("startedMs", started)
            .put("nowMs", System.currentTimeMillis()).put("retainedBytes", retainedFiles().sumOf { it.length() })
            .put("queueDepth", queue.size).put("queueDropsPending", rejected.get()).put("tailLimited", true)
            .put("sha", BuildConfig.SOURCE_COMMIT).put("version", BuildConfig.VERSION_NAME)
    }

    private fun retainedFiles() = root?.listFiles().orEmpty().filter { it.extension == "jsonl" }.sortedBy(File::lastModified)
    internal class SnapshotInfo(val bytes: Long) {
        var unreadableRecords = 0L
            internal set
    }

    /** Pin the current inodes and byte boundaries under the same lock used by writers/rotation. */
    internal fun <T> withSnapshot(block: (SnapshotInfo, Sequence<JSONObject>) -> T): T {
        if (root == null) return block(SnapshotInfo(0L), emptySequence())
        val handles = mutableListOf<Pair<java.io.FileInputStream, Long>>()
        try {
            val clearAt = locked { dir ->
                retainedFiles().forEach { path ->
                    val stream = path.inputStream()
                    handles += stream to stream.channel.size()
                }
                File(dir, "cleared").lastModified()
            }
            val info = SnapshotInfo(handles.sumOf { it.second })
            val events = sequence {
                for ((stream, length) in handles) {
                    val bounded = object : java.io.FilterInputStream(stream) {
                        private var remaining = length
                        override fun read(): Int {
                            if (remaining == 0L) return -1
                            return super.read().also { if (it >= 0) remaining-- }
                        }
                        override fun read(bytes: ByteArray, offset: Int, count: Int): Int {
                            if (count == 0) return 0
                            if (remaining == 0L) return -1
                            return super.read(bytes, offset, minOf(remaining, count.toLong()).toInt())
                                .also { if (it > 0) remaining -= it }
                        }
                    }
                    val reader = bounded.bufferedReader()
                    while (true) {
                        if (Thread.currentThread().isInterrupted) throw InterruptedException("Export retired")
                        val line = reader.readLine() ?: break
                        val entry = try { JSONObject(line) } catch (_: org.json.JSONException) {
                            info.unreadableRecords++
                            continue
                        }
                        if (entry.optLong("wallMs") > clearAt) yield(entry)
                    }
                }
            }
            return block(info, events)
        } finally {
            handles.forEach { (stream, _) -> runCatching { stream.close() } }
        }
    }

    fun read(tail: Boolean = false): Sequence<JSONObject> = sequence {
        val clearAt = root?.let { File(it, "cleared").lastModified() } ?: return@sequence
        for (path in retainedFiles()) {
            try {
                RandomAccessFile(path, "r").use { file ->
                    val length = file.length()
                    if (tail && length > PAGE_BYTES) {
                        file.seek(length - PAGE_BYTES)
                        file.readLine()
                    }
                    while (file.filePointer < length) {
                        val bytes = file.readLine() ?: break
                        val entry = runCatching {
                            JSONObject(String(bytes.toByteArray(Charsets.ISO_8859_1), Charsets.UTF_8))
                        }.getOrNull() ?: continue
                        if (entry.optLong("wallMs") > clearAt) yield(entry)
                    }
                }
            } catch (_: java.io.FileNotFoundException) { /* Concurrent rotation. */ }
        }
    }
}
