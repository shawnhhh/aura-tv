package tv.herrin.app

import java.net.URI
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** Manual form fields only. No pasted configuration inference or LAN discovery. */
internal object PersonalStoragePolicy {
    private val encodedTraversal = Regex("(?i)%(?:2e|2f|5c|25)")
    val mediaTypes = setOf("auto", "movie", "tv", "anime", "video")
    val extensions = setOf("mkv", "mp4", "ts", "m2ts", "mov", "m4v", "webm", "avi")
    fun host(raw: String): String {
        val value = raw.trim().removeSurrounding("[", "]")
        require(value.isNotBlank() && value.length <= 253 && value.none { it.isWhitespace() || it in "/\\@?#" })
        return if(':' in value) value.lowercase() else java.net.IDN.toASCII(value, java.net.IDN.USE_STD3_ASCII_RULES).lowercase()
    }
    data class WebDavAddress(val scheme: String, val host: String, val port: Int, val basePath: String)
    fun webDavAddress(raw: String, portField: String = ""): WebDavAddress {
        require(raw.length in 1..2048)
        require(raw.trim().startsWith("http://", true) || raw.trim().startsWith("https://", true))
        // HttpUrl canonicalizes dot segments. Reject traversal before that
        // normalization so a pasted URL cannot silently change its subtree.
        path(raw.trim().substringAfter("://").substringAfter('/', ""))
        val url = requireNotNull(raw.trim().toHttpUrlOrNull())
        require(url.username.isEmpty() && url.password.isEmpty() && url.query == null && url.fragment == null)
        val explicitPort = Regex(":([0-9]+)$").find(raw.trim().substringAfter("://").substringBefore('/'))
            ?.groupValues?.get(1)?.toIntOrNull()
        val supplied = portField.trim().takeIf(String::isNotEmpty)?.let { requireNotNull(it.toIntOrNull()) }
        require(supplied == null || explicitPort == null || supplied == explicitPort) { "WEBDAV_PORT_CONFLICT" }
        val port = supplied ?: url.port
        endpoint(url.scheme, url.host, port)
        return WebDavAddress(url.scheme, url.host, port, path(URI(url.toString()).path.orEmpty()))
    }
    fun endpoint(protocol: String, host: String, port: Int): String {
        require(protocol in setOf("https", "http", "smb"))
        require(host.isNotBlank() && host.length <= 253 && host.none { it.isWhitespace() || it in "/\\@?#" })
        require(port in 1..65535)
        return URI(protocol, null, PersonalStoragePolicy.host(host), port, "/", null, null).toASCIIString()
    }
    fun sameOrigin(a: URI, b: URI): Boolean {
        fun port(u: URI) = if(u.port >= 0) u.port else when(u.scheme?.lowercase()) { "https" -> 443; "http" -> 80; else -> -1 }
        return a.host != null && b.host != null && a.rawUserInfo == null && b.rawUserInfo == null &&
            a.scheme.equals(b.scheme, true) && a.host.equals(b.host, true) && port(a) == port(b)
    }
    fun path(raw: String): String {
        require(raw.length <= 2048 && raw.none { it.code < 32 || it == '\\' || it == '?' || it == '#' })
        val parts = raw.split('/').filter(String::isNotEmpty)
        require(parts.none { it in setOf(".", "..") || encodedTraversal.containsMatchIn(it) })
        return parts.joinToString("/")
    }
    fun contains(parent: String, child: String) = parent.isEmpty() || child == parent || child.startsWith("$parent/")
    data class Name(val title: String, val year: Int?, val season: Int?, val episode: Int?,
                    val aliases: List<String> = emptyList(), val part: Int? = null,
                    val workPath: String? = null, val tmdb: Int? = null, val imdb: String? = null, val seriesYear: Int? = null) {
        fun workKey(type: String): String? = workPath?.let {
            SourceHealthIndex.digest(listOf(it, ArtworkTitle.normalize(PersonalMediaMatching.canonical(title)), if (type == "tv") seriesYear else year, type).joinToString("\u0000"))
        }
    }
    fun parse(name: String, parentPath: String = ""): Name = PersonalFilename.parse(name, parentPath)
}
