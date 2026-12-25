package tv.herrin.app

import java.text.Normalizer

/** Parse lookup evidence without changing the stored remote name or path. */
internal object PersonalFilename {
    private const val HAN_DIGITS = "零〇一二两兩三四五六七八九十百"
    private val pair = Regex("""(?i)(?<![a-z0-9])(?:s|season[ ._-]*)(\d{1,2})[ ._-]*(?:e|episode[ ._-]*)(\d{1,3})(?!\d)""")
    private val ep = Regex("""(?i)(?<![a-z0-9])(?:ep(?:isode)?|e)[ ._-]*(\d{1,3})(?![a-z0-9])""")
    private val cnEpisode = Regex("""第\s*([0-9${HAN_DIGITS}]{1,6})\s*[集话話]""")
    private val romanSeason = Regex("""(?<=[㐀-鿿])\s*([ⅡⅢⅣⅤ]|II|III|IV|V)(?=\s|$)""")
    private val yearSuffix = Regex("""\s*\((?:19|20)\d{2}\)\s*$""")
    private val hanJunk = Regex("""(?<=[㐀-鿿])([a-z])(?=[㐀-鿿])""")
    private val cnSeason = Regex("""第\s*([0-9${HAN_DIGITS}]{1,4})\s*季""")
    private val seasonFolder = Regex("""(?i)(?:season[ ._-]*|s)(\d{1,2})""")
    private val seasonCollection = Regex("""(?:全\s*[0-9$HAN_DIGITS]{1,4}\s*季|[0-9$HAN_DIGITS]{1,4}\s*季\s*全)""")
    private val categoryTag = Regex("""^[\[【](?:[中美英德法日韩港台俄]|国产|國產|欧美|歐美)[剧劇类類]?[\]】]\s*""")
    private val namedSeason = Regex("""(?i)(?:第?\s*([0-9$HAN_DIGITS]{1,4})\s*[季][ ._-]*|(?<![a-z0-9])(?:season[ ._-]*|s)(\d{1,2})(?![a-z0-9]))""")
    private val bracketEpisode = Regex("""(?i)(?:\[| - )(\d{2,3})(?:v\d)?(?=]|[ ._-]|$)""")
    private val special = Regex("""(?i)(?<![a-z0-9])(?:OVA|OAD|SP|Special)[ ._-]*(\d{1,3})(?!\d)""")
    private val year = Regex("""(?<![\p{L}\p{N}])((?:19|20)\d{2})(?![\p{L}\p{N}])""")
    private val disc = Regex("""(?i)(?:^|[ ._-])(?:CD|Disc|Disk)[ ._-]*(\d{1,2})$""")
    private val part = Regex("""(?i)(?:^|[ ._-])Part[ ._-]*(\d{1,2})$""")
    private val containers = Regex("""(?i)BDMV|STREAM|CERTIFICATE|VIDEO_TS|BD[ ._-]*\d+|Extras?|花絮|特典|SPs?|Specials?|OVA|OAD""")
    private val generic = Regex("""(?i)MOV|Movies?|TV(?:[ ._-]*Shows?)?|Series|Anime|Videos?|Media|影视(?:资源)?|影視(?:資源)?|(?:欧美|歐美|国产|國產|华语|華語|高分)?电影|(?:高分)?美剧|影片|电视剧|剧集|英剧|日剧|韩剧|港剧|國劇|国产剧|動漫|动漫|动画|動畫|纪录片|綜藝|综艺""")
    private val genericFile = Regex("""(?i)video|movie|feature|main|正片|影片|视频|影片文件""")
    private val languageOnly = Regex("""(?i)(?:英[语語]|国[语語]|國[语語]|粤[语語]|粵[语語]|日[语語]|韩[语語]|韓[语語]|中文|中英|english|mandarin|cantonese|japanese|korean)(?:[ ._-]*(?:配音|音[轨軌]|audio))?""")
    private val qualityFolder = Regex("""(?i)(?:[ ._-]*(?:4k|[0-9]{3,4}p|uhd|hdr10(?:p|\+)?|hdr|dv|杜比视界|杜比視界|高清|收藏版|原盘|原盤))+[ ._-]*""")
    private val seasonRelease = Regex("""(?i)^[ ._-]*(?:合集|全集|完整版|高[清畫画]|收藏版|中文字幕|杜比[视視]界|[0-9]{3,4}p|4k|hdr10(?:p|\+)?|hdr|dv|bluray|remux|web[ ._-]?dl|[ ._-])*$""")
    private val releaseNoise = Regex("""(?i)(?<![a-z0-9])(?:blu[ ._-]?ray|remux|uhd|sdr|proper|repack|web[ ._-]?rip|dvd[ ._-]?rip|av1|10bit|8bit|ddp?[ .]?\d(?:\.\d)?|flac|truehd|multi|[2-9]audio|biverse|hdr10p)(?![a-z0-9])""")
    private val audioLayout = Regex("""(?i)(?<![a-z0-9])(?:(?:dts[ ._-]*(?:hd[ ._-]*)?)?ma|dts[ ._-]*hd|ddp?|e[ ._-]*ac[ ._-]*3|aac)[ ._-]*[1-9][ ._-][0-9](?![0-9])""")
    private val embeddedSubs = Regex("""(?:内嵌|內嵌)(?:(?:简繁|簡繁|简中|簡中|繁中|双语|雙語|中字|中英|中文字幕|字幕))?""")
    private val bracketNoise = Regex("""(?i)\[[^]]*(?:字幕|sub|rip|web|x26|hevc|4k|1080|2160|[a-f0-9]{8})[^]]*]""")
    private val numeric = Regex("""(?i)(\d{1,3})(?:v\d)?""")
    private val idTag = Regex("""(?i)[\[{](tmdb|imdb)(?:id)?[=:-]((?:tt)?\d{1,10})[\]}]""")
    private val releaseOnly = Regex("""(?i)(?:[ ._\[\]-]*(?:\d{3,4}p|4k|uhd|hdr10(?:p|\+)?|hdr|dv|remux|blu[ ._-]?ray|web[ ._-]?(?:dl|rip)|[2-9]audio|biverse|[hx][ ._-]?26[45]|hevc|av1|10bit|aac|truehd|flac|(?:内嵌|內嵌)(?:中文字幕|双语字幕|雙語字幕|字幕|中字)?|(?:中英|双语|雙語|中文|硬|软|軟)?字幕|中字|[1-9][ ._-][0-9]))+[ ._\[\]-]*""")

    data class NumberedVersion(val workFolder: String, val directory: String, val episode: Int)

    fun validLookupName(value: String): Boolean {
        val name = normalized(value).trim(' ', '-', '[', ']', '(', ')')
        return name.isNotBlank() && !generic.matches(name) && !genericFile.matches(name) &&
            !languageOnly.matches(name) && !containers.matches(name) && !releaseOnly.matches(name) &&
            !qualityFolder.matches(name) && folderSeason(name) == null && !cnEpisode.matches(name) &&
            !seasonCollection.matches(name)
    }

    private val versionFolderQuality = Regex("""(?i)(?:^|[ ._\[\]-])(?:4k|[0-9]{3,4}p|uhd|hdr10(?:p|\+)?|hdr|dv|杜比视界|杜比視界|高[清畫画]|收藏版|原盘|原盤|中文字幕|中字|内嵌)(?:[ ._\[\]-]|$)""")

    /** Pure numbered files in a quality subfolder or versioned work directory are only
     * candidates. The index must independently prove that the same work has the corresponding season. */
    fun numberedVersion(path: String): NumberedVersion? {
        val name = path.substringAfterLast('/')
        val directory = path.substringBeforeLast('/', "")
        val parent = directory.substringBeforeLast('/', "")
        val stem = normalized(name.substringBeforeLast('.'))
        val dirTail = normalized(directory.substringAfterLast('/'))
        val number = numeric.matchEntire(stem)?.groupValues?.get(1)?.toIntOrNull()?.takeIf { it in 1..999 }
            ?: run {
                val stripped = clean(stem)
                numeric.matchEntire(stripped)?.groupValues?.get(1)?.toIntOrNull()?.takeIf { it in 1..999 }
            } ?: return null
        val isQualityDir = qualityFolder.matches(dirTail) || releaseOnly.matches(dirTail) ||
            versionFolderQuality.containsMatchIn(dirTail)
        if (!isQualityDir) return null
        val workRoot = if (parent.isNotBlank() && (qualityFolder.matches(dirTail) || releaseOnly.matches(dirTail))) {
            parent
        } else {
            directory
        }
        val parsed = parse(name, directory)
        if (parsed.episode != null || parsed.season != null || parsed.workPath == null) return null
        return NumberedVersion(workRoot, directory, number)
    }

    internal fun isSeasonFolderName(name: String): Boolean {
        val value = normalized(name)
        return folderSeason(value) != null || titledSeason(value) != null
    }

    internal fun versionWorkTitle(workFolder: String): String =
        ArtworkTitle.normalize(PersonalMediaMatching.canonical(clean(workFolder.substringAfterLast('/'))))

    fun parse(name: String, parentPath: String): PersonalStoragePolicy.Name {
        val raw = normalized(name.substringBeforeLast('.'))
        val parents = parentPath.split('/').map(::normalized).filter(String::isNotBlank)
        val seasonIndex = parents.indexOfLast { folderSeason(it) != null || titledSeason(it) != null }
        val explicitWork = parents.getOrNull(seasonIndex)?.let(::titledSeason)
        val contextSeason = explicitWork?.first ?: parents.getOrNull(seasonIndex)?.let(::folderSeason)
        // Within an explicit season, episode-number and version subfolders
        // are not independent works. Do not apply this to numeric movie titles.
        fun episodeDirectory(value: String): Int? {
            val cleanValue = clean(value)
            return cnEpisode.matchEntire(cleanValue)?.groupValues?.get(1)?.let(::number)
                ?: ep.matchEntire(cleanValue)?.groupValues?.get(1)?.toIntOrNull()
                ?: numeric.matchEntire(cleanValue)?.groupValues?.get(1)?.toIntOrNull()
        }
        val parentIndex = parents.indices.lastOrNull { index ->
            if (contextSeason != null && index > seasonIndex) return@lastOrNull false
            val value = parents[index]
            val episodeChild = contextSeason != null && index > seasonIndex &&
                episodeDirectory(value) != null
            !episodeChild && folderSeason(value) == null && !containers.matches(value) &&
                !generic.matches(value) && !releaseOnly.matches(value) && !qualityFolder.matches(value) &&
                !year.matches(value) && clean(value).isNotBlank()
        } ?: -1
        val contextEpisode = if (contextSeason != null) parents.drop(seasonIndex + 1)
            .mapNotNull(::episodeDirectory).distinct().singleOrNull()?.takeIf { it in 1..999 } else null
        val parent = explicitWork?.second ?: parents.getOrNull(parentIndex).orEmpty()
        val paired = pair.find(raw) ?: Regex("""(?i)(?<![a-z0-9])([1-9]\d?)x(\d{1,3})(?![a-z0-9])""").find(raw)
            ?: Regex("""第\s*(\d{1,2})\s*季\s*(?:第\s*)?(\d{1,3})\s*[集话]""").find(raw)
        val chinese = cnEpisode.find(raw)
        val english = ep.find(raw)
        val extra = special.find(raw)
        val bracket = bracketEpisode.find(raw)?.takeIf {
            parent.isNotBlank() && it.groupValues[1].toInt() !in setOf(480, 576, 720)
        }
        val marker = paired ?: chinese ?: english ?: extra ?: bracket
        // Releases often repeat the same coordinate in two languages. Remove
        // both markers from lookup names while keeping the authoritative pair.
        var stripped = cnEpisode.replace(ep.replace(paired?.let { raw.replaceRange(it.range, " ") } ?: raw, " "), " ")
        if (marker != null && marker == extra) stripped = special.replace(stripped, " ")
        if (marker != null && marker == bracket) stripped = bracketEpisode.replace(stripped, " ")
        val explicitSeason = cnSeason.find(stripped)
        if (explicitSeason != null) stripped = stripped.replaceRange(explicitSeason.range, " ")
        if (marker != null) stripped = stripped.replace(Regex("""^\[[^]]{1,80}]\s*"""), "")
        val numberedRelease = Regex("""^\[[^]]{1,80}]\s+(.+)$""").matchEntire(stripped)
            ?.groupValues?.get(1)?.let(::clean)?.takeIf(numeric::matches)
        val technicalOnly = releaseOnly.matches(stripped) || qualityFolder.matches(stripped)
        val cleaned = if (technicalOnly) "" else numberedRelease ?: clean(stripped)
        val numberedFile = numeric.matchEntire(cleaned)?.groupValues?.get(1)?.toIntOrNull()
        val episode = when (marker) {
            paired -> paired?.groupValues?.get(2)?.toIntOrNull()
            chinese -> chinese?.groupValues?.get(1)?.let(::number)
            else -> marker?.groupValues?.get(1)?.toIntOrNull()
        } ?: numberedFile?.takeIf { contextSeason != null && parent.isNotBlank() }
            ?: contextEpisode?.takeIf { parent.isNotBlank() &&
                (releaseOnly.matches(stripped) || qualityFolder.matches(stripped) || genericFile.matches(cleaned)) }
        val contextualFile = numberedFile != null && parent.isNotBlank() && parent.any(Char::isLetter)
        val season = paired?.groupValues?.get(1)?.toIntOrNull()
            ?: explicitSeason?.groupValues?.get(1)?.let(::number)
            ?: romanSeason.find(stripped)?.groupValues?.get(1)?.let { romanValue(it) }
            ?: 0.takeIf { extra != null || parents.any { it.matches(Regex("(?i)SPs?|Specials?|OVA|OAD|特典")) } }
            ?: contextSeason ?: if (episode != null) 1 else null
        val parentTitle = clean(parent)
        val episodeOnly = marker?.let { raw.take(it.range.first).trim(' ', '.', '_', '-').isEmpty() } == true
        // A named season under a work directory gives numbered files and
        // translated release titles the same work context. A season folder
        // directly under a category has no such authority.
        val seasonWork = episode != null && (explicitWork != null || parents.getOrNull(parentIndex + 1)?.let(::folderSeason) != null) &&
            parentTitle.any(Char::isLetter) &&
            (cleaned.isBlank() || numberedFile != null || genericFile.matches(cleaned) || releaseOnly.matches(stripped) || qualityFolder.matches(stripped) || ArtworkTitle.normalize(parentTitle) == ArtworkTitle.normalize(cleaned) ||
                scripts(parentTitle).intersect(scripts(cleaned)).isEmpty() ||
                // When the coordinate starts the filename, its suffix is an episode title.
                marker?.range?.first == 0) &&
            (findYear(parent) == null || findYear(stripped) == null || findYear(parent) == findYear(stripped))
        val directoryEvidence = parentTitle.isNotBlank() && (seasonWork || episodeOnly || contextualFile ||
            episode != null && (contextSeason != null && numeric.matches(cleaned) || cleaned.isBlank()) ||
            releaseOnly.matches(stripped) || qualityFolder.matches(stripped) ||
            genericFile.matches(cleaned) && episode == null ||
            parents.any { it.equals("BDMV", true) } && raw.matches(Regex("""\d{5}""")))
        val seriesPrefix = paired?.let { clean(raw.take(it.range.first)) }
            ?.takeIf { it.length >= 2 && it.any(Char::isLetter) && !releaseOnly.matches(it) }
        val fileTitle = if (directoryEvidence) parentTitle else seriesPrefix ?: cleaned
        val segment = disc.find(fileTitle)
        // “Part 2” can be a distinct movie. Only reinterpret it as a file
        // segment if the nearby work directory independently names the base.
        val confirmedPart = part.find(fileTitle)?.takeIf {
            parentTitle.isNotBlank() && ArtworkTitle.normalize(fileTitle.take(it.range.first)) == ArtworkTitle.normalize(parentTitle)
        }
        val suffix = segment ?: confirmedPart
        val seasonTitle = if (season != null) clean(fileTitle.replace(romanSeason, "")
            .replace(Regex("""(?i)\s+part\s+\d{1,2}$"""), "")) else fileTitle
        val title = (suffix?.let { fileTitle.take(it.range.first).trim() } ?: seasonTitle)
            .ifBlank { raw.takeUnless { technicalOnly || episodeOnly }.orEmpty() }
        val sourcePrefix = marker?.let { clean(raw.take(it.range.first)) }
            ?.takeIf { it.length >= 2 && it.any(Char::isLetter) && !generic.matches(it) }
        val variants = (listOfNotNull(sourcePrefix) + title.split(Regex("""\s*[|／/]\s*|\s+[-–—]\s+""")) +
            listOfNotNull(cleaned.takeIf { seasonWork && numberedFile == null && sourcePrefix == null },
                parentTitle.takeIf { parentTitle != title && parentTitle.any(Char::isLetter) &&
                    (season != null || scripts(parentTitle).intersect(scripts(title)).isEmpty()) }))
            .filter { it.length >= 2 && it.any(Char::isLetter) }
            .filter { it != title }.distinct().take(4)
        val seriesYear = if (season != null) {
            // A standalone season folder under "Work (2021)" supplies the
            // premiere year. A named season "(2024)" does not.
            val namedWork = parent.takeIf { seasonWork && explicitWork == null && seasonIndex > parentIndex }
            val ancestor = parents.take(parentIndex.coerceAtLeast(0))
                .lastOrNull { clean(it) == title && titledSeason(it) == null }
            namedWork?.let(::findYear) ?: ancestor?.let(::findYear)
        } else null
        val trustedParent = directoryEvidence || ArtworkTitle.normalize(title) == ArtworkTitle.normalize(parentTitle)
        val releaseYear = findYear(if (directoryEvidence) parent else stripped)
            ?: findYear(parent).takeIf { trustedParent }
            ?: parents.lastOrNull { year.matches(it) }?.toIntOrNull()?.takeIf { directoryEvidence }
        val sameWorkDirectory = directoryEvidence || parentTitle.isNotBlank() &&
            ArtworkTitle.normalize(title) == ArtworkTitle.normalize(parentTitle) &&
            (episode != null || releaseYear != null)
        val tags = (listOf(raw) + listOf(parent).filter { trustedParent })
            .flatMap { idTag.findAll(it).toList() }
        val tmdb = tags.filter { it.groupValues[1].equals("tmdb", true) }
            .mapNotNull { it.groupValues[2].toIntOrNull()?.takeIf { id -> id > 0 } }.distinct().singleOrNull()
        val imdb = tags.filter { it.groupValues[1].equals("imdb", true) }
            .map { it.groupValues[2].lowercase() }.filter { it.matches(Regex("""tt\d{7,10}""")) }
            .distinct().singleOrNull()
        val workPath = when {
            seasonWork && explicitWork == null -> parents.take(parentIndex + 1).joinToString("/")
            seasonWork -> parents.take(seasonIndex).plus(PersonalMediaMatching.canonical(parentTitle)).joinToString("/")
            sameWorkDirectory -> parents.take(parentIndex + 1).joinToString("/")
            episode != null && contextSeason == null && title.any(Char::isLetter) ->
                parents.plus(PersonalMediaMatching.canonical(title)).joinToString("/")
            else -> null
        }
        return PersonalStoragePolicy.Name(title, releaseYear, season, episode?.takeIf { it in 1..999 },
            variants.filter { it != title }, suffix?.groupValues?.get(1)?.toIntOrNull(),
            workPath,
            tmdb, imdb, seriesYear)
    }

    private fun normalized(value: String): String {
        val text = Normalizer.normalize(value, Normalizer.Form.NFKC).replace(Regex("""[\p{Cf}\p{So}\uFE0F]"""), "").trim()
        val runs = hanJunk.findAll(text).toList()
        // Remove only repeated identical one-letter insertions between Han characters.
        // Real mixed titles such as 头文字D and 机器人总动员 remain intact.
        return if (runs.size >= 3 && runs.map { it.value }.distinct().size == 1) text.replace(hanJunk, "") else text
    }

    private fun romanValue(mark: String): Int? = when (mark) {
        "Ⅱ", "II" -> 2
        "Ⅲ", "III" -> 3
        "Ⅳ", "IV" -> 4
        "Ⅴ", "V" -> 5
        else -> null
    }

    private fun titledSeason(value: String): Pair<Int, String>? {
        val whole = value.replace(yearSuffix, "")
        val mark = namedSeason.find(whole) ?: romanSeason.find(whole)?.let { return romanValue(it.groupValues[1])
            ?.let { season -> season to whole.replaceRange(it.range, " ").replace(Regex("""(?i)\s+part\s+\d+$"""), "").trim() } }
            ?: return null
        if (!isSeasonRelease(whole.substring(mark.range.last + 1))) return null
        val name = value.substring(0, mark.range.first).replace(Regex("""^\[[^]]{1,80}]\s*"""), "").trim()
        if (name.none(Char::isLetter) || generic.matches(name)) return null
        val season = (mark.groupValues[2].toIntOrNull() ?: number(mark.groupValues[1]))
            ?.takeIf { it in 0..99 } ?: return null
        return season to name
    }

    private fun scripts(title: String): Set<Character.UnicodeScript> = title.asSequence()
        .filter(Char::isLetter).map { Character.UnicodeScript.of(it.code) }.toSet()

    private fun isSeasonRelease(value: String): Boolean =
        seasonRelease.matches(value) || releaseOnly.matches(value)

    private fun folderSeason(value: String): Int? {
        val candidate = value.trimStart('[', ' ', '-', '_')
        val match = seasonFolder.find(candidate)?.takeIf { it.range.first == 0 }
            ?: cnSeason.find(candidate)?.takeIf { it.range.first == 0 } ?: return null
        val tail = candidate.substring(match.range.last + 1).trim(' ', '[', ']', '-', '_')
        return number(match.groupValues[1])?.takeIf { it in 0..99 && isSeasonRelease(tail) }
    }

    private fun clean(value: String): String {
        val plain = value.replace(categoryTag, "").replace(seasonCollection, " ")
            .replace(Regex("""\[\s*]"""), " ")
            .replace(Regex("""(?i)\s+HDR(?:10P?(?:\+)?)?\s*&\s*DV\s*$"""), " ").replace(idTag, " ").replace(bracketNoise, " ").replace(audioLayout, " ").replace(releaseNoise, " ")
            .replace(embeddedSubs, " ")
            .replace(Regex("""(?i)(?:4k|uhd)?(?:杜比视界|杜比視界|收藏版|原盘|原盤|高清|中文字幕|全集|完整版)$"""), "")
        val release = year.findAll(plain).lastOrNull {
            it.range.first > 0 && plain.take(it.range.first).any(Char::isLetter) &&
                it.groupValues[1].toInt() <= java.time.Year.now().value + 1
        }
        // ArtworkTitle also handles isolated resolution/codec/language markers.
        return ArtworkTitle.searchQuery(release?.let { plain.replaceRange(it.range, " ") } ?: plain)
            .trim(' ', '-', '[', ']', '(', ')')
    }

    private fun findYear(value: String): Int? = year.findAll(value).lastOrNull {
        it.range.first > 0 && value.take(it.range.first).any(Char::isLetter)
    }?.groupValues?.get(1)?.toIntOrNull()?.takeIf { it <= java.time.Year.now().value + 1 }

    private fun number(raw: String): Int? {
        raw.toIntOrNull()?.let { return it }
        val digits = mapOf('零' to 0, '〇' to 0, '一' to 1, '二' to 2, '两' to 2, '兩' to 2,
            '三' to 3, '四' to 4, '五' to 5, '六' to 6, '七' to 7, '八' to 8, '九' to 9)
        var total = 0
        var digit = 0
        for (c in raw) when (c) {
            '十', '百' -> {
                total += (if (digit == 0) 1 else digit) * if (c == '十') 10 else 100
                digit = 0
            }
            else -> digit = digits[c] ?: return null
        }
        return total + digit
    }
}
