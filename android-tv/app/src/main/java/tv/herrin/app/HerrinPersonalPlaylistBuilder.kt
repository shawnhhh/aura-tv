package tv.herrin.app

/**
 * Converts preferred personal media matches into the original Herrin episode
 * and line contract. This preserves source alternatives without falsely
 * claiming any 4K/HDR signal was actually decoded.
 */
internal data class HerrinPersonalPlaylist(
    val episodes: List<PlaybackEpisode>,
    val mediaByLine: Map<String, PlaybackMedia>
)

internal object HerrinPersonalPlaylistBuilder {
    fun create(
        options: List<HerrinSourceMovie>,
        resolve: (HerrinSourceMovie) -> PlaybackResult
    ): HerrinPersonalPlaylist = build(options, resolve, stable = false)

    /** Discovery caches must identify the real file, independently of sorting or signed URLs. */
    fun createStable(options: List<HerrinSourceMovie>, resolve: (HerrinSourceMovie) -> PlaybackResult): HerrinPersonalPlaylist =
        build(options, resolve, stable = true)

    private fun build(options: List<HerrinSourceMovie>, resolve: (HerrinSourceMovie) -> PlaybackResult,
        stable: Boolean): HerrinPersonalPlaylist {
        val candidates = if (stable) options else options.take(160)
        val valid = candidates.mapNotNull { item ->
            val playable = resolve(item) as? PlaybackResult.Ready ?: return@mapNotNull null
            item to playable.media
        }.distinctBy { if (stable) "${it.first.sourceId.length}:${it.first.sourceId}|${it.first.film.id}" else it.second.uri }.let { if (stable) it else it.take(150) }
        if (valid.isEmpty()) return HerrinPersonalPlaylist(emptyList(), emptyMap())
        val tv = valid.first().first.mediaType == "tv"
        val groups = if (tv) valid.groupBy {
            val season = it.first.season ?: if (stable) 0 else 1
            val number = it.first.episode ?: if (stable) 0 else 1
            Triple(season, number, if (stable && (it.first.season == null || number == 0))
                it.first.sourceId + ":" + it.first.film.id else "")
        }.toSortedMap(compareBy<Triple<Int, Int, String>> { it.first }.thenBy { it.second }.thenBy { it.third })
        else mapOf(Triple(1, 1, "") to valid)
        val urls = linkedMapOf<String, PlaybackMedia>()
        // Alternate video files are safe for automatic retry only when they
        // belong to the same authorized source and exact HTTP origin/headers.
        // Never replay a NAS/Cloud Authorization header to another provider.
        fun sameOrigin(first: String, second: String): Boolean = runCatching {
            val a = java.net.URI(first)
            val b = java.net.URI(second)
            a.scheme.equals(b.scheme, true) &&
                a.host != null && a.host.equals(b.host, true) && a.port == b.port &&
                a.rawUserInfo == null && b.rawUserInfo == null
        }.getOrDefault(false)
        var count = 0
        val episodes = groups.entries.map { (coordinate, entries) ->
            val ordinal = ++count
            val variants = if (stable) entries else entries.take(12)
            val lines = variants.mapIndexed { index, (offer, media) ->
                val id = if (stable) "personal-file-" + SourceHealthIndex.digest(
                    "${offer.sourceId.length}:${offer.sourceId}|${offer.film.id}").take(32)
                    else "personal-$ordinal-$index"
                val fallbacks = if (stable && media.uri.startsWith("personal-index:")) emptyList() else entries.filter { other ->
                    other.first.sourceId == offer.sourceId &&
                        other.second.headers == media.headers &&
                        other.second.allowHttpRedirects == media.allowHttpRedirects &&
                        sameOrigin(media.uri, other.second.uri) &&
                        other.second.uri != media.uri
                }.map { it.second.uri }.distinct().take(5)
                val safeCandidates = (media.alternateUris.filter {
                    sameOrigin(media.uri, it)
                } + fallbacks).distinct().take(5)
                urls[id] = media.copy(alternateUris = safeCandidates,
                    safeNotFoundFallback = safeCandidates.isNotEmpty())
                val quality = offer.resolutionClaim?.let { if (it >= 2160) "4K" else it.toString() + "p" }
                    ?: "原画"
                val hdr = if (offer.hdrClaim) " HDR（源标称）" else ""
                val display = if (media.uri.startsWith("personal-index:"))
                    "版本 ${index + 1}" + (offer.resolutionClaim?.let { " · $quality" } ?: "")
                    else "个人媒体 · " + quality + hdr
                PlaybackLine(id, display, media.uri,
                    personalConnection = offer.sourceId.removePrefix("personal:").takeIf {
                        offer.sourceId.startsWith("personal:") && media.uri.startsWith("personal-index:")
                    })
            }
            PlaybackEpisode(ordinal,
                if (!tv) "正片" else if (coordinate.second > 0 &&
                    (coordinate.first > 0 || entries.first().first.season == 0))
                    "S" + coordinate.first + "E" + coordinate.second
                else if (coordinate.second > 0) "第${coordinate.second}集"
                else if (stable) "版本 $ordinal"
                else entries.first().first.film.subtitle.ifBlank { entries.first().first.film.title },
                lines)
        }
        return HerrinPersonalPlaylist(episodes, urls)
    }
}
