package tv.herrin.app

/**
 * Searches only the currently active Spider already explicitly applied by
 * the user. No implicit JAR/JS install, warehouse switching or bootstrap.
 */
internal class HerrinTvBoxSpiderSource(
    internal val site: TvBoxSite,
    private val bridge: TvBoxSpiderBridge,
    private val activate: (suspend () -> Boolean)? = null
) : HerrinFilmSource {
    override val id = "spider:" + site.key
    override val type = HerrinSourceType.TVBOX_SPIDER

    override suspend fun search(identity: HerrinFilmIdentity): List<HerrinSourceMovie> =
        searchInternal(identity, strict = true)

    /** Keep provider hits even if TMDB metadata differs or media is unavailable. */
    suspend fun searchCandidates(identity: HerrinFilmIdentity): List<HerrinSourceMovie> =
        searchInternal(identity, strict = false)

    private suspend fun searchInternal(identity: HerrinFilmIdentity, strict: Boolean): List<HerrinSourceMovie> {
        SpiderDiscoveryTurn.beforeRequest()
        if (activate != null && !activate.invoke())
            throw SourceCandidateFailure(SourceSearchStage.ACTIVATE, SourceSearchOutcome.ACTIVATE_FAILED)
        val found = linkedMapOf<String, HerrinSourceMovie>()
        var completedQueries = 0
        var failedQueries = false
        val queries = identity.names.map(ArtworkTitle::searchQuery).filter { it.trim().length >= 2 }
            .distinctBy(ArtworkTitle::normalize).take(2)
        for (name in queries) {
            SpiderDiscoveryTurn.beforeRequest()
            val search = kotlinx.coroutines.withContext(SpiderRequestBudget(8_000L)) {
                bridge.search(site, name)
            }
            if (search is SpiderResult.Failure) {
                if (search.workerLost) {
                    if (found.isNotEmpty()) break
                    throw SourceCandidateFailure(SourceSearchStage.SEARCH,SourceSearchOutcome.ERROR,workerLost = true)
                }
                failedQueries = true
                continue
            }
            completedQueries++
            val films = (search as? SpiderResult.Ready)?.value.orEmpty()
            for (film in films) {
                val kind = ArtworkTitle.identify(film).mediaType ?: identity.mediaType
                val offered = HerrinSourceMovie(
                    sourceId = id, sourceType = type, film = film,
                    mediaType = kind,
                    resolutionClaim = HerrinFilmIdentityMatch.resolutionClaim(
                        film.title + " " + film.subtitle)
                )
                if (!strict || HerrinFilmIdentityMatch.matches(identity, offered))
                    found[film.spiderVodId ?: film.id] = offered
            }
            if (found.values.any { HerrinSourceRelevance.classify(identity, it) == SourceRelevance.CONFIRMED }) break
        }
        if (completedQueries == 0 && failedQueries)
            throw SourceCandidateFailure(SourceSearchStage.SEARCH, SourceSearchOutcome.ERROR)
        val candidates = found.values
        // Reserve the bounded candidate set for matches first, but retain provider
        // response order in discovery (strict callers still receive ranked results).
        val prioritized = candidates.sortedByDescending { HerrinFilmIdentityMatch.matches(identity, it) }.take(60)
        return if (strict) prioritized else candidates.filter { it in prioritized }
    }

    suspend fun details(movie: HerrinSourceMovie): SpiderResult<Film> {
        require(movie.sourceId == id && movie.sourceType == type)
        return bridge.details(movie.film)
    }
}
