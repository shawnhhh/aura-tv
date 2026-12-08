package tv.herrin.app

/**
 * A TMDB title can be searched against any user-selected CMS site, including
 * sites imported from more than one warehouse. No new external Spider runtime,
 * plugin or JAR is executed by this source.
 *
 * The resulting source Film retains original cmsVodId and is resolved by the
 * existing TvBoxVodRepository.details / TvBoxCmsPlaybackResolver.
 */
internal class HerrinTvBoxCmsSource(
    internal val site: TvBoxSite,
    private val repo: TvBoxVodRepository,
    private val allowHttp: Boolean
) : HerrinFilmSource {
    override val id: String = "cms:" + (site.apiUrl ?: site.key)
    override val type: HerrinSourceType = HerrinSourceType.TVBOX_CMS

    override suspend fun search(identity: HerrinFilmIdentity): List<HerrinSourceMovie> =
        searchInternal(identity, strict = true)

    /** Keep provider hits even if TMDB metadata differs or media is unavailable. */
    suspend fun searchCandidates(identity: HerrinFilmIdentity): List<HerrinSourceMovie> =
        searchInternal(identity, strict = false)

    private suspend fun searchInternal(identity: HerrinFilmIdentity, strict: Boolean): List<HerrinSourceMovie> {
        val titles = identity.names.map(ArtworkTitle::searchQuery).filter { it.length in 2..120 }
            .distinctBy(ArtworkTitle::normalize).take(3)
        val matches = linkedMapOf<String, HerrinSourceMovie>()
        var completed = 0
        var lastError: SourceCandidateFailure? = null
        for (name in titles) {
            val result = repo.search(site, name, allowHttp)
            if (result is TvBoxVodResult.Error && result.httpCode != null) {
                throw SourceHttpFailure(result.httpCode, result.retryAfterMs)
            }
            if (result !is TvBoxVodResult.Ready) {
                lastError = SourceCandidateFailure(SourceSearchStage.SEARCH, SourceSearchOutcome.ERROR)
                continue
            }
            completed++
            DiscoveryProtocolTrace.record(site.key, "CMS_SEARCH", result.films.size, result.films.size, name)
            for (film in result.films) {
                val categoryType = ArtworkTitle.identify(film).mediaType ?: identity.mediaType
                val entry = HerrinSourceMovie(id, type, film, categoryType,
                    resolutionClaim = HerrinFilmIdentityMatch.resolutionClaim(film.title +
                        " " + film.subtitle),
                    hdrClaim = Regex("""(?i)\b(?:HDR10|HDR|Dolby[ ._-]?Vision|DV)\b""")
                        .containsMatchIn(film.subtitle))
                if (!strict || HerrinFilmIdentityMatch.matches(identity, entry))
                    matches[film.cmsVodId ?: film.id] = entry
            }
            if (matches.values.any { HerrinFilmIdentityMatch.matches(identity, it) }) break
        }
        if (completed == 0 && lastError != null) throw lastError
        val candidates = matches.values
        // Reserve the bounded candidate set for matches first, but retain provider
        // response order in discovery (strict callers still receive ranked results).
        val prioritized = candidates.sortedByDescending { HerrinFilmIdentityMatch.matches(identity, it) }.take(60)
        return if (strict) prioritized else candidates.filter { it in prioritized }
    }

    suspend fun details(movie: HerrinSourceMovie): TvBoxVodDetailResult {
        require(movie.sourceId == id && movie.sourceType == type)
        return repo.details(site, movie.film, allowHttp)
    }

    fun play(film: Film, episode: Int, lineId: String): PlaybackResult =
        TvBoxCmsPlaybackResolver.resolve(film, episode, lineId, allowHttp, site.headers)
}
