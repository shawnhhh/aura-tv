package tv.herrin.app

import androidx.media3.common.Player

/**
 * Decides whether a Media3 player's current position is safe to persist.
 * Periodic reports require STATE_READY or STATE_ENDED. On session teardown
 * (onDispose / ON_STOP), an already-ready finite stream that is briefly in
 * STATE_BUFFERING after a paused seek still retains its valid seek position
 * as long as no playback error is active.
 */
internal object PlaybackProgressReportPolicy {
    fun positionToReport(
        hasError: Boolean,
        playbackState: Int,
        everReady: Boolean,
        rawPositionMs: Long,
        durationMs: Long,
        allowBufferingAfterReady: Boolean
    ): Long? {
        if (hasError) return null
        val validState = playbackState == Player.STATE_READY ||
            playbackState == Player.STATE_ENDED ||
            (allowBufferingAfterReady && playbackState == Player.STATE_BUFFERING && everReady && durationMs > 0L)
        if (!validState) return null
        val nonNegative = rawPositionMs.coerceAtLeast(0L)
        return if (durationMs > 0L) nonNegative.coerceAtMost(durationMs) else nonNegative
    }
}
