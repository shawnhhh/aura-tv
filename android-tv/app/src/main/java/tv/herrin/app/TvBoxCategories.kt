package tv.herrin.app

/** Map third-party TVBox category names to HERRIN's fixed top-level tabs. */
internal object TvBoxCategories {
    private val generic = setOf("", "null", "未知", "其他", "其它", "综合影视", "全部", "综合", "网盘", "云盘")
    fun missing(raw: String): Boolean = raw.trim().lowercase() in generic

    fun offerType(film: Film, requested: String): String {
        if (!film.providerCategoryMissing) {
            if (film.category == "纪录片" && requested == "tv" &&
                (film.episodes > 1 || film.playbackEpisodes.size > 1 ||
                    film.playbackEpisodes.isEmpty() ||
                    HerrinFilmIdentityMatch.hasTrailingSeason(film.title))) {
                return "tv"
            }
            return ArtworkTitle.identify(film).mediaType ?: requested
        }
        if (HerrinFilmIdentityMatch.hasTrailingSeason(film.title)) return "tv"
        return requested
    }

    /** Do not let a category-less search result hide a contradictory detail.
     * Source VOD identity, year and explicit series metadata remain binding. */
    fun checkedDetail(identity: HerrinFilmIdentity, offer: HerrinSourceMovie, film: Film): HerrinSourceDiscovery.Detail {
        if (offer.film.providerCategoryMissing && !HerrinFilmIdentityMatch.matches(identity,
                offer.copy(film = film, mediaType = offerType(film, identity.mediaType))))
            throw SourceCandidateFailure(SourceSearchStage.DETAILS, SourceSearchOutcome.NO_MATCH)
        return HerrinSourceDiscovery.Detail(film)
    }

    fun topLevel(raw: String): String {
        val name = raw.trim().lowercase()
        return when {
            listOf("纪录", "纪录片", "documentary").any { it in name } -> "纪录片"
            listOf("综艺", "真人秀", "脱口秀", "variety", "reality").any { it in name } -> "综艺"
            listOf("动漫", "动画", "卡通", "番剧", "anime", "animation").any { it in name } -> "动漫"
            listOf("电视剧", "连续剧", "剧集", "短剧", "国产剧", "欧美剧", "港台剧", "香港剧", "台湾剧", "海外剧", "美剧", "韩剧", "日剧", "泰剧", "tv series", "drama").any { it in name } -> "剧集"
            else -> "电影"
        }
    }
}
