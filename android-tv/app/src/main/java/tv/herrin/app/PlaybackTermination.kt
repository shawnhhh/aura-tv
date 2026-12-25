package tv.herrin.app

import org.json.JSONObject

/** A terminal event belongs to a playback request, not the process or a later player. */
internal object PlaybackTermination {
    private val directCode = Regex(
        """^(PERSONAL_(?:SELECTION_EXPIRED|FILE_MISSING|CONNECTION_(?:CHANGED|MISSING|FAILED)|AUTH_FAILED|HTTP_FAILED|READ_FAILED)|SPIDER_PLAYBACK_QUEUE_TIMEOUT|PARSE_(?:WEB_REQUIRED|NO_MEDIA_URL|INVALID_JSON|INVALID_RESULT_URL|INVALID_RESULT|INVALID_URL|TIMEOUT|DNS|CONNECT|TLS|JAR_CLASS|JAR_ABI|HTTP|FAILED)|MEDIA_PROBE_(?:INVALID_URL|UNAUTHORIZED_LOCAL|HTTP_ERROR|LOGIN_OR_TEXT|INVALID_RANGE|EMPTY_BODY|INVALID_MANIFEST|TLS_ERROR|TLS_TIMEOUT|NETWORK_ERROR|PROBE_TIMEOUT|REJECTED)|SELECTED_PROXY_HEALTH_(?:READY|NOT_PROXY|INVALID_SESSION|INVALID_PORT|HTTP_403|HTTP_404|HTTP_5XX|HTTP_OTHER|CONNECT_REFUSED|TIMEOUT|IO_MAIN_THREAD|IO_CONNECT|IO_SOCKET|IO_POLICY|IO_TLS|IO_STREAM|IO_UNKNOWN|IO_FAILURE))\b"""
    )

    fun sourceCode(reason: String?, fallback: String): String {
        val message = reason.orEmpty()
        return directCode.find(message)?.value ?: when {
            "NATIVE_PROXY_ROUTE_REJECTED" in message -> "PROXY_ROUTE_REJECTED"
            "NATIVE_PROXY_NOT_RUNNING" in message -> "PROXY_NOT_RUNNING"
            "PROXY_TIMEOUT" in message -> "PROXY_TIMEOUT"
            "来源会话" in message || "已失效" in message || "Spider 会话" in message ||
                "Spider 站点尚未就绪" in message -> "SOURCE_SESSION_EXPIRED"
            "授权" in message -> "SOURCE_AUTHORIZATION_REQUIRED"
            "超时" in message -> "SOURCE_TIMEOUT"
            "连接或媒体目录已停用" in message -> "PERSONAL_SOURCE_DISABLED"
            "SMB 文件不可读" in message -> "PERSONAL_SMB_READ_FAILED"
            "未找到" in message || "没有可用选集" in message -> "RESOURCE_SELECTION_MISSING"
            else -> fallback
        }
    }

    // Only app-owned strings reach the existing notice. Never display raw
    // Spider text, query parameters or credentials.
    fun httpNotice(status: Int): String = when (status) {
        401, 403 -> "来源拒绝访问，请检查授权"
        404, 410 -> "此版本的媒体资源已不可用"
        429 -> "来源请求过于频繁，请稍后重试"
        in 500..599 -> "媒体服务暂时无响应，请稍后重试"
        else -> "来源未接受本次播放请求"
    }

    fun notice(code: String, reason: String?): String = when (code) {
        "PROXY_ROUTE_REJECTED" -> when {
            reason?.contains("INVALID_PROXY_PATH") == true -> "此来源的本机播放路径暂不支持"
            reason?.contains("INVALID_QUERY") == true -> "此来源的播放地址参数无效"
            reason?.contains("SESSION_EXPIRED") == true -> "播放会话已过期，请重新选择来源"
            else -> "此来源的代理地址未通过校验"
        }
        "MEDIA_PROBE_TLS_TIMEOUT" -> "远端安全连接超时，请稍后重试"
        "MEDIA_PROBE_TLS_ERROR" -> "无法与远端媒体建立安全连接"
        "MEDIA_PROBE_HTTP_ERROR" -> "远端媒体请求失败"
        "MEDIA_PROBE_LOGIN_OR_TEXT" -> "来源返回了登录页或非媒体内容"
        "MEDIA_PROBE_INVALID_RANGE" -> "远端不能按所需范围读取媒体"
        "MEDIA_PROBE_NETWORK_ERROR" -> "远端媒体连接失败"
        "PARSE_INVALID_RESULT" -> "此来源返回的播放列表格式无法识别"
        "PARSE_INVALID_URL" -> "此来源的播放地址格式暂不支持"
        "PARSE_NO_MEDIA_URL" -> "此来源未返回播放地址"
        "RESOURCE_SELECTION_MISSING" -> "未找到所选版本，请重新选择"
        "SOURCE_SESSION_EXPIRED" -> "播放会话已过期，请重新选择来源"
        "SOURCE_TIMEOUT", "PROXY_TIMEOUT", "PARSE_TIMEOUT", "MEDIA_PROBE_PROBE_TIMEOUT" -> "来源响应超时，请稍后重试"
        else -> "暂时无法播放"
    }

    fun record(session: String?, stage: String, code: String, cancelled: Boolean = false) {
        RuntimeDiagnostics.record("PLAYBACK", "PLAYBACK_TERMINAL", session = session,
            level = if (cancelled) "INFO" else "WARN",
            evidence = JSONObject().put("stage", stage).put("code", code).put("cancelled", cancelled))
    }
}
