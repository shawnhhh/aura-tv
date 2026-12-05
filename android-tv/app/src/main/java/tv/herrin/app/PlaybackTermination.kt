package tv.herrin.app

import org.json.JSONObject

/** A terminal event belongs to a playback request, not the process or a later player. */
internal object PlaybackTermination {
    private val directCode = Regex(
        """^(PERSONAL_(?:SELECTION_EXPIRED|FILE_MISSING|CONNECTION_(?:CHANGED|MISSING|FAILED)|AUTH_FAILED|HTTP_FAILED|READ_FAILED)|SPIDER_PLAYBACK_QUEUE_TIMEOUT|PARSE_(?:WEB_REQUIRED|NO_MEDIA_URL|INVALID_JSON|INVALID_RESULT_URL|INVALID_RESULT|INVALID_URL|TIMEOUT|DNS|CONNECT|TLS|JAR_CLASS|JAR_ABI|HTTP|FAILED)|MEDIA_PROBE_(?:INVALID_URL|UNAUTHORIZED_LOCAL|HTTP_ERROR|LOGIN_OR_TEXT|INVALID_RANGE|EMPTY_BODY|INVALID_MANIFEST|NETWORK_ERROR|PROBE_TIMEOUT|REJECTED)|SELECTED_PROXY_HEALTH_(?:READY|NOT_PROXY|INVALID_SESSION|INVALID_PORT|HTTP_403|HTTP_404|HTTP_5XX|HTTP_OTHER|CONNECT_REFUSED|TIMEOUT|IO_MAIN_THREAD|IO_CONNECT|IO_SOCKET|IO_POLICY|IO_TLS|IO_STREAM|IO_UNKNOWN|IO_FAILURE))\b"""
    )

    fun sourceCode(reason: String?, fallback: String): String {
        val message = reason.orEmpty()
        return directCode.find(message)?.value ?: when {
            "NATIVE_PROXY_ROUTE_REJECTED" in message -> "PROXY_ROUTE_REJECTED"
            "NATIVE_PROXY_NOT_RUNNING" in message -> "PROXY_NOT_RUNNING"
            "PROXY_TIMEOUT" in message -> "PROXY_TIMEOUT"
            "来源会话" in message || "已失效" in message -> "SOURCE_SESSION_EXPIRED"
            "授权" in message -> "SOURCE_AUTHORIZATION_REQUIRED"
            "超时" in message -> "SOURCE_TIMEOUT"
            "连接或媒体目录已停用" in message -> "PERSONAL_SOURCE_DISABLED"
            "SMB 文件不可读" in message -> "PERSONAL_SMB_READ_FAILED"
            "未找到" in message || "没有可用选集" in message -> "RESOURCE_SELECTION_MISSING"
            else -> fallback
        }
    }

    fun record(session: String?, stage: String, code: String, cancelled: Boolean = false) {
        RuntimeDiagnostics.record("PLAYBACK", "PLAYBACK_TERMINAL", session = session,
            level = if (cancelled) "INFO" else "WARN",
            evidence = JSONObject().put("stage", stage).put("code", code).put("cancelled", cancelled))
    }
}
