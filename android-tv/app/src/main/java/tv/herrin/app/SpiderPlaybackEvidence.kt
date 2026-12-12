package tv.herrin.app

import org.json.JSONArray
import org.json.JSONObject

/** Fixed structural codes only. Never serializes plugin keys, values or exception messages. */
internal object SpiderPlaybackEvidence {
    private val events = ArrayDeque<Triple<String, String, String>>()
    private enum class Phase { PREPARE, CONTENT, RESOLVE }
    @Volatile private var phase = Phase.PREPARE
    @Synchronized fun clear() { events.clear(); phase = Phase.PREPARE }
    fun enteringContent() { phase = Phase.CONTENT }
    fun workerFailure(error: Throwable) {
        // Bound cause traversal even for plugin-defined wrappers. Emit no messages or class names.
        val cause = generateSequence(error) { it.cause }.take(6).last()
        add("SPIDER", "WORKER_" + phase.name + "_" + causeCode(cause))
    }
    @Synchronized private fun add(stage: String, code: String, detail: String = "") {
        if (events.size == 20) events.removeFirst()
        events.addLast(Triple(stage, code, detail))
    }
    fun structure(raw: String) {
        phase = Phase.RESOLVE
        val root = runCatching { JSONObject(raw) }.getOrNull()
        if (root == null) { add("SPIDER", "RESPONSE_INVALID_JSON"); return }
        // Only fixed field names/types and bounded numeric statuses, never source messages.
        for (key in listOf("code", "status")) {
            val value = root.opt(key)
            if (value is Number) add("SPIDER", "RESPONSE_" + key.uppercase(), "VALUE=" + value.toInt().coerceIn(0, 99999))
        }
        for (key in listOf("error", "message", "msg", "data")) {
            if (root.has(key)) add("SPIDER", "RESPONSE_HAS_" + key.uppercase())
        }
        add("SPIDER", when {
            root.optString("playUrl").startsWith("json:") -> "PARSER_JSON"
            root.optString("playUrl").startsWith("parse:") -> "PARSER_NAMED"
            root.optInt("jx", 0) == 1 -> "PARSER_CATALOG"
            root.optInt("parse", 0) == 1 || root.optString("playUrl").isNotEmpty() -> "PARSER_WEB"
            else -> "PARSER_DIRECT"
        })
        val kind = when (root.opt("url")) {
            is String -> "STRING"; is JSONArray -> "ARRAY"; is JSONObject -> "OBJECT"; else -> "MISSING"
        }
        add("SPIDER", "RESPONSE_URL_$kind")
        for (key in listOf("parse", "jx")) {
            val value = root.optInt(key, 0)
            add("SPIDER", "RESPONSE_" + key.uppercase(), "VALUE=" + value.coerceIn(0, 9))
        }
        add("SPIDER", when(root.opt("header")) {
            is String -> "HEADER_STRING"; is JSONObject -> "HEADER_OBJECT"; else -> "HEADER_FALLBACK"
        })
    }
    fun rejection(code: String) = add("SPIDER", "ROUTE_$code")
    fun routeShape(shape: String) = add("SPIDER", "ADDRESS_$shape")
    fun parser(type: Int) = add("SPIDER", "PARSER_SELECTED", "TYPE=" + type.coerceIn(0, 9))
    fun quality(choices: Int, declaredHeight: Int?) =
        add("SPIDER", "MEDIA_VARIANTS_SELECTED", "COUNT=$choices CLAIMED_HEIGHT=${declaredHeight ?: 0}")
    fun failure(error: Throwable) = add("SPIDER", "PARSER_CAUSE_" + causeCode(error))
    private fun causeCode(error: Throwable) = when(error) {
        is java.net.SocketTimeoutException, is java.util.concurrent.TimeoutException -> "TIMEOUT"
        is java.net.UnknownHostException -> "DNS"
        is javax.net.ssl.SSLException -> "TLS"
        is java.net.ConnectException -> "CONNECT"
        is ClassNotFoundException -> "CLASS"
        is NoSuchMethodException, is NoSuchMethodError -> "ABI"
        is UnsatisfiedLinkError -> "JNI"
        is LinkageError -> "LINKAGE"
        is SecurityException -> "SECURITY"
        is org.json.JSONException -> "JSON"
        is java.io.IOException -> "IO"
        else -> "OTHER"
    }
    @Synchronized fun snapshot() = JSONArray().apply {
        events.forEach { (stage, code, detail) -> put(JSONArray(listOf(stage, code, detail))) }
    }
    fun replay(array: JSONArray?) {
        if (array == null) return
        for (i in 0 until minOf(array.length(), 20)) {
            val row = array.optJSONArray(i) ?: continue
            HerrinPlaybackDiagnosticJournal.record(row.optString(0), row.optString(1), row.optString(2))
        }
    }
}
