package tv.herrin.app

/** Selection metadata only. The existing indexed playback effect reopens the saved connection. */
internal object PersonalMediaPlaybackEntry {
    private val fileId = Regex("[a-f0-9]{64}")
    data class Route(val file: String, val connection: String?)

    /** The current indexed line owns the file. Catalog IDs and displayed
     * episode numbers cannot stand in for a file, and external lines lack this proof. */
    fun route(line: PlaybackLine?, boundMedia: PlaybackMedia?): Route? {
        val indexed = line?.takeIf {
            it.personalConnection != null || it.id == "personal-file:" + it.uri.removePrefix("personal-index:")
        }?.uri
        val bound = boundMedia?.uri?.takeIf { it.startsWith("personal-index:") }
        if (bound != null && indexed?.startsWith("personal-index:") == true && bound != indexed) return null
        val uri = bound ?: indexed ?: return null
        if (!uri.startsWith("personal-index:")) return null
        val id = uri.removePrefix("personal-index:").takeIf(fileId::matches) ?: return null
        return Route(id, line?.personalConnection)
    }

    /** Unmatched work still uses the standard detail node selector. Access is
     * checked by PersonalLibrary when the user elects to play a file. */
    fun snapshot(film: Film, names: Map<String, String>): HerrinSourceDiscovery.Snapshot? {
        if (names.isEmpty() || !film.id.startsWith("personal-") && film.indexedTmdbKey != film.id) return null
        val hits = names.mapNotNull { (connection, name) ->
            val episodes = film.playbackEpisodes.mapNotNull { episode ->
                val lines = episode.lines.filter { it.personalConnection == connection && it.uri.startsWith("personal-index:") }
                if (lines.isEmpty()) null else episode.copy(lines = lines)
            }
            if (episodes.isEmpty()) return@mapNotNull null
            val node = HerrinSourceDiscovery.Node(connection, name, HerrinSourceType.NAS,
                search = { emptyList() }, details = { HerrinSourceDiscovery.Detail(it.film) }, bundledPersonalLayout = true)
            val movie = HerrinSourceMovie(connection, node.type, film.copy(playbackEpisodes = episodes),
                if (episodes.any { SeasonEpisodes.explicitEpisode(it.title, allowSpecials = true) != null }) "tv" else "movie")
            HerrinSourceDiscovery.Hit(film.id + ":" + connection, node, movie,
                episodes.map { episode -> HerrinSourceDiscovery.EpisodeLayout(episode.number, episode.title,
                    episode.lines.map { it.id to it.title }) })
        }
        if (hits.isEmpty()) return null
        return HerrinSourceDiscovery.Snapshot(film.id, hits.size,
            outcomes = hits.associate { it.node.id to HerrinSourceDiscovery.Outcome.FOUND }, hits = hits,
            routes = hits.flatMap { hit ->
                hit.episodes.flatMap { it.lines }.distinctBy { it.first }.map {
                    HerrinSourceDiscovery.Route(hit.node.id, hit.key, it.first)
                }
            }, detailed = hits.mapTo(hashSetOf()) { it.key })
    }

    /** Keep indexed playback available while the network plan publishes partial results. */
    fun combine(indexed: HerrinSourceDiscovery.Snapshot?, discovered: HerrinSourceDiscovery.Snapshot?,
                selected: String?): HerrinSourceDiscovery.Snapshot? {
        if (indexed == null || discovered == null) return discovered ?: indexed
        val selectedDiscoveryConnection = discovered.readyHit(selected)?.node?.takeIf { it.bundledPersonalLayout }
            ?.id?.removePrefix("personal:")
        val retained = indexed.readyHits.filter { it.node.id != selectedDiscoveryConnection }
        if (retained.isEmpty()) return discovered
        val keys = retained.mapTo(hashSetOf()) { it.key }
        val connections = retained.mapTo(hashSetOf()) { it.node.id }
        val hidden = discovered.hits.asSequence().filter {
            it.node.bundledPersonalLayout && it.node.id.removePrefix("personal:") in connections
        }.map { it.key }.toSet()
        return discovered.copy(
            hits = retained + discovered.hits.filterNot { it.key in hidden },
            routes = indexed.routes.filter { it.hitKey in keys } + discovered.routes.filterNot { it.hitKey in hidden },
            detailed = (discovered.detailed - hidden) + keys
        )
    }

    data class Selection(val film: Film, val episode: Int, val line: String)
    fun from(item: Film): Selection? {
        if (!item.id.startsWith("personal-index:")) return null
        val file = item.id.removePrefix("personal-index:").takeIf(String::isNotBlank) ?: return null
        val first = HerrinPlaybackEntry.firstPlayable(item) ?: return null
        val selected = item.playbackEpisodes.firstOrNull { it.number == first.first }
            ?.lines?.firstOrNull { it.id == first.second } ?: return null
        val selectedFile = selected.id.takeIf { it.startsWith("personal-file:") }
            ?.removePrefix("personal-file:")?.takeIf(String::isNotBlank) ?: return null
        if (selected.uri != "personal-index:$selectedFile") return null
        return Selection(item.copy(id = "personal-$file", cmsVodId = null, spiderVodId = null, spiderOrigin = null),
            first.first, first.second)
    }
}
