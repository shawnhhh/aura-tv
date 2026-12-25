package tv.herrin.app

import android.os.ParcelFileDescriptor
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import okhttp3.Call
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import tv.herrin.app.nativeplayback.NativeFongMiProxy
import tv.herrin.app.nativeplayback.NativeFongMiRoute
import java.io.File
import java.io.FilterInputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import java.net.URI
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * Some approved JARs start a private HTTP listener instead of implementing
 * Proxy.proxy. Never trust loopback by name, port, or a plugin-supplied token.
 * Only examine this worker's own socket descriptors. No process-wide TCP tables.
 */
internal class SpiderOwnedMedia(
    private val proxy: NativeFongMiProxy,
    private val report: (String) -> Unit
) : NativeFongMiProxy.OwnedMedia {
    private data class SocketInfo(val inode: Long, val local: InetSocketAddress, val peer: InetSocketAddress?)
    private data class Binding(val site: String, val session: String, val listener: Long, val url: HttpUrl)
    private val listeners = mutableMapOf<Long, String?>()
    private val routes = linkedMapOf<String, Binding>()
    private val routeIds = hashMapOf<Binding, String>()
    private val calls = mutableSetOf<Call>()

    // Duplicate only live sockets. Failure to inspect a descriptor never grants access.
    private fun sockets(): Sequence<SocketInfo> = File("/proc/self/fd").list().orEmpty().asSequence().mapNotNull { name ->
        val number = name.toIntOrNull() ?: return@mapNotNull null
        try {
            if (!Os.readlink("/proc/self/fd/" + name).startsWith("socket:[")) return@mapNotNull null
            ParcelFileDescriptor.fromFd(number).use { copy ->
                val fd = copy.fileDescriptor
                val local = Os.getsockname(fd) as? InetSocketAddress ?: return@use null
                if (local.port < 1024 || local.port == proxy.port() ||
                    !(local.address.isLoopbackAddress || local.address.isAnyLocalAddress)) return@use null
                val peer = try { Os.getpeername(fd) as? InetSocketAddress ?: return@use null }
                    catch (e: ErrnoException) { if (e.errno == OsConstants.ENOTCONN) null else return@use null }
                SocketInfo(Os.fstat(fd).st_ino, local, peer)
            }
        } catch (_: Exception) { null }
    }

    // Keep the common initialization path free of descriptor duplication.
    // On Android socket symlinks have the form socket:[inode].
    private fun socketIds(): Set<Long>? {
        val entries = File("/proc/self/fd").list() ?: return null
        return entries.mapNotNullTo(hashSetOf()) { name ->
            val link = try { Os.readlink("/proc/self/fd/" + name) } catch (_: Exception) { return@mapNotNullTo null }
            if (link.startsWith("socket:[")) link.substringAfter('[').substringBefore(']').toLongOrNull() else null
        }
    }

    internal data class CaptureToken(val generation: Long, val before: Set<Long>)
    fun beginCapture(): CaptureToken? {
        // Details/play can run while another site's search is inside plugin code.
        // Reject ambiguous ownership without waiting for it or serializing searches.
        val generation = synchronized(searchLock) { if (searches == 0) searchGeneration else null } ?: return null
        val before = socketIds() ?: return null
        return CaptureToken(generation, before)
    }

    fun finishCapture(token: CaptureToken?, site: String?): Boolean {
        if (token == null) return false
        val after = socketIds() ?: return false
        if (synchronized(searchLock) { token.generation != searchGeneration || searches != 0 }) {
            return false
        }
        var added = false
        synchronized(this) {
            listeners.keys.retainAll(after)
            for (new in after - token.before) {
                if (!listeners.containsKey(new)) {
                    listeners[new] = site
                    added = true
                }
            }
        }
        return added
    }

    /** A null site means JAR-wide Init.init. Only new listeners created during
     * a successful authorized operation can subsequently supply that operation's media. */
    fun <T> capture(site: String?, operation: () -> T): T =
        captureInternal(site, allowAsyncBind = false, operation = operation)

    /** Variant for JAR/cloud-drive initialization that may bind a loopback server on a
     * background thread immediately after init returns while no concurrentSearch is active. */
    fun <T> captureAllowingAsyncBind(site: String?, operation: () -> T): T =
        captureInternal(site, allowAsyncBind = true, operation = operation)

    private fun <T> captureInternal(site: String?, allowAsyncBind: Boolean, operation: () -> T): T {
        val token = beginCapture() ?: return operation()
        val result = operation()
        // Keep the owner's exclusive initialization lock for this bounded
        // grace period. Never attribute unrelated sockets on a later bind.
        if (allowAsyncBind) {
            // Only JAR initialization and an exclusively activated drive site
            // can enter here. Stop early on a new local socket, not an outgoing
            // network connection. A concurrent search invalidates the entire token.
            for (waitMs in longArrayOf(60L, 80L, 160L)) {
                Thread.sleep(waitMs)
                if (synchronized(searchLock) { token.generation != searchGeneration || searches != 0 }) return result
                if (sockets().any { it.peer == null && it.inode !in token.before }) break
            }
        }
        finishCapture(token, site)
        return result
    }

    private fun hasListener(binding: Binding): Boolean = sockets().any {
        it.inode == binding.listener && it.local.port == binding.url.port && it.peer == null
    }

    // Runs after connect but before OkHttp sends any HTTP bytes. A different
    // application racing to rebind the port cannot present the server end here.
    private fun verifyPeer(socket: Socket, binding: Binding): Boolean {
        if (!socket.inetAddress.isLoopbackAddress || socket.port != binding.url.port) return false
        repeat(6) { attempt ->
            if (attempt > 0) Thread.sleep(8L)
            if (sockets().any { it.local == socket.remoteSocketAddress && it.peer == socket.localSocketAddress })
                return hasListener(binding)
        }
        return false
    }

    private val client by lazy {
        OkHttpClient.Builder().proxy(Proxy.NO_PROXY).retryOnConnectionFailure(false)
            .followRedirects(false).followSslRedirects(false).readTimeout(25, TimeUnit.SECONDS)
            .connectTimeout(3, TimeUnit.SECONDS).addNetworkInterceptor { chain ->
                val request = chain.request()
                val binding = request.tag(Binding::class.java) ?: throw IOException("Missing binding")
                val socket = chain.connection()?.socket() ?: throw IOException("Missing peer")
                if (!verifyPeer(socket, binding) || binding.session != proxy.sessionToken() || !proxy.hasSite(binding.site))
                    throw IOException("Private listener retired")
                chain.proceed(request)
            }.build()
    }

    @Synchronized private fun register(binding: Binding): String? {
        if (binding.session != proxy.sessionToken() || !proxy.hasSite(binding.site)) return null
        val id = routeIds[binding] ?: run {
            if (routes.size >= 8192) return null
            UUID.randomUUID().toString().also { routes[it] = binding; routeIds[binding] = it }
        }
        return proxy.baseUrl() + "&siteKey=" + java.net.URLEncoder.encode(binding.site, "UTF-8") + "&__herrin_media=" + id
    }

    override fun bind(source: String, site: String, capability: String): String? {
        val target = localTarget(source, proxy.port()) ?: return null
        var failure = "LISTENER_ABSENT"
        val listener = sockets().firstOrNull { fd ->
            fd.local.port == target.port && fd.peer == null && synchronized(this) {
                failure = if (listeners.containsKey(fd.inode)) "LISTENER_SITE_MISMATCH" else "LISTENER_UNATTRIBUTED"
                listeners.containsKey(fd.inode) && (listeners[fd.inode] == null || listeners[fd.inode] == site)
            }
        } ?: run { report(failure); report("LISTENER_UNVERIFIED"); return null }
        return register(Binding(site, capability, listener.inode, target))?.also { report("LISTENER_BOUND") }
    }

    @Synchronized private fun route(id: String, site: String, session: String) =
        routes[id]?.takeIf { it.site == site && it.session == session && proxy.sessionToken() == session && proxy.hasSite(site) }

    override fun child(id: String, site: String, capability: String, reference: String): String? {
        val parent = route(id, site, capability) ?: return null
        if (reference.length !in 1..8192 || reference.any { it.isISOControl() || it == '\\' }) return null
        val resolved = parent.url.resolve(reference) ?: return null
        if (resolved.username.isNotEmpty() || resolved.password.isNotEmpty() || resolved.fragment != null) return null
        if (resolved.isHttps && !SpiderMediaTransport.isLocalHost(resolved.host)) {
            // Media3 handles this hop through its existing origin/credential policy.
            return runCatching { MediaProxyPolicy.authorize(resolved.toString()).source.toString() }.getOrNull()
        }
        val local = localTarget(resolved.toString(), proxy.port()) ?: return null
        if (local.port != parent.url.port || local.host != parent.url.host) return null
        return register(parent.copy(url = local))
    }

    override fun open(id: String, site: String, capability: String, head: Boolean,
                      headers: Map<String, String>): Array<Any?> {
        val binding = route(id, site, capability) ?: throw IOException("Unknown media binding")
        if (!hasListener(binding)) throw IOException("Listener no longer active")
        val request = Request.Builder().url(binding.url).tag(Binding::class.java, binding)
            .header("Accept-Encoding", "identity").apply {
                if (head) head()
                headers.forEach { (key, value) ->
                    if (key.lowercase() in setOf("range", "if-range", "user-agent", "accept", "accept-language"))
                        header(key, value)
                }
            }.build()
        val call = client.newCall(request)
        synchronized(this) {
            if (route(id, site, capability) == null) throw IOException("Retired media")
            calls.add(call)
        }
        try {
            val response = call.execute()
            val metadata = linkedMapOf<String, String>()
            for (key in listOf("Accept-Ranges", "Content-Range", "Content-Length", "Last-Modified", "ETag", "Content-Encoding"))
                response.header(key)?.let { metadata[key] = it }
            if (response.isRedirect) {
                val next = response.header("Location")?.let { child(id, site, capability, it) }
                if (next == null) { response.close(); throw IOException("Unsafe media redirect") }
                metadata["Location"] = next
            }
            val stream = object : FilterInputStream(requireNotNull(response.body).byteStream()) {
                override fun close() {
                    try { response.close() } finally { synchronized(this@SpiderOwnedMedia) { calls.remove(call) } }
                }
            }
            return arrayOf(response.code, response.header("Content-Type") ?: "application/octet-stream", stream, metadata)
        } catch (e: Exception) {
            call.cancel()
            synchronized(this) { calls.remove(call) }
            throw IOException("Private media unavailable", e)
        }
    }

    override fun clear() {
        val retiring = synchronized(this) { routes.clear(); routeIds.clear(); calls.toList().also { calls.clear() } }
        retiring.forEach { it.cancel() }
    }

    companion object {
        private val searchLock = Any()
        private var searches = 0
        private var searchGeneration = 0L

        fun <T> concurrentSearch(block: () -> T): T {
            synchronized(searchLock) { searches++; searchGeneration++ }
            return try { block() } finally { synchronized(searchLock) { searches-- } }
        }

        internal fun localTarget(source: String, hostPort: Int): HttpUrl? {
            if (source.length !in 1..8192 || source.any { it.isISOControl() || it == '\\' }) return null
            // Some private listeners return a literal filename, including
            // spaces and release tags in brackets. Quote only that path.
            // Neither authority nor signed query may be decoded or rebuilt.
            if (!source.startsWith("http://",ignoreCase = true)) return null
            val start = source.indexOf('/',7)
            val end = source.indexOf('?').let { if (it < 0) source.length else it }
            if (start < 0 || start >= end || '#' in source) return null
            val port = source.substring(7,start).substringAfterLast(':',"")
            if (port.length !in 1..5 || port.any { it !in '0'..'9' }) return null
            val path = source.substring(start,end).replace(" ","%20").replace("[","%5B").replace("]","%5D")
            val encoded = source.take(start) + path + source.substring(end)
            if (encoded.length > 8192) return null
            val uri = runCatching { URI(NativeFongMiRoute.escapeQuery(encoded)) }.getOrNull() ?: return null
            if (!uri.scheme.equals("http", true) || uri.host?.lowercase() !in setOf("127.0.0.1","localhost","[::1]","::1") ||
                uri.port !in 1024..65535 || uri.port == hostPort || uri.rawUserInfo != null || uri.rawFragment != null ||
                uri.rawPath.isNullOrBlank() || uri.rawPath == "/" || uri.path.startsWith("/proxy", true) ||
                uri.path.startsWith("/health", true) || uri.path.startsWith("//") || uri.path.contains('\\') ||
                uri.path.split('/').any { it == ".." || it == "." } || uri.path.any(Char::isISOControl)) return null
            val url = uri.toString().toHttpUrlOrNull() ?: return null
            if (url.queryParameterNames.any { it.equals("session", true) || it.startsWith("__herrin", true) ||
                    it.equals("siteKey", true) }) return null
            return if (url.host == "localhost") url.newBuilder().host("127.0.0.1").build() else url
        }
    }
}
