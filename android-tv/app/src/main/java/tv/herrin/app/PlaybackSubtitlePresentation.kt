package tv.herrin.app

import android.graphics.Color
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MimeTypes
import androidx.media3.common.Tracks
import androidx.media3.common.text.Cue
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.CaptionStyleCompat
import androidx.media3.ui.PlayerView
import androidx.media3.ui.SubtitleView

/** The PlayerView's own subtitle output remains the single cue renderer. */
@OptIn(markerClass = [UnstableApi::class])
internal object PlaybackSubtitlePresentation {
    val style = CaptionStyleCompat(Color.WHITE, Color.TRANSPARENT, Color.TRANSPARENT,
        CaptionStyleCompat.EDGE_TYPE_OUTLINE, Color.BLACK, null)

    fun configure(view: PlayerView) {
        view.subtitleView?.apply {
            setStyle(style)
            setApplyEmbeddedStyles(false)
            setApplyEmbeddedFontSizes(false)
        }
    }

    /** Deduplicate identical simultaneous text cues (common in muxed WebDAV SRT/ASS)
     * without stripping distinct bilingual lines, bitmap cues, or any subtitle track. */
    fun deduplicate(cues: List<Cue>): List<Cue> {
        if (cues.size <= 1) return cues
        val seenText = hashSetOf<String>()
        val result = ArrayList<Cue>(cues.size)
        for (cue in cues) {
            val text = cue.text?.toString()?.trim()
            if (cue.bitmap == null && !text.isNullOrEmpty()) {
                if (!seenText.add(text)) continue
            }
            result.add(cue)
        }
        return result
    }

    fun avoidControls(view: PlayerView, tracks: Tracks, controlsVisible: Boolean) {
        val authored = tracks.groups.any { group ->
            group.type == C.TRACK_TYPE_TEXT && (0 until group.length).any { index ->
                group.isTrackSelected(index) && group.getTrackFormat(index).sampleMimeType in setOf(
                    MimeTypes.TEXT_SSA, MimeTypes.APPLICATION_PGS,
                    MimeTypes.APPLICATION_VOBSUB, MimeTypes.APPLICATION_DVBSUBS)
            }
        }
        // SubtitleView's bottom inset affects only cues without an author-set line.
        view.subtitleView?.setBottomPaddingFraction(bottomFraction(controlsVisible, authored))
    }

    fun bottomFraction(controlsVisible: Boolean, authored: Boolean): Float =
        if (controlsVisible && !authored) 0.20f else SubtitleView.DEFAULT_BOTTOM_PADDING_FRACTION
}
