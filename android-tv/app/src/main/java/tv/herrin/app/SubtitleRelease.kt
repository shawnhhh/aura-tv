package tv.herrin.app

import java.util.Locale
import kotlin.math.abs

// Filenames, edition tags and identifiers are local ranking evidence, never submitted
// as service credentials, logged as text or included in an exported matching record.
internal fun PlaybackMedia.withSubtitleIdentity(film: Film, episode: Int, line: String, catalog: String,
                                               hit: String?, diagnostic: String): PlaybackMedia {
    val entry = film.playbackEpisodes.firstOrNull { it.number == episode }
    val option = entry?.lines?.firstOrNull { it.id == line }
    val file = runCatching { java.net.URI(uri).path?.substringAfterLast('/') }.getOrNull()
        ?.takeIf { it.substringAfterLast('.').lowercase() in setOf("mp4","mkv","avi","m2ts","mov","webm") }
    val edition = listOfNotNull(film.originalDisplay?.title, entry?.title, option?.episodeTitle,
        option?.title, file).distinct().joinToString(" ").take(512)
    val key = SubtitleKey.digest(catalog,film.id, hit.orEmpty(),episode.toString(),line,
        option?.personalConnection.orEmpty(),entry?.title.orEmpty(),option?.episodeTitle.orEmpty())
    val tmdb = film.tmdbTvId ?: Regex("^tmdb-(?:movie|tv)-(\\d+)$").matchEntire(film.indexedTmdbKey ?: film.id)
        ?.groupValues?.get(1)?.toIntOrNull()
    val coordinate = SubtitleEpisode.selected(film, episode, line)
    // A search hit names the selected node and work. Exclude per-episode IDs,
    // transient signed URLs, diagnostic sessions and Spider proof material.
    // Indexed library rows have a different file key for each episode.
    // Keep the connection and displayed edition, not that ephemeral line key.
    val fileLine = option?.personalConnection != null &&
        (line.startsWith("personal-file:") || line.startsWith("personal-file-"))
    val channel = SubtitleKey.digest("channel",catalog,film.id,hit.orEmpty(),
        film.spiderOrigin?.site.orEmpty(),if (fileLine) "library" else line,
        option?.title.orEmpty(),option?.personalConnection.orEmpty())
    return copy(subtitleSeason = coordinate?.season, subtitleEpisode = coordinate?.number,
        subtitleEpisodeUnresolved = coordinate == null && SubtitleEpisode.isSeries(film),
        diagnosticSessionId = diagnostic, displayTitle = film.title, subtitleScope = key, subtitleChannel = channel,
        subtitleEdition = edition, subtitleYear = film.year.take(4).toIntOrNull(), subtitleTmdb = tmdb)
}

internal data class SubtitleRelease(val title: String, val original: String, val file: String, val year: Int?,
    val tmdb: Int?, val season: Int?, val episode: Int?, val durationMs: Long?, val frameRate: Float?)

internal object SubtitleMatching {
    private val punctuation = Regex("[^\\p{L}\\p{N}]")
    private val yearToken = Regex("""(?<!\d)(19\d{2}|20\d{2})(?!\d)""")
    private val tmdbToken = Regex("""(?i)tmdb[. _:=#-]*(\d+)""")
    private val rate = Regex("""(?i)(?<!\d)(23\.976|24|25|29\.97|30|50|59\.94|60)\s*fps""")
    private val group = Regex("""(?i)(?:x26[45]|h[.]?26[45]|hevc|avc|1080p|2160p|bluray|web-dl)-([a-z0-9]{2,20})\b""")
    private val playTime = Regex("""(?<!\d)(\d{1,2}):(\d\d):(\d\d)(?!\d)""")
    private fun compact(s: String) = s.lowercase(Locale.ROOT).replace(punctuation,"")
    private fun release(s: String) = when {
        "bluray" in s || "bdrip" in s || "蓝光" in s -> "disc"
        "webdl" in s || "webrip" in s -> "web"
        "hdtv" in s -> "tv"
        else -> null
    }
    private fun cut(s: String) = when {
        "directorscut" in s || "导演剪辑" in s -> "director"
        "extended" in s || "加长" in s -> "extended"
        "theatrical" in s || "院线" in s -> "theatrical"
        else -> null
    }

    fun groupKey(title: String): String =
        group.find(title)?.groupValues?.get(1)?.let { SubtitleKey.digest(it.lowercase(Locale.ROOT)) }.orEmpty()

    private val seasonTail = Regex("""(?i)(?:\s*第\s*[0-9零〇一二两三四五六七八九十百]{1,4}\s*季|\s*season\s*\d{1,3}|\s*\(\d{4}\))\s*$""")
    private val tokenSplit = Regex("""[^\p{L}\p{N}]+""")
    private val latinStop = setOf("the", "a", "an", "of", "and", "in", "on", "to", "for", "at", "by", "from", "with", "season", "episode")
    private fun hasCjk(s: String): Boolean = s.any { ch -> Character.UnicodeScript.of(ch.code) == Character.UnicodeScript.HAN }
    private fun hasLatinWord(s: String): Boolean = Regex("""[a-z]{3,}""").containsMatchIn(s)
    private fun titleTokens(raw: String): Set<String> =
        seasonTail.replace(raw.trim(), "").lowercase(Locale.ROOT)
            .split(tokenSplit)
            .filter { it.length >= 2 && it !in latinStop && !it.matches(Regex("""(?:19|20)\d\d""")) }
            .toSet()

    const val CONFLICT_WRONG_SHOW = 2048

    data class Match(val score: Int, val evidence: Int, val conflicts: Int, val precise: Boolean)
    fun evaluate(media: SubtitleRelease, item: OnlineSubtitleCandidate): Match {
        val name = item.title.take(512)
        val candidate = compact(name)
        val file = compact(media.file)
        var basis = 0
        var conflict = 0
        var score = 0
        fun compare(bit: Int, matches: Boolean?, weight: Int) {
            if (matches == null) return
            if (matches) { basis = basis or bit; score += weight }
            else { conflict = conflict or bit; score -= weight * 2 }
        }
        val rawTitles = listOf(media.title, media.original).filter { it.isNotBlank() }
        val titles = rawTitles.flatMap { raw ->
            val stripped = seasonTail.replace(raw.trim(), "").trim()
            listOf(compact(raw), compact(stripped))
        }.filter { it.length >= 2 }.distinct()
        val candidateStem = SubtitleEpisode.seriesStem(name)
        val directTitleMatch = titles.any { it in candidate }
        val tokenTitleMatch = if (directTitleMatch) true else {
            val candTokens = titleTokens(candidateStem.ifBlank { name })
            rawTitles.any { raw ->
                val expected = titleTokens(raw)
                if (expected.isEmpty()) false
                else if (expected.size == 1) expected.first().length >= 3 && expected.first() in candTokens
                else {
                    val overlap = expected.count { it in candTokens }
                    overlap * 5 >= expected.size * 3 // >= 60% significant tokens match
                }
            }
        }
        if (tokenTitleMatch) {
            compare(1, true, 55)
        } else if (candidateStem.isNotEmpty() && rawTitles.isNotEmpty()) {
            // Only flag a wrong-show conflict when the candidate explicitly names a show
            // in the SAME script (both CJK or both Latin) and shares zero title tokens.
            // Cross-script releases (e.g. English filename for a Chinese-only TMDB title) stay neutral.
            val candCjk = hasCjk(candidateStem)
            val candLatin = hasLatinWord(candidateStem)
            val sameScriptTitleExists = rawTitles.any { raw ->
                val clean = compact(seasonTail.replace(raw.trim(), ""))
                (candCjk && hasCjk(clean)) || (candLatin && hasLatinWord(clean))
            }
            if (sameScriptTitleExists) {
                conflict = conflict or CONFLICT_WRONG_SHOW
                score -= 120
            }
        }
        val id = tmdbToken.find(name)?.groupValues?.get(1)?.toIntOrNull()
        if (id != null && media.tmdb != null) compare(2, id == media.tmdb, 100)
        val published = yearToken.find(name.replace(tmdbToken, ""))?.value?.toIntOrNull()
        if (published != null && media.year != null) compare(4, published == media.year, 32)
        val episodeMarkers = item.markers()
        val s = episodeMarkers.season
        val e = episodeMarkers.episode
        if (s != null && media.season != null) compare(8, s == media.season, 65)
        if (e != null && media.episode != null) compare(16, e == media.episode, 80)
        fun pair(a: String?, b: String?, bit: Int, weight: Int) {
            if (a != null && b != null) compare(bit, a.equals(b, true), weight)
        }
        pair(release(file), release(candidate), 32, 24)
        pair(cut(file), cut(candidate), 64, 48)
        pair(group.find(media.file)?.groupValues?.get(1), group.find(name)?.groupValues?.get(1), 128, 26)
        val fps = rate.find(name)?.groupValues?.get(1)?.toFloatOrNull()
        if (media.frameRate != null && fps != null) compare(256, abs(media.frameRate - fps) < 0.05f, 32)
        val length = playTime.find(name)?.destructured?.let { (h, m, sec) ->
            ((h.toLong() * 60 + m.toLong()) * 60 + sec.toLong()) * 1000
        }
        if (length != null && media.durationMs != null) {
            compare(512, abs(media.durationMs - length) <= 3000, 58)
        } else if (item.providerDurationMs != null && item.providerDurationMs > 60_000L &&
            media.durationMs != null && media.durationMs > 60_000L) {
            val diff = abs(media.durationMs - item.providerDurationMs)
            when {
                diff <= 10_000L -> score += 28
                diff <= 30_000L -> score += 10
                diff > 180_000L -> score -= 45 // >3 min runtime drift strongly indicates wrong cut/episode
            }
        }
        if (file.length > 12 && candidate.length > 12 && (file in candidate || candidate in file)) compare(1024, true, 32)
        if (item.language.startsWith("zh")) score += 18
        if (item.language == "zh-en" || name.contains("中英") || name.contains("双语")) score += 6
        if (item.format.equals("ass", true) || item.format.equals("ssa", true)) score += 4
        if (item.providerScore != null && item.providerScore > 0.0) {
            score += (item.providerScore * 4.0).toInt().coerceIn(0, 12)
        }
        val precise = conflict == 0 && basis and 3 != 0 && (media.episode == null || basis and 16 != 0) &&
            (media.season == null || basis and 8 != 0) && (basis and 6 != 0 || basis and 16 != 0) &&
            (basis and 512 != 0 || basis and 128 != 0 && basis and 32 != 0) &&
            (cut(file) == null && cut(candidate) == null || basis and 64 != 0)
        return Match(score, basis, conflict, precise)
    }
}
