package tv.herrin.app

/** A new user selection reacquires a provider result; an old signed Film is never re-signed or replayed. */
internal suspend fun refreshSpiderSelection(original:Film,config:TvBoxConfig.Single?,bridge:TvBoxSpiderBridge,
    allowed:(TvBoxSite)->Boolean):Film? {
    val origin=original.spiderOrigin?:return null
    val site=config?.sites?.firstOrNull{it.key==origin.site &&allowed(it)}?:return null
    val runtime=site.jar?:config.spiderJar?:site.scriptApi.orEmpty()
    if(SpiderRuntimeCompat.sessionKey(runtime,site)!=origin.runtime)return null
    // Local selection identity only: no TMDB request or inferred playback authority.
    val request=HerrinFilmIdentity(original.tmdbTvId?.takeIf { it > 0 },
        ArtworkTitle.identify(original).mediaType?:if(original.category=="剧集")"tv" else "movie",
        listOf(original.originalDisplay?.title.orEmpty(),original.title,original.subtitle).filter(String::isNotBlank),original.year.toIntOrNull())
    val warmup = SpiderRuntimeCompat.constructorSibling(site, config, config.sites.filter(allowed))
    if (bridge.browse(site, config, searchOnly = true, constructorWarmup = warmup) !is SpiderResult.Ready) return null
    val fresh = refreshedVod(original.spiderVodId, { failure ->
        RuntimeDiagnostics.record("PLAYBACK", "SELECTION_SEARCH_FAILED",
            "WORKER_LOST" to if (failure.workerLost) 1L else 0L, level = "WARN")
    }) { HerrinTvBoxSpiderSource(site, bridge).search(request) } ?: return null
    val detail=(bridge.details(fresh.film) as? SpiderResult.Ready)?.value?:return null
    return detail.takeIf{HerrinFilmIdentityMatch.matches(request,fresh.copy(film=it))}
}

// Failure during foreground renewal is an unavailable selection. Never
// replay a stale proof or turn cancellation into another network request.
internal suspend fun refreshedVod(id: String?, failed: (SourceCandidateFailure) -> Unit,
                                  search: suspend () -> List<HerrinSourceMovie>): HerrinSourceMovie? {
    if (id.isNullOrBlank()) return null
    return try {
        search().singleOrNull { it.film.spiderVodId == id }
    } catch (failure: SourceCandidateFailure) {
        failed(failure)
        null
    }
}

/** Check the selected release as well as the route index after reauthorization.
 * A refreshed expiring URI and its new signed proof may legitimately differ. */
internal fun sameSpiderSelection(old: Film, fresh: Film, episode: Int, line: String): Boolean {
    val origin = old.spiderOrigin ?: return false
    if (old.spiderVodId.isNullOrBlank() || old.spiderVodId != fresh.spiderVodId ||
        origin.site != fresh.spiderOrigin?.site || origin.runtime != fresh.spiderOrigin.runtime) return false
    fun pick(film: Film) = film.playbackEpisodes.singleOrNull { it.number == episode }?.let { item ->
        item.lines.singleOrNull { it.id == line }?.let { it.title to (it.episodeTitle ?: item.title) }
    }
    val selected = pick(fresh) ?: return false
    return old.playbackEpisodes.isEmpty() || selected == pick(old)
}
