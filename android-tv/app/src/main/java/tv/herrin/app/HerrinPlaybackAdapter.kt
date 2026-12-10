/* SPDX-License-Identifier: GPL-3.0-only
 * HERRIN production lifecycle adapter for pinned FongMi/TV 305dff2 PlayerManager.
 */
package tv.herrin.app

import android.content.Context
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import com.fongmi.android.tv.player.PlayerManager
import com.fongmi.android.tv.player.media.MediaItemFactory
import com.fongmi.android.tv.player.media.PlaySpec

@androidx.annotation.OptIn(markerClass = [UnstableApi::class])
class HerrinPlaybackAdapter(context: Context, media: PlaybackMedia,
        private val mediaId: String = media.mediaId ?: java.util.UUID.randomUUID().toString(),
        persistTrackPreferences: Boolean = true) : AutoCloseable {
    var media = media.copy(headers = media.headers.toMap(), subtitles = media.subtitles.toList())
        private set
    private var activeUri: String = media.uri
    private var activeMime: String? = media.declaredMime
    private val trackPreferences = PlaybackTrackPreferences(context)
    private val createdAt = android.os.SystemClock.elapsedRealtime()
    private val audioController = AudioSpeedController()
    val manager = PlayerManager(FongMiExoPlayerFactory.create(context, this.media, audioController = audioController), audioController)
        .apply {
            if (persistTrackPreferences) {
                restorePreferredTracks(trackPreferences.load())
                onTrackPreference = trackPreferences::save
            }
            onDiagnostic = { event, detail ->
                HerrinPlaybackDiagnosticJournal.record("MEDIA3", event, if (event == "FIRST_FRAME") "MS=${(android.os.SystemClock.elapsedRealtime()-createdAt).coerceAtMost(99999)}" else detail, this@HerrinPlaybackAdapter.media.diagnosticSessionId)
            }
        }
    val player get() = manager.player
    fun item(uri: String = media.uri, mime: String? = media.declaredMime): MediaItem =
        MediaItemFactory.from(PlaySpec(mediaId, media, uri, mime))
    fun start(uri: String = media.uri, mime: String? = media.declaredMime, position: Long = C.TIME_UNSET) {
        activeUri = uri
        activeMime = mime
        manager.start(PlaySpec(mediaId, media, uri, mime), position)
    }
    fun attachSubtitle(subtitle: AuthorizedSubtitle) {
        val currentPosition = player.currentPosition.coerceAtLeast(0L)
        val shouldPlay = player.playWhenReady
        val existing = media.subtitles
            .filterNot { it.uri == subtitle.uri }
            .map { it.copy(rawFlag = 0) }
        media = media.copy(subtitles = existing + subtitle.copy(rawFlag = C.SELECTION_FLAG_DEFAULT))
        // Ensure text tracks are enabled when the user explicitly selects an online subtitle.
        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
            .clearOverridesOfType(C.TRACK_TYPE_TEXT)
            .build()
        manager.start(PlaySpec(mediaId, media, activeUri, activeMime), currentPosition)
        player.playWhenReady = shouldPlay
    }
    fun play() = manager.play()
    fun pause() = manager.pause()
    fun seekTo(position: Long) = manager.seekTo(position)
    fun prepareRemote(mediaId: String, url: String, mime: String?) {
        tv.herrin.app.nativeplayback.FongMiPlaybackAdapter.requireResolvedMediaUrl(url)
        activeUri = url
        activeMime = mime
        manager.start(PlaySpec(mediaId, media, url, mime))
    }
    override fun close() = manager.close()

    companion object {
        @JvmStatic fun createRemote(context: Context, mediaId: String, url: String,
                headers: Map<String, String>, mime: String?): HerrinPlaybackAdapter {
            tv.herrin.app.nativeplayback.FongMiPlaybackAdapter.requireResolvedMediaUrl(url)
            return HerrinPlaybackAdapter(context, PlaybackMedia(url, headers.toMap(), declaredMime = mime), mediaId)
        }
    }
}
