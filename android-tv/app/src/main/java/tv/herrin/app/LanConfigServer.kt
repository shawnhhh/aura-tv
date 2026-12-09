package tv.herrin.app

import android.content.Context
import android.os.Looper
import fi.iki.elonen.NanoHTTPD
import org.json.JSONObject
import java.net.InetAddress
import java.net.URI

/** Short-lived, LAN-only plain HTTP configuration (H-086); never transmits plaintext
 * passwords or TMDB tokens over HTTP and never grants Spider execution implicitly. */
internal class LanConfigServer(
    private val context: Context, val host: String,
    private val applied: (String) -> Unit
) : NanoHTTPD(host, 0) {
    val pairing = ConfigPairingSession()
    private val exports = DiagnosticExportJob(
        generate = { id, operation, includeMedia, compressing ->
            DiagnosticExport.write(context, operation, includeMedia, id, compressing)
        },
        event = { code, id, value, failure ->
            RuntimeDiagnostics.record("SETTINGS", code, "VALUE" to value, session = id,
                error = failure, level = if (failure != null) "WARN" else "INFO")
        }
    )
    private var clearConfirmation: Pair<String, Long>? = null
    private val closed = java.util.concurrent.atomic.AtomicBoolean(false)
    internal fun hasPairedPhone(): Boolean = !closed.get() && pairing.paired()
    internal fun keepsApprovedPhone(): Boolean = !closed.get() && pairing.wasApproved() && !expired()
    internal fun confirmPairing() {
        pairing.confirm()
        RuntimeDiagnostics.record("SETTINGS", "PHONE_PAIR_CONFIRMED")
    }
    private val endingResponse = java.util.concurrent.atomic.AtomicBoolean(false)
    private val reaper by lazy { java.util.Timer("lan-config-expiry", true) }
    private val rateWindows = java.util.concurrent.ConcurrentHashMap<String, ArrayDeque<Long>>()
    val fingerprint: String = ""
    val origin: String get() = "http://$host:$listeningPort"
    val qr: String get() = "$origin/#${pairing.pairing}"
    init {
        require(isPrivateOrLoopback(host)) { "Public bind rejected" }
        reaper.scheduleAtFixedRate(object : java.util.TimerTask() {
            override fun run() { val activeExport = exports.keepsSession()
                if (pairing.expired() && !activeExport && !endingResponse.get()) end("PHONE_SESSION_EXPIRED") }
        }, 250L, 250L)
    }

    private fun isPrivateOrLoopback(rawIp: String?): Boolean {
        val cleaned = rawIp?.trim()?.substringBefore('%').orEmpty()
        if (cleaned.isEmpty()) return false
        return runCatching {
            val address = InetAddress.getByName(cleaned)
            val bytes = address.address
            val uniqueLocalIpv6 = bytes.size == 16 && (bytes[0].toInt() and 0xFE) == 0xFC
            !address.isAnyLocalAddress &&
                (address.isLoopbackAddress || address.isSiteLocalAddress || address.isLinkLocalAddress || uniqueLocalIpv6)
        }.getOrDefault(false)
    }

    private fun allowRateLimit(clientIp: String, bucket: String, maxPerMinute: Int): Boolean {
        val now = android.os.SystemClock.elapsedRealtime()
        val key = "$bucket|$clientIp"
        val deque = rateWindows.computeIfAbsent(key) { ArrayDeque() }
        synchronized(deque) {
            while (deque.isNotEmpty() && now - deque.first() > 60_000L) deque.removeFirst()
            if (deque.size >= maxPerMinute) return false
            deque.addLast(now)
            return true
        }
    }
    private fun Response.secureHeaders() = apply {
        addHeader("Cache-Control", "no-store")
        addHeader("X-Content-Type-Options", "nosniff")
        addHeader("Referrer-Policy", "no-referrer")
        addHeader("Content-Security-Policy", "default-src 'none'; script-src 'self'; style-src 'self'; connect-src 'self'; base-uri 'none'; frame-ancestors 'none'")
    }

    @Synchronized private fun prepareClear(): String = java.util.UUID.randomUUID().toString().also {
        clearConfirmation = it to (android.os.SystemClock.elapsedRealtime() + 30_000)
    }

    @Synchronized private fun confirmClear(value: String): Boolean {
        val pending = clearConfirmation
        clearConfirmation = null
        return pending != null && pending.first == value && pending.second >= android.os.SystemClock.elapsedRealtime()
    }

    private fun download(ticket: String): Response {
        val transfer = exports.redeem(ticket)
        if (transfer == null) {
            RuntimeDiagnostics.record("SETTINGS", "ZIP_HTTP", "STATUS" to 410L)
            return newFixedLengthResponse(Response.Status.GONE, "text/plain; charset=utf-8",
                "下载凭证已失效。请返回诊断中心重新获取下载链接。").secureHeaders()
        }
        var remaining = transfer.bytes
        var failure: java.io.IOException? = null
        val input = object : java.io.FilterInputStream(transfer.stream) {
            override fun read(buffer: ByteArray, offset: Int, length: Int): Int = try {
                super.read(buffer, offset, length).also { if (it > 0) remaining -= it }
            } catch (error: java.io.IOException) {
                failure = error
                throw error
            }
        }
        return object : Response(Response.Status.OK, "application/zip", input, transfer.bytes) {
            override fun send(outputStream: java.io.OutputStream) {
                val checked = object : java.io.OutputStream() {
                    override fun write(value: Int) = monitor { outputStream.write(value) }
                    override fun write(bytes: ByteArray, offset: Int, count: Int) =
                        monitor { outputStream.write(bytes, offset, count) }
                    override fun flush() = monitor { outputStream.flush() }

                    private inline fun monitor(write: () -> Unit) {
                        try { write() } catch (error: java.io.IOException) {
                            failure = error
                            throw error
                        }
                    }
                }
                RuntimeDiagnostics.record("SETTINGS", "ZIP_HTTP", "STATUS" to 200L, "BYTES" to transfer.bytes,
                    session = transfer.id)
                // NanoHTTPD catches socket IOExceptions internally. Observe
                // them at the stream, and require an entire body before cleanup.
                try { super.send(checked) } finally {
                    exports.finish(transfer, remaining == 0L && failure == null, transfer.bytes - remaining, failure)
                }
            }
        }.secureHeaders().apply {
            setGzipEncoding(false)
            addHeader("Content-Disposition", "attachment; filename=\"HERRIN-diagnostics.zip\"")
            addHeader("Accept-Ranges", "none")
        }
    }

    internal fun expired(): Boolean = pairing.expired() && !exports.keepsSession()

    override fun serve(session: IHTTPSession): Response {
        fun response(code: Response.IStatus, body: String, type: String = "application/json; charset=utf-8",
                     closeAfterSend: Boolean = false): Response {
            val bytes = body.toByteArray(Charsets.UTF_8)
            val result = if (closeAfterSend) object : Response(code, type,
                java.io.ByteArrayInputStream(bytes), bytes.size.toLong()) {
                override fun send(outputStream: java.io.OutputStream) {
                    // NanoHTTPD 2.3.1 finishes gzip/chunks and flushes inside send.
                    // Revoke immediately, but never let the reaper truncate /end.
                    try { super.send(outputStream) } finally { this@LanConfigServer.end() }
                }
            } else newFixedLengthResponse(code, type, body)
            if (code.requestStatus >= 400) result.addHeader("Connection", "close")
            return result.secureHeaders()
        }
        if (closed.get() || session.headers["host"] != "$host:$listeningPort")
            return response(Response.Status.FORBIDDEN, "{}")
        if (!isPrivateOrLoopback(session.remoteIpAddress))
            return response(Response.Status.FORBIDDEN, """{"code":"LAN_ONLY"}""")
        val clientIp = session.remoteIpAddress.orEmpty()
        val route = session.uri
        if (session.method == Method.GET && route == "/diagnostics/download") {
            if (endingResponse.get()) return response(Response.Status.FORBIDDEN, "{}")
            return download(session.parameters["ticket"]?.singleOrNull().orEmpty())
        }
        val ongoingExport = route == "/diagnostics/export/status" || route == "/diagnostics/export/ticket"
        val sessionKey = session.headers["x-herrin-session"].orEmpty()
        val exportOwner = (ongoingExport || route == "/end") && exports.keepsSession() && pairing.ownsExport(sessionKey)
        if (pairing.expired() && !exportOwner) {
            if (route.startsWith("/diagnostics/export"))
                RuntimeDiagnostics.record("SETTINGS", "ZIP_AUTH_DENIED", "STATUS" to 403L)
            return response(Response.Status.FORBIDDEN, "{}")
        }
        if (session.method == Method.GET && session.uri in setOf("/", "/center.js", "/center.css")) {
            val file = when (session.uri) { "/" -> "center.html"; else -> session.uri.drop(1) }
            val type = when (file) { "center.html" -> "text/html; charset=utf-8"; "center.js" -> "application/javascript; charset=utf-8"; else -> "text/css; charset=utf-8" }
            return response(Response.Status.OK, context.assets.open("config/$file").bufferedReader().use { it.readText() }, type)
        }
        if (session.method != Method.POST || session.headers["origin"] != origin ||
            session.headers["content-type"]?.substringBefore(';') != "application/json" ||
            session.headers.containsKey("transfer-encoding")) return response(Response.Status.FORBIDDEN, "{}")
        val length = session.headers["content-length"]?.toLongOrNull()
        if (length == null || length !in 1..32768) return response(Response.Status.BAD_REQUEST, "{}")
        return try {
            // NanoHTTPD defaults JSON without a charset to US-ASCII. Read the
            // bounded entity explicitly as UTF-8, including Chinese names/IDN.
            val input = JSONObject(LanJsonBody.read(session.inputStream, length.toInt()))
            val rateLimit = if (route == "/pair") 30 else 120
            if (!allowRateLimit(clientIp, if (route == "/pair") "pair" else "api", rateLimit)) {
                return response(object : Response.IStatus {
                    override fun getDescription() = "429 Too Many Requests"
                    override fun getRequestStatus() = 429
                }, """{"code":"RATE_LIMITED"}""")
            }
            if (session.uri == "/pair") {
                val key = input.optString("pairing")
                if (!pairing.request(key)) return response(Response.Status.FORBIDDEN, """{"code":"PAIRING_EXPIRED"}""")
                val grant = pairing.claim(key)
                if (grant != null) RuntimeDiagnostics.record("SETTINGS", "PHONE_SESSION_ESTABLISHED")
                return response(Response.Status.OK, JSONObject().put("pending", grant == null)
                    .put("session", grant ?: "").toString())
            }
            val background = route in setOf("/status", "/sources/status", "/diagnostics/view",
                "/diagnostics/export/status", "/diagnostics/export/ticket", "/session/resume")
            if (!pairing.authorized(sessionKey, interactive = !background) && !exportOwner) {
                if (route.startsWith("/diagnostics/export"))
                    RuntimeDiagnostics.record("SETTINGS", "ZIP_AUTH_DENIED", "STATUS" to 403L)
                RuntimeDiagnostics.record("SETTINGS", "PHONE_SESSION_AUTH_DENIED", identity = route)
                return response(Response.Status.FORBIDDEN, """{"code":"SESSION_EXPIRED"}""")
            }
            if (route == "/session/activity" || route == "/session/resume") {
                RuntimeDiagnostics.record("SETTINGS", if (route == "/session/activity") "PHONE_ACTIVITY" else "PHONE_SESSION_RESUMED")
                return response(Response.Status.OK, """{"ok":true}""")
            }
            if (session.uri.startsWith("/diagnostics/")) {
                return when (session.uri) {
                    "/diagnostics/view" -> response(Response.Status.OK, RuntimeDiagnostics.recent(
                        DiagnosticPrivacy.code(input.optString("module")).takeUnless { it == "UNCLASSIFIED" }.orEmpty(),
                        DiagnosticPrivacy.code(input.optString("level")).takeUnless { it == "UNCLASSIFIED" }.orEmpty(),
                        input.optString("operation").take(36), input.optLong("afterMs").coerceAtLeast(0),
                        input.optString("query").take(100)).also {
                        it.put("device", DiagnosticExport.device(context))
                        it.put("remotePerformance", RemoteInteractionDiagnostics.summary())
                    }.toString())
                    "/diagnostics/export" -> {
                        val operation = input.optString("operation")
                        require(operation.isEmpty() || operation.matches(Regex("[a-f0-9-]{36}")))
                        val state = exports.start(operation, input.optBoolean("includeMedia"))
                        if (state == null) response(Response.Status.CONFLICT, """{"code":"EXPORT_BUSY"}""")
                        else response(Response.Status.ACCEPTED, exportState(state))
                    }
                    "/diagnostics/export/status" -> {
                        val state = exports.status(input.optString("job"))
                        if (state == null) response(Response.Status.GONE, """{"code":"EXPORT_EXPIRED"}""")
                        else response(Response.Status.OK, exportState(state))
                    }
                    "/diagnostics/export/ticket" -> {
                        val token = exports.ticket(input.optString("job"))
                        if (token == null) response(Response.Status.CONFLICT, """{"code":"EXPORT_NOT_READY"}""")
                        else response(Response.Status.OK,
                            JSONObject().put("download", "/diagnostics/download?ticket=$token").toString())
                    }
                    "/diagnostics/clear/prepare" -> response(Response.Status.OK,
                        JSONObject().put("confirmation", prepareClear()).toString())
                    "/diagnostics/clear" -> {
                        if (!confirmClear(input.optString("confirmation")))
                            return response(Response.Status.FORBIDDEN, "{}")
                        exports.clear()
                        RuntimeDiagnostics.clear()
                        response(Response.Status.OK, "{\"ok\":true}")
                    }
                    else -> response(Response.Status.NOT_FOUND, "{}")
                }
            }
            val prefs = Preferences(context)
            val extra = AdditionalServiceConfigs(context)
            if (session.uri in setOf("/entries", "/entries/save", "/entries/delete")) {
                val module = input.getString("module")
                require(module in setOf("sources", "live", "nas"))
                if (session.uri == "/entries/save") {
                    if (module == "nas" && input.optString("password").isNotBlank()) {
                        return response(Response.Status.FORBIDDEN, """{"code":"CREDENTIAL_REQUIRES_TV_LOCAL_INPUT"}""")
                    }
                    extra.save(module, input)
                }
                if (session.uri == "/entries/delete") extra.remove(module, input.getString("id"))
                if (session.uri != "/entries") applied(module)
                return response(Response.Status.OK, JSONObject().put("entries", extra.publicList(module)).toString())
            }
            if (session.uri == "/personal" || session.uri.startsWith("/personal/")) {
                if (session.uri == "/personal/save" && input.optString("password").isNotBlank()) {
                    return response(Response.Status.FORBIDDEN, """{"code":"CREDENTIAL_REQUIRES_TV_LOCAL_INPUT"}""")
                }
                val result = PersonalLibraryApi(context).handle(session.uri, input)
                if (result.optBoolean("ok", true) && session.uri in setOf("/personal/save", "/personal/delete", "/personal/toggle", "/personal/folder",
                        "/personal/folder/delete", "/personal/match")) applied("nas")
                return response(Response.Status.OK, result.toString())
            }
            val output = when (session.uri) {
                "/catalogs" -> JSONObject().put("entries", org.json.JSONArray(CatalogProfileCodec.encode(CatalogProfiles(context).list())))
                    .put("active", CatalogProfiles(context).activeId() ?: "")
                "/catalogs/save" -> {
                    val store = CatalogProfiles(context)
                    val id = input.optString("id")
                    val result = if (id.isBlank()) store.addAndActivate(input.getString("name"), input.getString("url"))
                        else store.update(id, input.getString("name"), input.getString("url"))
                    require(result is SaveProfileResult.Saved)
                    applied("catalogs"); JSONObject().put("ok", true)
                }
                "/catalogs/delete" -> {
                    require(CatalogProfiles(context).delete(input.getString("id")))
                    applied("catalogs"); JSONObject().put("ok", true)
                }
                "/catalogs/activate" -> {
                    require(CatalogProfiles(context).activate(input.optString("id").takeIf { it.isNotBlank() }))
                    applied("catalogs"); JSONObject().put("ok", true)
                }
                "/entries/batch" -> { extra.batchSources(input.getString("urls")); applied("sources"); JSONObject().put("ok", true) }
                "/nas/test" -> {
                    val id = input.optString("id")
                    val account = if (id.isBlank()) {
                        val login = HerrinPersonalCredentialStore(context, "nas").load()
                        HerrinWebDavAccount("NAS", prefs.nasWebDavUrl, login.first, login.second)
                    } else {
                        val entry = extra.list("nas").first { it.id == id }
                        val login = HerrinPersonalCredentialStore(context, "config-$id").load()
                        HerrinWebDavAccount(entry.name, entry.url, login.first, login.second)
                    }
                    val connected = kotlinx.coroutines.runBlocking { HerrinWebDavSource(account).testConnection() }
                    JSONObject().put("result", if (connected) "WebDAV 已连接" else "连接失败")
                }
                "/smb" -> {
                    if (input.optString("password").isNotBlank()) {
                        return response(Response.Status.FORBIDDEN, """{"code":"CREDENTIAL_REQUIRES_TV_LOCAL_INPUT"}""")
                    }
                    HerrinSmbConfigStore(context).save(input)
                    applied("nas");JSONObject().put("ok",true)
                }
                "/smb/test" -> {
                    val result=try {
                        val account=requireNotNull(HerrinSmbConfigStore(context).account())
                        val connected=kotlinx.coroutines.runBlocking {
                            HerrinSmbSessions().use{HerrinSmbSource(account,it).testConnection()}
                        }
                        if(connected)"SMB2/3 共享目录已连接" else "SMB 共享目录不存在或不可访问"
                    }catch(error:Exception){SmbFailure.message(error)}
                    JSONObject().put("result",result)
                }
                "/end" -> {
                    if (!endingResponse.compareAndSet(false, true))
                        return response(Response.Status.FORBIDDEN, "{}")
                    pairing.close()
                    exports.close()
                    return response(Response.Status.OK, "{\"ok\":true}", closeAfterSend = true)
                }
                "/status" -> JSONObject().put("endpoint", TmdbEndpoints.current)
                    .put("tokenConfigured", prefs.tmdbReadToken.isNotBlank())
                    .put("tvbox", prefs.tvBoxWarehouseDisplayUrl).put("m3u", prefs.livePlaylistUrl)
                    .put("epg", prefs.liveEpgUrl).put("nas", prefs.nasWebDavUrl)
                    .put("smb",HerrinSmbConfigStore(context).publicConfig()).put("nasProtocol", "WebDAV")
                "/tmdb/test" -> JSONObject().put("result", TmdbConnectivityProbe.checkDetailed(prefs.tmdbReadToken).text)
                "/tmdb" -> {
                    val raw = input.getString("token").trim()
                    if (raw.isNotEmpty()) {
                        return response(Response.Status.FORBIDDEN, """{"code":"CREDENTIAL_REQUIRES_TV_LOCAL_INPUT"}""")
                    }
                    require(prefs.tmdbReadToken.isNotBlank())
                    applied("tmdb"); JSONObject().put("ok", true)
                }
                "/sources/status" -> LanSourceImport(context).status(input.getString("importId"))
                "/sources" -> {
                    val raw = input.getString("url")
                    // Accept the same HTTP(S) TVBox address policy as the TV settings.
                    // Respond with a bounded code, never the URL, on malformed input.
                    val url = if (raw.isBlank()) "" else TvBoxUrl.normalize(raw, allowHttp = true)
                        ?: return response(Response.Status.BAD_REQUEST,
                            "{\"code\":\"SOURCE_URL_INVALID\"}")
                    val store = LanSourceImport(context)
                    val saved = try { store.save(url, raw.trim()) } catch (_: Exception) {
                        return response(Response.Status.INTERNAL_ERROR, "{\"code\":\"SOURCE_SAVE_FAILED\"}")
                    }
                    try { applied("sources") } catch (_: Exception) {
                        store.update(saved.id, "FAILED", "SOURCE_NOTIFY_FAILED")
                        return response(Response.Status.INTERNAL_ERROR, "{\"code\":\"SOURCE_NOTIFY_FAILED\"}")
                    }
                    JSONObject().put("ok", true).put("importId", saved.id).put("state", "SAVED")
                }
                "/live" -> {
                    val m3u = address(input.getString("m3u")); val epg = address(input.getString("epg"))
                    prefs.livePlaylistUrl = m3u; prefs.liveEpgUrl = epg
                    applied("live"); JSONObject().put("ok", true)
                }
                "/nas" -> {
                    if (input.optString("password").isNotBlank()) {
                        return response(Response.Status.FORBIDDEN, """{"code":"CREDENTIAL_REQUIRES_TV_LOCAL_INPUT"}""")
                    }
                    val url = input.getString("url").trim()
                    if (url.isNotBlank()) HerrinWebDavSource(HerrinWebDavAccount("NAS", url))
                    require(HerrinPersonalCredentialStore(context, "nas").save(input.getString("username"), ""))
                    prefs.nasWebDavUrl = url
                    applied("nas"); JSONObject().put("ok", true)
                }
                else -> return response(Response.Status.NOT_FOUND, "{}")
            }
            RuntimeDiagnostics.record("SETTINGS", "CONFIG_REQUEST_COMPLETED", identity = session.uri)
            response(Response.Status.OK, output.toString())
        } catch (failure: Exception) {
            // Exception messages may include a credential or source URL; never return/log them.
            RuntimeDiagnostics.record("SETTINGS", "CONFIG_REQUEST_FAILED", identity = session.uri,
                level = "WARN", error = failure)
            val code = if (session.uri == "/sources") "SOURCE_SAVE_OR_APPLY_FAILED"
                else "CONFIG_INVALID"
            response(Response.Status.BAD_REQUEST, JSONObject().put("code", code)
                .put("error", "配置无效或保存失败").toString())
        }
    }
    private fun address(raw: String): String {
        if (raw.isBlank()) return ""
        require(raw.length <= 2048)
        val uri = URI(raw.trim())
        require(uri.scheme == "https" && !uri.host.isNullOrBlank() && uri.rawUserInfo == null && uri.fragment == null)
        return uri.toASCIIString()
    }
    private fun exportState(state: DiagnosticExportJob.State) = JSONObject().put("job", state.id)
        .put("phase", state.phase.name).put("failure", state.failure).put("bytes", state.bytes).toString()

    fun end(reason: String = "PHONE_SESSION_ENDED") {
        if (!closed.compareAndSet(false, true)) return
        pairing.close()
        exports.close()
        reaper.cancel()
        RuntimeDiagnostics.record("SETTINGS", reason)
        // Closing a Conscrypt socket can perform TLS network I/O. Revoke the
        // management grant immediately and release sockets outside the UI thread.
        if (Looper.myLooper() == Looper.getMainLooper()) {
            Thread(::stop, "herrin-phone-close").apply { isDaemon = true }.start()
        } else stop()
    }
}
