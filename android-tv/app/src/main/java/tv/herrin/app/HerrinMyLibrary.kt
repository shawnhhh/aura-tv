package tv.herrin.app

/**
 * A personal rail over the currently authorized catalog. Never persists
 * credentials or exposes movies that are not present in the active catalog.
 * Unfinished watches come first, followed by favorites in their saved order.
 */
internal object HerrinMyLibrary {
    data class Shelf(val id: String, val title: String, val films: List<Film>)

    fun combine(recent: List<Film>, favorites: List<Film>): List<Film> =
        (recent + favorites).distinctBy(Film::id)

    fun shelves(recent: List<Film>, favorites: List<Film>, library: List<Film>, favoriteIds: Set<String>): List<Shelf> {
        val aliases = buildMap {
            for (work in library) {
                put(work.id, work)
                work.indexedAliases.filter(String::isNotBlank).forEach { alias ->
                    put(alias, work)
                    if (alias.startsWith("personal-index:")) put(alias.replace("personal-index:", "personal-"), work)
                }
                put("personal-" + work.id.removePrefix("personal-index:"), work)
                for (line in work.playbackEpisodes.flatMap { it.lines }) {
                    put(line.uri, work)
                    put("personal-" + line.id.removePrefix("personal-file:"), work)
                }
            }
        }
        fun project(film: Film): Film? = aliases[film.id] ?: film.takeUnless { it.id.startsWith("personal-") }
        val history = recent.mapNotNull(::project).distinctBy(Film::id)
        val saved = (favorites.mapNotNull(::project) + favoriteIds.mapNotNull(aliases::get)).distinctBy(Film::id)
        val catalog = library.groupBy { it.category }
        return (listOf(Shelf("history", "继续观看", history), Shelf("favorites", "我的收藏", saved)) +
            listOf("电影", "剧集", "动漫", "综艺", "纪录片", "其他").map { category ->
                Shelf(category, category, catalog[category].orEmpty())
            }).filter { it.films.isNotEmpty() }
    }
}
