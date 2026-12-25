package tv.herrin.app

import okhttp3.ConnectionPool
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import java.util.concurrent.TimeUnit

/**
 * Shared HTTP/2 connection-pooled transport for authorized artwork (TMDB posters,
 * backdrops, episode stills and cast portraits).
 *
 * Dual-stack Android TVs on residential ISPs often experience severe IPv6 packet loss
 * to image CDNs while IPv4 responds in ~200 ms. Ordering IPv4 addresses ahead of IPv6
 * (while keeping every IPv6 address as fallback for IPv6-only networks) avoids multi-second
 * TCP SYN stalls, and HTTP/2 multiplexing lets a single warm socket serve many tiles at once.
 */
internal object PosterHttpTransport {
    private val allowedTypes = setOf("image/jpeg", "image/png", "image/webp")

    internal object PreferIpv4Dns : Dns {
        fun order(addresses: List<InetAddress>): List<InetAddress> {
            if (addresses.size <= 1) return addresses
            val v4 = ArrayList<InetAddress>(addresses.size)
            val other = ArrayList<InetAddress>(addresses.size)
            for (addr in addresses) {
                if (addr is Inet4Address) v4.add(addr) else other.add(addr)
            }
            if (v4.isEmpty() || other.isEmpty()) return addresses
            v4.addAll(other)
            return v4
        }

        override fun lookup(hostname: String): List<InetAddress> =
            order(Dns.SYSTEM.lookup(hostname))
    }

    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .dns(PreferIpv4Dns)
            .connectionPool(ConnectionPool(8, 5, TimeUnit.MINUTES))
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(true)
            .connectTimeout(4_000L, TimeUnit.MILLISECONDS)
            .readTimeout(6_000L, TimeUnit.MILLISECONDS)
            .callTimeout(10_000L, TimeUnit.MILLISECONDS)
            .build()
    }

    sealed interface Result {
        data class Success(val bytes: ByteArray) : Result
        data class HttpError(val status: Int) : Result
        data object Unsupported : Result
        data object Cancelled : Result
    }

    fun fetch(url: String, cancelled: () -> Boolean, maxBytes: Int = 8_000_000): Result {
        if (cancelled()) return Result.Cancelled
        val request = Request.Builder()
            .url(url)
            .get()
            .header("Accept", "image/jpeg,image/png,image/webp")
            .build()
        val call = client.newCall(request)
        try {
            call.execute().use { response ->
                if (cancelled()) {
                    call.cancel()
                    return Result.Cancelled
                }
                if (response.code != 200) return Result.HttpError(response.code)
                val type = response.header("Content-Type")?.lowercase()?.substringBefore(';')?.trim()
                    ?: return Result.Unsupported
                if (type !in allowedTypes) return Result.Unsupported
                val body = response.body ?: return Result.Unsupported
                val declaredLength = body.contentLength()
                if (declaredLength > maxBytes) return Result.Unsupported
                val out = ByteArrayOutputStream(
                    if (declaredLength in 1..maxBytes) declaredLength.toInt() else 32_768
                )
                body.byteStream().use { stream ->
                    val chunk = ByteArray(16_384)
                    while (true) {
                        if (cancelled()) {
                            call.cancel()
                            return Result.Cancelled
                        }
                        val count = stream.read(chunk)
                        if (count < 0) break
                        if (out.size() + count > maxBytes) return Result.Unsupported
                        out.write(chunk, 0, count)
                    }
                }
                if (cancelled()) return Result.Cancelled
                return Result.Success(out.toByteArray())
            }
        } catch (error: IOException) {
            if (cancelled() || call.isCanceled()) return Result.Cancelled
            throw error
        }
    }
}
