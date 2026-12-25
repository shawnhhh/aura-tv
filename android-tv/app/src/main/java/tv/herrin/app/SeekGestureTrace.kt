package tv.herrin.app

import android.os.SystemClock
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.media3.common.Player
import java.util.concurrent.atomic.AtomicLong

/** One summary per hold, then at most one rendered-frame event. Main thread only. */
internal class SeekGestureTrace(private val session: String?) {
    private var id = 0L
    private var start = 0L
    private var last = 0L
    private var maxGap = 0L
    private var ticks = 0L
    private var buffering = false
    private var transitions = 0L
    private var bufferedAtStart = false
    private var wasPlaying = false
    private var releasedAt = 0L
    private var before = 0L
    private var active = false
    private var calls: (() -> Long)? = null
    private var lastPosition = 0L
    private var direction = 0
    private var reversals = 0L
    private var route = 0L

    fun begin(at: Long, initial: Long, dir: Int, state: Int, input: Int, playWhenReady: Boolean, readCalls: () -> Long) {
        id = sequence.incrementAndGet()
        start = at
        last = SystemClock.uptimeMillis()
        direction = dir
        lastPosition = initial
        maxGap = 0
        ticks = 0
        reversals = 0
        transitions = 0
        route = input.toLong()
        buffering = state == Player.STATE_BUFFERING
        bufferedAtStart = buffering
        wasPlaying = playWhenReady
        releasedAt = 0
        active = true
        calls = readCalls
        before = readCalls()
    }

    fun sample(now: Long, position: Long) {
        if (!active) return
        if ((position - lastPosition) * direction < 0) reversals++
        lastPosition = position
        maxGap = maxOf(maxGap, now - last)
        last = now
        ticks++
    }

    fun finish(target: Long? = null, commit: (() -> Unit)? = null) {
        if (!active) { commit?.invoke(); return }
        val now = SystemClock.uptimeMillis()
        active = false
        val during = (calls?.invoke() ?: before) - before
        if (commit != null) {
            releasedAt = now
            commit()
        }
        val total = (calls?.invoke() ?: before) - before
        calls = null
        if (during == total) releasedAt = 0
        RuntimeDiagnostics.record("PLAYBACK", if (target == null) "SEEK_CANCEL" else "SEEK_RELEASE",
            "GESTURE" to id, "HELD_MS" to (now - start).coerceAtLeast(0), "INPUT" to route,
            "TICKS" to ticks, "MAX_GAP_MS" to maxOf(maxGap, now - last), "REVERSALS" to reversals,
            "BUFFERING_START" to if (bufferedAtStart) 1L else 0L, "BUFFER_CHANGES" to transitions,
            "WAS_PLAYING" to if (wasPlaying) 1L else 0L,
            "PREVIEW_MS" to lastPosition, "TARGET_MS" to (target ?: -1L),
            "PREVIEW_SEEKS" to during, "TOTAL_SEEKS" to total, session = session)
    }

    @Composable
    fun Observe(player: Player) {
        DisposableEffect(this@SeekGestureTrace, player) {
            val listener = object : Player.Listener {
                override fun onPlaybackStateChanged(state: Int) {
                    val value = state == Player.STATE_BUFFERING
                    if (active && buffering != value) transitions++
                    buffering = value
                }
                override fun onRenderedFirstFrame() {
                    if (releasedAt == 0L) return
                    RuntimeDiagnostics.record("PLAYBACK", "SEEK_FIRST_FRAME", "GESTURE" to id,
                        "MS" to (SystemClock.uptimeMillis() - releasedAt),
                        "PLAY_WHEN_READY" to if (player.playWhenReady) 1L else 0L, session = session)
                    releasedAt = 0
                }
            }
            player.addListener(listener)
            onDispose { finish(); releasedAt = 0; player.removeListener(listener) }
        }
    }

    private companion object { val sequence = AtomicLong() }
}
