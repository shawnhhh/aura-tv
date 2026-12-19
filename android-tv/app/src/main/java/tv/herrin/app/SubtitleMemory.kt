package tv.herrin.app

import android.content.Context
import androidx.media3.common.Player
import java.io.File

/** Only the user's channel choice crosses episodes. Files and timing never do. */
internal class SubtitleMemory(context: Context, media: PlaybackMedia) {
    private val prefs = context.getSharedPreferences("subtitle-choices", Context.MODE_PRIVATE)
    private val channel = media.subtitleChannel
    private val episode = SubtitleKey.digest(channel, media.subtitleScope,
        media.subtitleSeason.toString(), media.subtitleEpisode.toString())
    private val enabled = channel.isNotBlank() && media.subtitleScope.isNotBlank()

    data class Native(val kind: String, val identity: String, val track: String) {
        fun value() = "track|$kind|$identity"
    }

    enum class Reason { SAVED, FAMILY, TITLE, EMPTY, LANGUAGE, GROUP, UNCONFIRMED, CONFLICT }
    data class Decision(val candidate: OnlineSubtitleCandidate?, val reason: Reason, val count: Int,
                        val languageCount: Int, val groupCount: Int, val familyCount: Int)

    data class Online(val provider: String, val language: String, val group: String, val family: String = "") {
        // The four-field key remains compatible with 0.4.75 episode caches.
        fun base() = "online|$provider|$language|$group"
        fun value() = if (family.isBlank()) base() else base() + "|" + family

        fun match(release: SubtitleRelease, items: List<OnlineSubtitleCandidate>, last: String?) =
            decide(release,items,last).candidate

        fun decide(release: SubtitleRelease, items: List<OnlineSubtitleCandidate>, last: String?): Decision {
            val episodes = items.filter {
                it.id.startsWith("$provider:") && it.markers().matches(release.season, release.episode)
            }
            fun evaluateLanguage(langFilter: (String) -> Boolean): Decision {
                val languages = episodes.filter { langFilter(it.language) }
                val groups = languages.filter { group.isEmpty() || group == SubtitleMatching.groupKey(it.title) }
                val evaluated = groups.map { it to SubtitleMatching.evaluate(release, it) }
                val same = evaluated.filter { (candidate, _) ->
                    release.episode != null && family.isNotBlank() && family == candidate.family()
                }
                fun decision(reason: Reason, item: OnlineSubtitleCandidate? = null) =
                    Decision(item, reason, episodes.size, languages.size, groups.size, same.size)
                if (last != null) languages.firstOrNull { SubtitleKey.digest(it.id) == last }?.let {
                    return decision(Reason.SAVED, it)
                }
                same.filter { (it.second.conflicts and SubtitleMatching.CONFLICT_WRONG_SHOW.inv()) == 0 }
                    .maxByOrNull { it.second.score }?.let {
                        return decision(Reason.FAMILY, it.first)
                    }
                // No release template in 0.4.75. An explicit title or TMDB identity
                // can still confirm a non-conflicting episode on the saved service.
                evaluated.filter { (_, result) ->
                    result.precise || release.episode != null && result.evidence and 3 != 0 &&
                        result.conflicts == 0 && language != "und"
                }.maxByOrNull { it.second.score }?.let { return decision(Reason.TITLE, it.first) }
                return decision(when {
                    episodes.isEmpty() -> Reason.EMPTY
                    languages.isEmpty() -> Reason.LANGUAGE
                    groups.isEmpty() -> Reason.GROUP
                    evaluated.all { it.second.conflicts != 0 } -> Reason.CONFLICT
                    else -> Reason.UNCONFIRMED
                })
            }
            val exact = evaluateLanguage { it == language }
            if (exact.candidate != null) return exact
            // If user picked a Chinese subtitle (zh or zh-en) and the next episode from the same
            // provider uses the complementary Chinese tag (e.g. zh instead of zh-en), accept a
            // confirmed FAMILY/TITLE match on that same provider while never crossing to en/und.
            if (language == "zh-en" || language == "zh") {
                val complementary = if (language == "zh-en") "zh" else "zh-en"
                val fallback = evaluateLanguage { it == complementary }
                if (fallback.candidate != null) return fallback
            }
            return exact
        }
    }

    data class Cached(val name: String, val content: String, val id: String, val offsetKey: String) {
        fun value() = "$name|$content|$id|$offsetKey"
    }
    data class Choice(val off: Boolean = false, val native: Native? = null, val online: Online? = null,
                      val cached: Cached? = null)

    fun read(): Choice? {
        if (!enabled) return null
        val flag = prefs.getString(channel,null) ?: return null
        if (flag == "off") return Choice(off = true)
        val fields = flag.split('|')
        val base = if (fields.first() == "online") fields.take(4).joinToString("|") else flag
        val exact = prefs.getString(episode,null)?.takeIf { it.startsWith("$base|") }
            ?.removePrefix("$base|")?.split('|')
        if (fields.size == 3 && fields.first() == "track")
            return Choice(native = Native(fields[1], fields[2], exact?.singleOrNull().orEmpty()))
        if (fields.size !in 4..5 || fields.first() != "online" || fields[1] !in providers) return null
        val family = fields.getOrNull(4)?.takeIf(hex::matches).orEmpty()
        val file = exact?.takeIf { it.size == 4 && cacheName.matches(it[0]) && it.drop(1).all(hex::matches) }
            ?.let { Cached(it[0],it[1],it[2],it[3]) }
        return Choice(online = Online(fields[1],fields[2],fields[3],family), cached = file)
    }

    fun saveNative(value: Native?) = save(value?.value() ?: "off", value?.track)
    fun saveOnline(candidate: OnlineSubtitleCandidate, file: File, content: String, offsetKey: String,
                   restoring: Online? = null) {
        val provider = candidate.id.substringBefore(':')
        if (provider !in providers || !cacheName.matches(file.name) ||
            !candidate.language.matches(Regex("[a-z]{2,3}(-[a-z]{2,4})?"))) return
        val family = candidate.family()
        // When a release family signature exists, avoid hard-locking a brittle release-group tag
        // so sibling episodes from the same series/channel without an identical -Group suffix still match.
        val groupKey = if (family.isNotEmpty()) "" else SubtitleMatching.groupKey(candidate.title)
        val pref = restoring?.takeIf { it.family.isNotEmpty() } ?:
            Online(provider, candidate.language, groupKey, family)
        save(pref.value(), Cached(file.name, content, SubtitleKey.digest(candidate.id), offsetKey).value(), pref.base())
    }

    private fun save(flag: String, detail: String?, base: String = flag) {
        if (!enabled) return
        val editor = prefs.edit().putString(channel,flag)
        if (detail != null) editor.putString(episode,"$base|$detail") else editor.remove(episode)
        val keys = prefs.getString("recent",null).orEmpty().split(',').filter { it.isNotEmpty() }
        val recent = (listOf(channel,episode) + keys).distinct()
        recent.drop(384).forEach { editor.remove(it) }
        editor.putString("recent",recent.take(384).joinToString(",")).apply()
    }

    companion object {
        private val providers = setOf("xl","sc")
        private val hex = Regex("[0-9a-f]{64}")
        private val cacheName = Regex("[0-9a-f]{20}\\.(srt|ass|ssa|vtt)")

        fun descriptor(media: PlaybackMedia, player: Player, option: PlaybackTransport.Option): Native {
            val format = player.currentTracks.groups[option.groupIndex].getTrackFormat(option.trackIndex)
            val sub = media.subtitles.firstOrNull { HerrinPlaybackAdapter.externalSubtitleTrackId(it.uri) == option.trackId }
            val kind = SubtitleKey.digest(if (sub == null) "embedded" else "external",
                (sub?.language ?: format.language).orEmpty().lowercase(),format.roleFlags.toString())
            val label = sub?.title ?: format.label.orEmpty()
            val identity = SubtitleKey.digest(kind,label.trim().lowercase(),format.sampleMimeType.orEmpty())
            val track = SubtitleKey.digest(identity,if (sub == null) format.id.orEmpty()
                else runCatching { java.net.URI(sub.uri).path }.getOrNull().orEmpty())
            return Native(kind,identity,track)
        }

        fun <T> find(wanted: Native, tracks: List<Pair<T,Native>>): T? {
            val same = tracks.filter { it.second.kind == wanted.kind }
            return (same.singleOrNull { it.second.track == wanted.track }
                ?: same.singleOrNull { it.second.identity == wanted.identity }
                ?: same.singleOrNull())?.first
        }
    }
}
