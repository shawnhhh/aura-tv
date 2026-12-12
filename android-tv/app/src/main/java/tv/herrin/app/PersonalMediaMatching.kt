package tv.herrin.app

/** Reuse the TMDB parser's original-title projection and existing exact identity rules. */
internal object PersonalMediaMatching {
    fun canonical(raw: String): String {
        val value = java.text.Normalizer.normalize(raw, java.text.Normalizer.Form.NFKC)
            .replace(Regex("[\\p{Cf}\\p{So}\\uFE0F]"), "")
        return if (android.os.Build.VERSION.SDK_INT >= 29) Simplified.convert(value) else value
    }
    @androidx.annotation.RequiresApi(29)
    private object Simplified {
        private val converter by lazy { android.icu.text.Transliterator.getInstance("Traditional-Simplified") }
        @Synchronized fun convert(value: String): String = converter.transliterate(value)
    }

    fun choose(expected: HerrinFilmIdentity, films: List<Film>, discovery: HerrinTmdbDiscovery): Film? =
        films.filter { film ->
            val identity = discovery.identity(film) ?: return@filter false
            if (expected.year != null && film.year.toIntOrNull() != expected.year) return@filter false
            val aliases = listOfNotNull(film.originalDisplay?.title,
                film.subtitle.takeIf { film.metadataSource == "TMDB" && it.isNotBlank() })
            HerrinFilmIdentityMatch.matches(expected.copy(names = expected.names.map(::canonical)),
                HerrinSourceMovie("tmdb", HerrinSourceType.NAS, film.copy(title = canonical(film.title)), identity.first, titleAliases = aliases.map(::canonical)))
        }.distinctBy(Film::id).singleOrNull()

    /** Auto-imported files without a season/episode hint are not evidence of a movie.
     * Search multi includes films and shows: accept only one unambiguous exact identity
     * across BOTH types, never silently prefer a same-title film over a series.
     */
    fun chooseUnclassified(expected: HerrinFilmIdentity, films: List<Film>, discovery: HerrinTmdbDiscovery): Film? =
        listOfNotNull(
            choose(expected.copy(mediaType = "movie"), films, discovery),
            choose(expected.copy(mediaType = "tv"), films, discovery)
        ).singleOrNull()
    data class Evidence(val type: String, val id: Int, val score: Int, val reason: String,
                        val titleSimilarity: Int = 0, val yearMatch: Boolean = false,
                        val typeMatch: Boolean = false, val supportingNames: Int = 0)
    data class Decision(val film: Film?, val ambiguous: Boolean = false,
                        val evidence: List<Evidence> = emptyList(), val reason: String = "NO_MATCH")

    /** Exact names and official identities outrank fuzzy evidence. Hard conflicts
     * (media type, supplied release year, title digits) are never relaxed. */
    fun decide(names: List<String>, year: Int?, type: String?, candidates: List<Film>,
               discovery: HerrinTmdbDiscovery, allowApproximate: Boolean = true,
               aliases: Map<Pair<String, Int>, List<String>> = emptyMap()): Decision {
        val expected = names.map { ArtworkTitle.normalize(canonical(it)) }
            .filter { it.isNotEmpty() }.distinct()
        val evidence = mutableListOf<Evidence>()
        val eligible = mutableListOf<Pair<Film, Evidence>>()
        for ((identity, entries) in candidates.groupBy(discovery::identity)) {
            val key = identity ?: continue
            val film = entries.firstOrNull { it.year.isNotBlank() } ?: entries.first()
            val yearMatch = year != null && film.year.toIntOrNull() == year
            val typeMatch = type != null && key.first == type
            fun record(score: Int, reason: String, similarity: Int = 0, supporting: Int = 0) {
                val item = Evidence(key.first, key.second, score, reason, similarity, yearMatch, typeMatch, supporting)
                evidence += item
                if (score > 0) eligible += film to item
            }
            if (type != null && !typeMatch) { record(0, "TYPE_CONFLICT"); continue }
            if (year != null && !yearMatch) { record(0, "YEAR_CONFLICT"); continue }
            val official = aliases[key].orEmpty()
            val actual = (entries.flatMap(::filmNames) + official.map { ArtworkTitle.normalize(canonical(it)) })
                .filter(String::isNotBlank).distinct()
            if (actual.any { it in expected }) { record(100, "EXACT_NAME", 100); continue }
            if (official.any { alias -> names.any { officialPrefix(it, alias) } }) {
                record(94, "OFFICIAL_PREFIX"); continue
            }
            if (!allowApproximate) { record(0, "EXACT_ONLY"); continue }
            val pairs = expected.flatMap { a -> actual.mapNotNull { b ->
                val similarity = titleSimilarity(a, b)
                if (similarity > 0) Triple(a, b, similarity) else null
            } }.sortedByDescending { it.third }
            val best = pairs.firstOrNull()
            if (best == null) { record(0, "TITLE_MISMATCH"); continue }
            // Independent evidence must match distinct input and official names.
            // Repeated language results or punctuation variants do not count twice.
            val corroborated = pairs.any { it.first != best.first && it.second != best.second && it.third >= 85 }
            val supported = if (corroborated) 2 else 1
            val dated = yearMatch && typeMatch
            val legacy = dated && (oneLatinEdit(best.first, best.second) || oneHanEdit(best.first, best.second))
            val strong = best.third >= 85 && dated
            val missingContext = best.third >= 90 && corroborated
            if (!legacy && !strong && !missingContext) {
                record(0, "INSUFFICIENT_CONTEXT", best.third, supported)
                continue
            }
            val score = (best.third - 7 + (if (yearMatch) 2 else 0) +
                (if (typeMatch) 2 else 0) + (if (corroborated) 3 else 0)).coerceIn(1, 92)
            record(score, "FUZZY_CORROBORATED", best.third, supported)
        }
        val ranked = eligible.sortedByDescending { it.second.score }
        val first = ranked.firstOrNull() ?: return Decision(null, evidence = evidence)
        val second = ranked.getOrNull(1)
        // Exact matches are never resolved by popularity. Fuzzy alternatives
        // need a meaningful margin; an official prefix retains its own tier.
        val ambiguous = second != null && (first.second.score == second.second.score ||
            (first.second.score < 94 && first.second.score - second.second.score < 8))
        return Decision(if (ambiguous) null else first.first, ambiguous, evidence,
            if (ambiguous) "AMBIGUOUS" else first.second.reason)
    }

    fun bilingualRelease(names: List<String>, films: List<Film>, discovery: HerrinTmdbDiscovery): Decision? {
        fun key(value: String) = ArtworkTitle.normalize(canonical(value))
        val expected = names.map(::key).filter { it.length >= 2 }.toSet()
        fun hasHan(s: String) = s.any { Character.UnicodeScript.of(it.code) == Character.UnicodeScript.HAN }
        val verified = films.filter { film ->
            if (discovery.identity(film)?.first != "tv") return@filter false
            val localized = key(film.title)
            val original = key(film.subtitle)
            localized in expected && original in expected && hasHan(localized) != hasHan(original)
        }.distinctBy(Film::id).singleOrNull() ?: return null
        val id = discovery.identity(verified) ?: return null
        val evidence = Evidence(id.first, id.second, 98, "INDEPENDENT_OFFICIAL_NAMES", 100,
            typeMatch = true, supportingNames = 2)
        return Decision(verified, evidence = listOf(evidence), reason = evidence.reason)
    }

    /** Bounded Levenshtein distance. Do not compare across scripts, erase
     * sequel digits, or accept fuzzy edits on very short titles. */
    internal fun titleSimilarity(a: String, b: String): Int {
        if (a.length !in 4..160 || b.length !in 4..160 ||
            a.filter(Char::isDigit) != b.filter(Char::isDigit)) return 0
        // Normalization removes spaces around Roman sequel labels. Be
        // conservative with a changed Roman tail rather than merge sequels.
        val romanTail = Regex("(?:viii|vii|iii|xii|vi|iv|ix|xi|ii)$")
        if (romanTail.find(a)?.value != romanTail.find(b)?.value) return 0
        fun scripts(value: String) = value.filter(Char::isLetter)
            .map { Character.UnicodeScript.of(it.code) }.toSet()
        val script = scripts(a)
        if (script.isEmpty() || script != scripts(b)) return 0
        val length = maxOf(a.length, b.length)
        val han = script == setOf(Character.UnicodeScript.HAN)
        if (!han && minOf(a.length, b.length) < 8) return 0
        if (a == b) return 100
        val limit = if (han) (length / 5).coerceIn(1, 3) else (length / 7).coerceIn(1, 4)
        if (kotlin.math.abs(a.length - b.length) > limit) return 0
        var previous = IntArray(b.length + 1) { it }
        for (i in a.indices) {
            val current = IntArray(b.length + 1)
            current[0] = i + 1
            for (j in b.indices) current[j + 1] = minOf(
                current[j] + 1, previous[j + 1] + 1, previous[j] + if (a[i] == b[j]) 0 else 1)
            previous = current
        }
        val distance = previous.last()
        if (distance > limit) return 0
        return (length - distance) * 100 / length
    }

    private fun officialPrefix(partial: String, official: String): Boolean {
        fun words(value: String) = Regex("[a-z]+|[0-9]+").findAll(value.lowercase(java.util.Locale.ROOT))
            .map { it.value }.toList()
        if (!partial.matches(Regex("[A-Za-z .:_'-]{15,100}"))) return false
        val expected = words(partial)
        val full = words(official)
        return expected.size >= 3 && full.size > expected.size && full.take(expected.size) == expected &&
            full.drop(expected.size).none { it.toIntOrNull() != null }
    }

    private fun filmNames(film: Film) = listOfNotNull(film.title, film.originalDisplay?.title,
        film.subtitle.takeIf { film.metadataSource == "TMDB" && it.isNotBlank() })
        .map { ArtworkTitle.normalize(canonical(it)) }

    private fun oneLatinEdit(a: String, b: String): Boolean {
        if (minOf(a.length, b.length) < 8 || kotlin.math.abs(a.length - b.length) > 1 ||
            !a.all { it in 'a'..'z' || it in '0'..'9' } || !b.all { it in 'a'..'z' || it in '0'..'9' } ||
            a.filter(Char::isDigit) != b.filter(Char::isDigit)) return false
        val shorter = if (a.length <= b.length) a else b
        val longer = if (a.length <= b.length) b else a
        val first = shorter.indices.firstOrNull { shorter[it] != longer[it] } ?: return a.length != b.length
        return if (a.length == b.length) shorter.substring(first + 1) == longer.substring(first + 1)
            else shorter.substring(first) == longer.substring(first + 1)
    }

    private fun oneHanEdit(a: String, b: String): Boolean {
        if (a.length != b.length || a.length < 4 || a.filter(Char::isDigit) != b.filter(Char::isDigit)) return false
        val differences = a.indices.filter { a[it] != b[it] }
        val index = differences.singleOrNull() ?: return false
        if (a[index] !in '\u3400'..'\u9fff' || b[index] !in '\u3400'..'\u9fff') return false
        return a.length >= 6 || (android.os.Build.VERSION.SDK_INT >= 29 &&
            Pinyin.of(a[index]) == Pinyin.of(b[index]))
    }

    @androidx.annotation.RequiresApi(29)
    private object Pinyin {
        private val converter by lazy { android.icu.text.Transliterator.getInstance("Han-Latin; Latin-ASCII") }
        @Synchronized fun of(value: Char): String = converter.transliterate(value.toString())
    }
}
