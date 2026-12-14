package tv.herrin.app

import android.content.Context
import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.*
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.Player
import androidx.media3.common.Tracks
import androidx.media3.common.text.Cue
import androidx.media3.common.text.CueGroup
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.text.TextOutput
import androidx.media3.extractor.text.DefaultSubtitleParserFactory
import androidx.media3.extractor.text.SubtitleParser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.security.MessageDigest
import java.util.TreeMap

internal object SubtitleKey {
    fun digest(vararg parts: String): String {
        val hash = MessageDigest.getInstance("SHA-256")
        parts.forEach {
            val bytes = it.toByteArray()
            hash.update(java.nio.ByteBuffer.allocate(4).putInt(bytes.size).array())
            hash.update(bytes)
        }
        return hash.digest().joinToString("") { "%02x".format(it) }
    }
    fun positionUs(mediaMs: Long, delayMs: Long) = (mediaMs - delayMs) * 1000L
}

/** Index the actual Media3 parser output once. No resumption origin or wall clock
 * enters cue comparison. A positive delay displays a cue later in the movie. */
@androidx.annotation.OptIn(markerClass = [UnstableApi::class])
internal class SubtitleTimeline private constructor(
    val times: LongArray, private val frames: List<List<Cue>>, val id: String
) {
    fun cues(mediaMs: Long, delayMs: Long): List<Cue> {
        val found = times.binarySearch(SubtitleKey.positionUs(mediaMs, delayMs))
        return frames.getOrNull(if (found < 0) -found - 2 else found).orEmpty()
    }

    companion object {
        fun parse(bytes: ByteArray, mime: String): SubtitleTimeline {
            require(bytes.size in 1..8_388_608)
            val parser = DefaultSubtitleParserFactory().create(Format.Builder().setSampleMimeType(mime).build())
            val events = TreeMap<Long, MutableList<Pair<Int,List<Cue>>>>()
            var index = 0
            parser.parse(bytes, SubtitleParser.OutputOptions.allCues()) { group ->
                if (group.startTimeUs >= 0 && group.endTimeUs > group.startTimeUs && group.cues.isNotEmpty()) {
                    require(++index <= 50_000)
                    events.getOrPut(group.startTimeUs) { mutableListOf() }.add(index to group.cues)
                    events.getOrPut(group.endTimeUs) { mutableListOf() }.add(index to emptyList())
                }
            }
            require(events.isNotEmpty())
            val current = linkedMapOf<Int,List<Cue>>()
            val frames = events.values.map { changes ->
                for ((id,cues) in changes) if (cues.isEmpty()) current.remove(id) else current[id] = cues
                require(current.size <= 64)
                PlaybackSubtitlePresentation.deduplicate(current.values.flatten())
            }
            return SubtitleTimeline(events.keys.toLongArray(), frames,
                MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) })
        }
    }
}

/** One text output, shared by the player's original tracks and downloaded subtitles.
 * Keep the native selection intact so switching back does not recreate the source. */
@androidx.annotation.OptIn(markerClass = [UnstableApi::class])
internal class SubtitleClock(context: Context, private val media: PlaybackMedia) : Player.Listener {
    private val app = context.applicationContext
    private val memory = SubtitleMemory(context,media)
    private var pendingNative: (() -> Boolean)? = null
    private var manual = false
    private var restored = false
    private val prefs = context.getSharedPreferences("subtitle-offsets", Context.MODE_PRIVATE)
    private val cache = File(context.cacheDir, "online-subtitles")
    private val handler = Handler(Looper.getMainLooper())
    private var player: Player? = null
    private var output: TextOutput? = null
    private var nativeCues = CueGroup.EMPTY_TIME_ZERO
    private var online: SubtitleTimeline? = null
    private var last: List<Cue>? = null
    private var key: String? = null
    private var generation = 0L
    private val tick = Runnable { update() }
    var offset by mutableLongStateOf(0L)
        private set
    var selected by mutableStateOf<String?>(null)
        private set
    var candidates by mutableStateOf<List<OnlineSubtitleCandidate>>(emptyList())
    var restoreMessage by mutableStateOf<String?>(null)
        private set
    val downloaded = mutableMapOf<String, AuthorizedSubtitle>()
    @Volatile private var nativeDelayUs = 0L

    fun connect(player: Player) {
        this.player = player
        player.addListener(this)
    }

    fun close() {
        generation++
        handler.removeCallbacks(tick)
        pendingNative = null
        player?.removeListener(this)
        player = null
        output = null
        online = null
    }

    private var reportedText = false

    fun route(sink: TextOutput): TextOutput {
        output = sink
        return TextOutput { group ->
            nativeCues = group
            if (online == null) publish(group)
        }
    }

    private fun publish(group: CueGroup) {
        if (group.cues.isNotEmpty() && !reportedText) {
            reportedText = true
            RuntimeDiagnostics.record("PLAYBACK", "SUBTITLE_OUTPUT", "POSITION_MS" to (player?.currentPosition ?: 0),
                "CUES" to group.cues.size.toLong(), session = media.diagnosticSessionId)
        }
        // Both Media3 listener overloads are part of the 1.9.4 renderer contract.
        @Suppress("DEPRECATION")
        output?.onCues(group.cues)
        output?.onCues(group)
    }

    fun wrap(renderer: Renderer): Renderer = object : Renderer by renderer {
        override fun render(positionUs: Long, elapsedRealtimeUs: Long) {
            renderer.render(positionUs - nativeDelayUs, elapsedRealtimeUs)
        }
    }

    private fun selectKey(id: String?) {
        val scope = media.subtitleScope.ifBlank { SubtitleKey.digest(media.mediaId.orEmpty(),media.uri) }
        key = id?.let { SubtitleKey.digest(scope,it) }
        offset = key?.let { prefs.getLong(it,0L) }?.coerceIn(-600_000,600_000) ?: 0L
        nativeDelayUs = if (online == null) offset * 1000L else 0
    }

    fun adjust(delta: Long?) {
        val name = key ?: return
        offset = if (delta == null) 0 else (offset + delta).coerceIn(-600_000,600_000)
        if (offset == 0L) prefs.edit().remove(name).apply() else prefs.edit().putLong(name,offset).apply()
        if (online == null) nativeDelayUs = offset * 1000L else update()
        RuntimeDiagnostics.record("SUBTITLES", "SUBTITLE_OFFSET", "OFFSET_MS" to offset, session = media.diagnosticSessionId)
    }

    override fun onTracksChanged(tracks: Tracks) {
        if (online == null) selectNativeKey()
        tryPendingNative()
    }

    private fun tryPendingNative() {
        val action = pendingNative ?: return
        pendingNative = null // setTrack may synchronously call this listener
        if (!action() && !manual) pendingNative = action
    }

    private fun selectNativeKey() {
        val p = player ?: return
        val option = PlaybackTransport.options(p, C.TRACK_TYPE_TEXT).firstOrNull { it.selected }
        selectKey(option?.let {
            // Media3 external IDs include the entire transient signed URI.
            // Keep the authored identity stable through proxy rotation.
            val track = media.subtitles.firstOrNull { sub ->
                HerrinPlaybackAdapter.externalSubtitleTrackId(sub.uri) == it.trackId
            }
            if (track == null) SubtitleKey.digest("native",it.label,it.trackId.orEmpty(),
                it.groupIndex.toString(),it.trackIndex.toString())
            else SubtitleKey.digest("external",track.language,track.title,track.mimeType.orEmpty(),
                media.subtitles.indexOf(track).toString(),runCatching { java.net.URI(track.uri).path }.getOrNull().orEmpty())
        })
    }

    fun useNative() {
        generation++
        handler.removeCallbacks(tick)
        if (online == null) return
        online = null
        selected = null
        last = null
        selectNativeKey()
        publish(nativeCues)
    }

    fun manualChoice(): Long {
        restoreMessage = null
        manual = true
        pendingNative = null
        return ++generation
    }

    fun current(ticket: Long) = ticket == generation && player != null

    fun rememberTrack(group: Int, index: Int) {
        val p = player ?: return
        val option = PlaybackTransport.options(p,C.TRACK_TYPE_TEXT).firstOrNull {
            it.groupIndex == group && it.trackIndex == index
        }
        if (option == null && (group != -1 || index != -1)) return
        manualChoice()
        useNative()
        memory.saveNative(option?.let { SubtitleMemory.descriptor(media,p,it) })
    }

    /** Triggered once by the actual first frame, independent of control visibility.
     * No network until this channel has an explicit online choice. */
    suspend fun restore(release: SubtitleRelease, select: (Int,Int) -> Boolean,
        search: suspend (String) -> List<OnlineSubtitleCandidate> = { provider ->
            OnlineSubtitleSearch.search(release.title,release.original,release.season,release.episode,
                release = release,provider = provider)
        },
        download: suspend (OnlineSubtitleCandidate) -> AuthorizedSubtitle? = { OnlineSubtitleSearch.downloadToCache(app,it) }
    ) = withContext(Dispatchers.Main.immediate) {
        // A caller's continuation interceptor need not resume on ExoPlayer's
        // looper after reading preferences. Bind the whole state transition,
        // including the off and embedded-track callbacks, to the UI player.
        restoreOnPlayerThread(release,select,search,download)
    }

    private suspend fun restoreOnPlayerThread(
        release: SubtitleRelease, select: (Int,Int) -> Boolean,
        search: suspend (String) -> List<OnlineSubtitleCandidate>,
        download: suspend (OnlineSubtitleCandidate) -> AuthorizedSubtitle?
    ) {
        val p = player ?: return
        if (manual || restored || media.subtitleChannel.isBlank()) return
        restored = true
        val ticket = ++generation
        val choice = withContext(Dispatchers.IO) { memory.read() } ?: return
        if (!current(ticket)) return
        fun report(mode: Long) = RuntimeDiagnostics.record("SUBTITLES","SUBTITLE_RESTORE",
            "MODE" to mode, session = media.diagnosticSessionId)
        if (choice.off) {
            if (select(-1,-1)) report(1)
            return
        }
        choice.native?.let { wanted ->
            pendingNative = {
                val tracks = PlaybackTransport.options(p,C.TRACK_TYPE_TEXT).map {
                    it to SubtitleMemory.descriptor(media,p,it)
                }
                val option = SubtitleMemory.find(wanted,tracks)
                val applied = option != null && select(option.groupIndex,option.trackIndex)
                restoreMessage = if (applied) null else "本集没有可确认的上次字幕轨，请手动选择"
                if (applied) report(2)
                applied
            }
            tryPendingNative()
            return
        }
        val online = choice.online ?: return
        if (media.subtitleEpisodeUnresolved || media.subtitleSeason != release.season ||
            media.subtitleEpisode != release.episode) {
            restoreMessage = "无法确认当前季集，未自动加载字幕"
            return
        }
        val saved = choice.cached
        if (saved != null) {
            val file = File(cache,saved.name)
            val candidate = OnlineSubtitleCandidate("saved:" + saved.id, "上次选择的字幕", online.language,
                file.extension,"",if (online.provider == "xl") "迅雷" else "SubtitleCat")
            val sub = AuthorizedSubtitle(online.language,candidate.title,android.net.Uri.fromFile(file).toString(),
                mimeType = candidate.mimeType)
            if (attach(candidate.id,sub,cached = saved)) {
                downloaded[candidate.id] = sub
                candidates = listOf(candidate)
                report(3)
                return
            }
            if (manual || player !== p) return
        }
        val pending = generation
        val service = if (online.provider == "xl") "迅雷" else "SubtitleCat"
        val target = if (release.episode == null) "本片" else "本集"
        var phase = "SEARCH"
        fun failed(reason: String, message: String) {
            if (manual || player !== p) return
            restoreMessage = message
            RuntimeDiagnostics.record("SUBTITLES","RESTORE_" + reason,session = media.diagnosticSessionId)
            report(0)
        }
        restoreMessage = "正在从$service 查找" + target + "字幕"
        try {
            val found = search(online.provider)
            if (!current(pending)) return
            candidates = found.filter { it.markers().matches(release.season,release.episode) }
            val decision = withContext(Dispatchers.Default) { online.decide(release,found,saved?.id) }
            if (!current(pending)) return
            RuntimeDiagnostics.record("SUBTITLES","RESTORE_MATCH",
                "CANDIDATES" to decision.count.toLong(), "SAME_LANGUAGE" to decision.languageCount.toLong(),
                "GROUP_ELIGIBLE" to decision.groupCount.toLong(), "SAME_FAMILY" to decision.familyCount.toLong(),
                session = media.diagnosticSessionId, evidence = org.json.JSONObject().put("reason",decision.reason.name))
            val next = decision.candidate ?: return failed("NO_SELECTION",when (decision.reason) {
                SubtitleMemory.Reason.EMPTY -> "$service 未找到${target}字幕"
                SubtitleMemory.Reason.LANGUAGE -> "$service 找到${target}字幕，未找到上次的语言"
                SubtitleMemory.Reason.GROUP -> "$service 找到${target}字幕，未确认上次的发布组"
                SubtitleMemory.Reason.CONFLICT -> "$service 的${target}字幕与播放版本不符，请手动选择"
                else -> "$service 找到${target}字幕，未确认同版，请手动选择"
            })
            phase = "DOWNLOAD"
            restoreMessage = "正在加载$service 字幕"
            val sub = download(next) ?: return failed("DOWNLOAD_FAILED","$service 字幕下载失败，请手动选择")
            if (!current(pending)) return
            phase = "ATTACH"
            if (attach(next.id,sub,next,restoring = online)) {
                downloaded[next.id] = sub
                report(4)
            } else failed("ATTACH_FAILED","$service 字幕无法解析，请手动选择")
        } catch (cancel: kotlinx.coroutines.CancellationException) {
            throw cancel
        } catch (_: Exception) {
            failed(phase + "_FAILED",when (phase) {
                "SEARCH" -> "$service 查询失败，请稍后重试"
                "DOWNLOAD" -> "$service 字幕下载失败，请手动选择"
                else -> "$service 字幕无法解析，请手动选择"
            })
        }
    }

    suspend fun attach(id: String, sub: AuthorizedSubtitle, candidate: OnlineSubtitleCandidate? = null,
                       cached: SubtitleMemory.Cached? = null, restoring: SubtitleMemory.Online? = null): Boolean =
        withContext(Dispatchers.Main.immediate) {
            attachOnPlayerThread(id,sub,candidate,cached,restoring)
        }

    private suspend fun attachOnPlayerThread(id: String, sub: AuthorizedSubtitle, candidate: OnlineSubtitleCandidate?,
                                            cached: SubtitleMemory.Cached?, restoring: SubtitleMemory.Online?): Boolean {
        val p = player ?: return false
        if (selected == id && online != null) return true
        val ticket = ++generation
        val timeline = withContext(Dispatchers.IO) {
            runCatching {
                val file = File(java.net.URI(sub.uri)).canonicalFile
                require(file.parentFile == cache.canonicalFile && file.length() in 1..8_388_608)
                SubtitleTimeline.parse(file.readBytes(),requireNotNull(sub.mimeType))
            }.getOrNull()
        } ?: return false
        if (player !== p || ticket != generation || cached != null && cached.content != timeline.id) return false
        val before = p.currentPosition
        restoreMessage = null
        online = timeline
        selected = id
        last = null
        val offsetKey = cached?.offsetKey ?: SubtitleKey.digest("online", id, timeline.id)
        selectKey(offsetKey)
        if (candidate != null) memory.saveOnline(candidate, File(java.net.URI(sub.uri)), timeline.id, offsetKey, restoring)
        update()
        RuntimeDiagnostics.record("SUBTITLES", "ONLINE_SUBTITLE_ATTACHED", "RELOAD" to 0L,
            "BEFORE_MS" to before, "AFTER_MS" to p.currentPosition, "DURATION_MS" to p.duration,
            "START_MS" to timeline.times.first()/1000, "END_MS" to timeline.times.last()/1000,
            "OFFSET_MS" to offset, session = media.diagnosticSessionId)
        return true
    }

    override fun onIsPlayingChanged(isPlaying: Boolean) = update()
    override fun onPositionDiscontinuity(oldPosition: Player.PositionInfo, newPosition: Player.PositionInfo, reason: Int) {
        if (online == null) return
        last = null
        update()
        RuntimeDiagnostics.record("SUBTITLES", "SUBTITLE_TIMELINE", "POSITION_MS" to newPosition.positionMs,
            "REASON" to reason.toLong(), "OFFSET_MS" to offset, session = media.diagnosticSessionId)
    }

    private fun update() {
        val p = player ?: return
        val timeline = online ?: return
        handler.removeCallbacks(tick)
        val ms = p.currentPosition.coerceAtLeast(0)
        val cues = timeline.cues(ms,offset)
        if (cues !== last) {
            last = cues
            publish(CueGroup(cues,ms * 1000L))
        }
        if (p.isPlaying) handler.postDelayed(tick,32L)
    }
}
