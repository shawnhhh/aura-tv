package tv.herrin.app

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.io.RandomAccessFile
import java.net.URI
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.concurrent.TimeUnit

data class SkipIntroMetadata(
    val title: String,
    val tmdbId: Int? = null,
    val imdbId: String? = null,
    val isSeries: Boolean = false,
    val season: Int? = null,
    val episode: Int? = null
) {
    companion object {
        private val tmdbKeyPattern = Regex("^tmdb-(?:tv|movie)-(\\d+)$")

        fun fromFilm(film: Film, episodeNumber: Int, lineId: String): SkipIntroMetadata {
            val isSeries = !DetailPlaybackSelection.isMovie(film)
            val tmdbId = film.tmdbTvId?.takeIf { it > 0 }
                ?: (film.indexedTmdbKey ?: film.id).let { key ->
                    tmdbKeyPattern.find(key)?.groupValues?.get(1)?.toIntOrNull()
                }
            var season: Int? = null
            var ep: Int? = null
            if (isSeries) {
                val layoutEntry = SeasonEpisodes.fromFilm(film)?.sections?.asSequence()
                    ?.flatMap { it.episodes.asSequence() }
                    ?.firstOrNull { it.contains(episodeNumber, lineId) }
                if (layoutEntry != null) {
                    season = layoutEntry.season.takeIf { it > 0 }
                    ep = layoutEntry.number.takeIf { it > 0 }
                }
                if (ep == null) {
                    val epTitle = film.playbackEpisodes.firstOrNull { it.number == episodeNumber }?.title.orEmpty()
                    val pair = SeasonEpisodes.explicitEpisode(epTitle)
                    if (pair != null) {
                        season = season ?: pair.first.takeIf { it > 0 }
                        ep = pair.second.takeIf { it > 0 }
                    } else {
                        ep = SeasonEpisodes.explicitNumber(epTitle)?.takeIf { it > 0 }
                            ?: episodeNumber.takeIf { it > 0 }
                    }
                }
            }
            return SkipIntroMetadata(
                title = film.title,
                tmdbId = tmdbId,
                imdbId = film.imdbId?.takeIf { it.isNotBlank() },
                isSeries = isSeries,
                season = season,
                episode = ep
            )
        }
    }
}

/**
 * Three-tier intro detector:
 * 1. Embedded MKV EBML Chapters (local file or HTTP Range seekable media) / Media3 ChapterFrame.
 * 2. Community public intro DB (IntroDB API for TV episodes by TMDB/IMDb + season/episode).
 * 3. Per-series remembered intro duration in [SkipIntroStore] (including learned skips).
 */
internal object SkipIntroDetector {
    private val introChapterKeywords = listOf(
        "intro", "opening", "opening credits", "opening theme", "title sequence",
        "main title", "main titles", "theme song", "op", "op1", "op2",
        "片头", "片头曲", "主题曲", "开场", "序幕"
    )
    private val nonIntroKeywords = listOf("recap", "previously", "前情", "回顾", "ending", "outro", "片尾", "ed", "preview", "预告")

    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(4, TimeUnit.SECONDS)
            .readTimeout(4, TimeUnit.SECONDS)
            .callTimeout(5, TimeUnit.SECONDS)
            .followRedirects(true)
            .build()
    }

    private fun matchesKeyword(clean: String, kw: String): Boolean =
        if (kw.length <= 3 && kw.all { it.isLetterOrDigit() }) {
            clean == kw || clean.startsWith("$kw ") || clean.endsWith(" $kw") ||
                clean.startsWith("$kw:") || clean.contains(" $kw ")
        } else {
            clean.contains(kw)
        }

    internal fun isIntroChapterName(name: String): Boolean {
        val clean = name.trim().lowercase(Locale.ROOT)
        if (clean.isBlank() || clean.length > 64) return false
        if (nonIntroKeywords.any { matchesKeyword(clean, it) }) return false
        return introChapterKeywords.any { matchesKeyword(clean, it) }
    }

    @androidx.annotation.OptIn(markerClass = [androidx.media3.common.util.UnstableApi::class])
    internal fun extractMedia3ChapterIntro(metadata: androidx.media3.common.Metadata): IntroSegment? {
        for (i in 0 until metadata.length()) {
            val frame = metadata.get(i) as? androidx.media3.extractor.metadata.id3.ChapterFrame ?: continue
            var title = frame.chapterId.orEmpty()
            for (j in 0 until frame.subFrameCount) {
                val sub = frame.getSubFrame(j) as? androidx.media3.extractor.metadata.id3.TextInformationFrame ?: continue
                if (sub.id == "TIT2" && sub.values.isNotEmpty()) {
                    title = sub.values.first()
                    break
                }
            }
            if (!isIntroChapterName(title)) continue
            val seg = IntroSegment(frame.startTimeMs.toLong(), frame.endTimeMs.toLong(), IntroSegment.Source.CHAPTER)
            if (seg.isValid) return seg
        }
        return null
    }

    suspend fun detect(
        context: Context,
        media: PlaybackMedia,
        metadata: SkipIntroMetadata,
        introDbEndpoint: String = "https://api.introdb.app/intro"
    ): IntroSegment? = withContext(Dispatchers.IO) {
        val store = SkipIntroStore(context)
        // Tier 1: Embedded MKV EBML chapters (zero external network dependency).
        runCatching { detectMkvEmbeddedChapter(media) }.getOrNull()?.let { return@withContext it }

        val seriesKey = SkipIntroStore.seriesKey(metadata.title, metadata.tmdbId)
        val epKey = SkipIntroStore.episodeKey(metadata.title, metadata.tmdbId, metadata.season, metadata.episode)

        // Tier 2: Public community intro database for TV episodes (cached locally).
        if (metadata.isSeries && (metadata.tmdbId != null || !metadata.imdbId.isNullOrBlank())) {
            val (hit, cached) = store.loadCachedEpisodeIntro(epKey)
            if (hit) {
                if (cached != null) return@withContext cached
            } else {
                val remote = runCatching {
                    queryIntroDb(metadata, introDbEndpoint)
                }.getOrNull()
                store.cacheEpisodeIntro(epKey, remote)
                if (remote != null) return@withContext remote
            }
        }

        // Tier 3: Per-series remembered intro duration.
        if (metadata.isSeries) {
            store.loadSeriesIntro(seriesKey)?.let { return@withContext it }
        }
        null
    }

    /**
     * Parses community IntroDB JSON responses:
     * supports `{"start_sec": 12.5, "end_sec": 95.0}`, `{"start_ms": ..., "end_ms": ...}`,
     * or `{"intro": {"start_sec": ..., "end_sec": ...}}`.
     */
    internal fun parseIntroDbJson(body: String): IntroSegment? {
        val root = runCatching { JSONObject(body) }.getOrNull() ?: return null
        val node = root.optJSONObject("intro") ?: root
        val startMs = when {
            node.has("start_ms") && !node.isNull("start_ms") -> node.optLong("start_ms", -1L)
            node.has("start_sec") && !node.isNull("start_sec") -> (node.optDouble("start_sec", -1.0) * 1000.0).toLong()
            node.has("start") && !node.isNull("start") -> (node.optDouble("start", -1.0) * 1000.0).toLong()
            else -> -1L
        }
        val endMs = when {
            node.has("end_ms") && !node.isNull("end_ms") -> node.optLong("end_ms", -1L)
            node.has("end_sec") && !node.isNull("end_sec") -> (node.optDouble("end_sec", -1.0) * 1000.0).toLong()
            node.has("end") && !node.isNull("end") -> (node.optDouble("end", -1.0) * 1000.0).toLong()
            else -> -1L
        }
        return IntroSegment(startMs, endMs, IntroSegment.Source.COMMUNITY_DB).takeIf { it.isValid }
    }

    private fun queryIntroDb(metadata: SkipIntroMetadata, endpoint: String): IntroSegment? {
        val season = metadata.season?.takeIf { it > 0 } ?: 1
        val episode = metadata.episode?.takeIf { it > 0 } ?: return null
        val params = buildList {
            if (!metadata.imdbId.isNullOrBlank()) add("imdb_id=${metadata.imdbId}")
            else if (metadata.tmdbId != null && metadata.tmdbId > 0) add("tmdb_id=${metadata.tmdbId}")
            add("season=$season")
            add("episode=$episode")
        }
        if (params.size < 3) return null
        val sep = if ('?' in endpoint) "&" else "?"
        val url = "$endpoint$sep${params.joinToString("&")}"
        val req = Request.Builder().url(url).header("Accept", "application/json").build()
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return null
            return parseIntroDbJson(resp.body?.string().orEmpty())
        }
    }

    /**
     * Inspects local or seekable HTTP MKV streams (head 64 KB + tail 64 KB) for EBML Chapters
     * (`0x10 0x43 0xA7 0x70`). Lightweight, non-blocking, and safe for WebDAV/NAS MKV files.
     */
    internal fun detectMkvEmbeddedChapter(media: PlaybackMedia): IntroSegment? {
        val uri = runCatching { URI(media.uri) }.getOrNull() ?: return null
        val pathLower = uri.path?.lowercase(Locale.ROOT).orEmpty()
        if (pathLower.endsWith(".m3u8") || pathLower.endsWith(".mpd") || pathLower.endsWith(".ts")) return null
        val slices = when (uri.scheme?.lowercase(Locale.ROOT)) {
            "file" -> readFileHeadAndTail(File(uri))
            "http", "https" -> readHttpHeadAndTail(media)
            else -> emptyList()
        }
        for (slice in slices) {
            parseEbmlChapters(slice)?.let { return it }
        }
        return null
    }

    private fun readFileHeadAndTail(file: File): List<ByteArray> {
        if (!file.isFile || !file.canRead() || file.length() < 32) return emptyList()
        val length = file.length()
        val chunk = 65_536
        val slices = mutableListOf<ByteArray>()
        RandomAccessFile(file, "r").use { raf ->
            val headSize = minOf(length, chunk.toLong()).toInt()
            val head = ByteArray(headSize)
            raf.readFully(head)
            // Verify EBML magic (0x1A 0x45 0xDF 0xA3) before reading tail.
            if (head.size < 4 || head[0] != 0x1A.toByte() || head[1] != 0x45.toByte() ||
                head[2] != 0xDF.toByte() || head[3] != 0xA3.toByte()) return emptyList()
            slices += head
            if (length > chunk) {
                val tailSize = minOf(length - chunk, chunk.toLong()).toInt()
                raf.seek(length - tailSize)
                val tail = ByteArray(tailSize)
                raf.readFully(tail)
                slices += tail
            }
        }
        return slices
    }

    private fun readHttpHeadAndTail(media: PlaybackMedia): List<ByteArray> {
        val headReq = Request.Builder().url(media.uri).header("Range", "bytes=0-65535").apply {
            media.headers.forEach { (k, v) ->
                if (!k.equals("Range", true)) header(k, v)
            }
        }.build()
        val slices = mutableListOf<ByteArray>()
        var totalLength = -1L
        client.newCall(headReq).execute().use { resp ->
            if (resp.code != 206 && resp.code != 200) return emptyList()
            val contentRange = resp.header("Content-Range")
            totalLength = contentRange?.substringAfterLast('/')?.toLongOrNull() ?: -1L
            val head = readBoundedHead(resp.body?.byteStream() ?: return emptyList(), 65_536)
            if (head.size < 4 || head[0] != 0x1A.toByte() || head[1] != 0x45.toByte() ||
                head[2] != 0xDF.toByte() || head[3] != 0xA3.toByte()) return emptyList()
            slices += head
        }
        if (totalLength > 131_072L) {
            val start = (totalLength - 65_536L).coerceAtLeast(65_536L)
            val tailReq = Request.Builder().url(media.uri).header("Range", "bytes=$start-${totalLength - 1}").apply {
                media.headers.forEach { (k, v) ->
                    if (!k.equals("Range", true)) header(k, v)
                }
            }.build()
            runCatching {
                client.newCall(tailReq).execute().use { resp ->
                    if (resp.code == 206) {
                        val tail = readBoundedHead(resp.body?.byteStream() ?: return@use, 65_536)
                        if (tail.isNotEmpty()) slices += tail
                    }
                }
            }
        }
        return slices
    }

    private fun readBoundedHead(stream: java.io.InputStream, limit: Int): ByteArray {
        val buf = ByteArray(limit)
        var pos = 0
        while (pos < limit) {
            val n = stream.read(buf, pos, limit - pos)
            if (n <= 0) break
            pos += n
        }
        return if (pos == limit) buf else buf.copyOf(pos)
    }

    /**
     * Parses Matroska EBML Chapters (`0x1043A770`) -> `EditionEntry` (`0x45B9`) ->
     * `ChapterAtom` (`0xB6`) containing `ChapterTimeStart` (`0x91`), optional `ChapterTimeEnd` (`0x92`),
     * and `ChapterDisplay` (`0x80`) -> `ChapString` (`0x85`).
     */
    internal fun parseEbmlChapters(data: ByteArray): IntroSegment? {
        // Locate Chapters EBML ID: 0x10 0x43 0xA7 0x70
        val chaptersStart = indexOfSequence(data, byteArrayOf(0x10, 0x43, 0xA7.toByte(), 0x70))
        if (chaptersStart < 0) return null
        val sizePair = readVint(data, chaptersStart + 4) ?: return null
        val chaptersEnd = minOf(data.size, sizePair.second + sizePair.first.toInt().coerceAtLeast(0))
        data class RawChapter(val startMs: Long, val endMs: Long?, val title: String)
        val chapters = mutableListOf<RawChapter>()

        var cursor = sizePair.second
        while (cursor < chaptersEnd) {
            val atomIdx = findChapterAtom(data, cursor, chaptersEnd)
            if (atomIdx < 0) break
            val atomSize = readVint(data, atomIdx + 1) ?: break
            val atomStart = atomSize.second
            val atomEnd = minOf(chaptersEnd, atomStart + atomSize.first.toInt().coerceAtLeast(0))
            if (atomEnd <= atomStart) {
                cursor = atomStart + 1
                continue
            }
            var startNs = -1L
            var endNs = -1L
            var title = ""
            var p = atomStart
            while (p < atomEnd) {
                val idPair = readElementId(data, p, atomEnd) ?: break
                val elemSize = readVint(data, idPair.second) ?: break
                val payloadStart = elemSize.second
                val payloadEnd = minOf(atomEnd, payloadStart + elemSize.first.toInt().coerceAtLeast(0))
                if (payloadEnd < payloadStart) break
                when (idPair.first) {
                    0x91L -> startNs = readUnsignedInt(data, payloadStart, payloadEnd)
                    0x92L -> endNs = readUnsignedInt(data, payloadStart, payloadEnd)
                    0x80L -> {
                        // ChapterDisplay: find ChapString (0x85)
                        var dp = payloadStart
                        while (dp < payloadEnd) {
                            val dId = readElementId(data, dp, payloadEnd) ?: break
                            val dSize = readVint(data, dId.second) ?: break
                            val dStart = dSize.second
                            val dEnd = minOf(payloadEnd, dStart + dSize.first.toInt().coerceAtLeast(0))
                            if (dEnd < dStart) break
                            if (dId.first == 0x85L && title.isEmpty()) {
                                title = String(data, dStart, dEnd - dStart, StandardCharsets.UTF_8).trim()
                            }
                            dp = dEnd
                        }
                    }
                }
                p = payloadEnd
            }
            if (startNs >= 0L) {
                chapters += RawChapter(
                    startMs = startNs / 1_000_000L,
                    endMs = if (endNs > startNs) endNs / 1_000_000L else null,
                    title = title
                )
            }
            cursor = atomEnd
        }
        val ordered = chapters.sortedBy { it.startMs }
        for (i in ordered.indices) {
            val ch = ordered[i]
            if (!isIntroChapterName(ch.title)) continue
            val inferredEnd = ch.endMs ?: ordered.getOrNull(i + 1)?.startMs ?: continue
            val seg = IntroSegment(ch.startMs, inferredEnd, IntroSegment.Source.CHAPTER)
            if (seg.isValid) return seg
        }
        return null
    }

    private fun indexOfSequence(haystack: ByteArray, needle: ByteArray): Int {
        outer@ for (i in 0..(haystack.size - needle.size)) {
            for (j in needle.indices) {
                if (haystack[i + j] != needle[j]) continue@outer
            }
            return i
        }
        return -1
    }

    private fun findChapterAtom(data: ByteArray, from: Int, to: Int): Int {
        for (i in from until to) {
            if ((data[i].toInt() and 0xFF) == 0xB6) {
                // Verify plausible VINT size follows and fits within section.
                val sz = readVint(data, i + 1)
                if (sz != null && sz.first in 4..4096 && sz.second + sz.first <= to) return i
            }
        }
        return -1
    }

    private fun readElementId(data: ByteArray, offset: Int, limit: Int): Pair<Long, Int>? {
        if (offset >= limit) return null
        val first = data[offset].toInt() and 0xFF
        if (first == 0) return null
        var length = 1
        var mask = 0x80
        while (length <= 4 && (first and mask) == 0) {
            mask = mask shr 1
            length++
        }
        if (length > 4 || offset + length > limit) return null
        var value = 0L
        for (i in 0 until length) {
            value = (value shl 8) or (data[offset + i].toInt() and 0xFF).toLong()
        }
        return value to (offset + length)
    }

    private fun readVint(data: ByteArray, offset: Int): Pair<Long, Int>? {
        if (offset >= data.size) return null
        val first = data[offset].toInt() and 0xFF
        if (first == 0) return null
        var length = 1
        var mask = 0x80
        while (length <= 8 && (first and mask) == 0) {
            mask = mask shr 1
            length++
        }
        if (length > 8 || offset + length > data.size) return null
        var value = (first and (mask - 1)).toLong()
        for (i in 1 until length) {
            value = (value shl 8) or (data[offset + i].toInt() and 0xFF).toLong()
        }
        return value to (offset + length)
    }

    private fun readUnsignedInt(data: ByteArray, from: Int, to: Int): Long {
        var value = 0L
        for (i in from until to) {
            value = (value shl 8) or (data[i].toInt() and 0xFF).toLong()
        }
        return value
    }
}
