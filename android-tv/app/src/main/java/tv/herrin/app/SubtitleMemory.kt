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

    data class Online(val provider: String, val language: String, val group: String) {
        fun value() = "online|$provider|$language|$group"

        fun match(release: SubtitleRelease, items: List<OnlineSubtitleCandidate>, last: String?): OnlineSubtitleCandidate? {
            val candidates = items.filter { candidate ->
                candidate.id.startsWith("$provider:") && language == candidate.language &&
                    candidate.markers().matches(release.season,release.episode)
            }
            candidates.firstOrNull { last != null && SubtitleKey.digest(it.id) == last }?.let { return it }
            // A movie without the saved ID requires strong edition evidence.
            // An episode needs explicit coordinates and title/ID with no conflicting evidence.
            return candidates.filter { candidate ->
                val result = SubtitleMatching.evaluate(release,candidate)
                val sameGroup = group.isEmpty() || group == SubtitleMatching.groupKey(candidate.title)
                sameGroup && (result.precise || release.episode != null && result.evidence and 3 != 0 &&
                    result.conflicts == 0 && language != "und")
            }.maxByOrNull { SubtitleMatching.evaluate(release,it).score }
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
        val exact = prefs.getString(episode,null)?.takeIf { it.startsWith("$flag|") }
            ?.removePrefix("$flag|")?.split('|')
        if (fields.size == 3 && fields.first() == "track")
            return Choice(native = Native(fields[1], fields[2], exact?.singleOrNull().orEmpty()))
        if (fields.size != 4 || fields.first() != "online" || fields[1] !in providers) return null
        val file = exact?.takeIf { it.size == 4 && cacheName.matches(it[0]) && it.drop(1).all(hex::matches) }
            ?.let { Cached(it[0],it[1],it[2],it[3]) }
        return Choice(online = Online(fields[1],fields[2],fields[3]), cached = file)
    }

    fun saveNative(value: Native?) = save(value?.value() ?: "off", value?.track)
    fun saveOnline(candidate: OnlineSubtitleCandidate, file: File, content: String, offsetKey: String) {
        val provider = candidate.id.substringBefore(':')
        if (provider !in providers || !cacheName.matches(file.name) ||
            !candidate.language.matches(Regex("[a-z]{2,3}(-[a-z]{2,4})?"))) return
        val pref = Online(provider,candidate.language,SubtitleMatching.groupKey(candidate.title))
        save(pref.value(),Cached(file.name,content,SubtitleKey.digest(candidate.id),offsetKey).value())
    }

    private fun save(flag: String, detail: String?) {
        if (!enabled) return
        val editor = prefs.edit().putString(channel,flag)
        if (detail != null) editor.putString(episode,"$flag|$detail") else editor.remove(episode)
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
