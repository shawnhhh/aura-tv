package tv.herrin.app

import android.os.SystemClock
import android.view.KeyEvent
import org.json.JSONObject
import java.util.ArrayDeque

/** Device uptime for KeyEvent delivery, nanoTime for durations within our view hierarchy. */
internal object RemoteInteractionDiagnostics {
    class Input(
        val sequence: Long, val key: Int, val action: Int, val repeats: Int,
        val deliveryMs: Long, val running: Long, val page: String, val reverse: Boolean
    ) {
        @Volatile var dispatchUs: Long? = null
        @Volatile var focusUs: Long? = null
        @Volatile var drawUs: Long? = null
        @Volatile var handled = false
        @Volatile var superseded = false
        @Volatile var endedBy: String? = null
        var target: Any? = null
    }

    private val inputs = ArrayDeque<Input>()
    private val frames = ArrayDeque<Long>()
    private const val INPUT_WINDOW = 512
    private const val FRAME_WINDOW = 600
    private const val SLOW_US = 300_000L
    private var totalFrames = 0L
    private var recentLongFrames = 0
    private val overBudget = ArrayDeque<Boolean>()
    private var page = "startup"
    private var display = ""
    private var serial = 0L
    private var pending: Input? = null
    private var formerDirection = 0
    private var previousDown = 0L
    private var pendingReplaced = 0L
    private var frameBudgetExceeded = 0L
    private var handledCount = 0L

    @Synchronized fun page(screen: String, category: String) {
        val next = if (screen == "browse") "$screen/$category" else screen
        if (next == page) return
        pending?.endedBy = "page_change"
        pending = null
        page = next
    }

    @Synchronized fun display(width: Int, height: Int, refreshHz: Float) {
        display = "${width}x$height @ ${refreshHz} Hz"
    }

    @Synchronized fun recentInput(): Boolean =
        previousDown != 0L && System.nanoTime() - previousDown in 0L..2_000_000_000L

    @Synchronized fun begin(event: KeyEvent): Input? {
        val key = event.keyCode
        if (key !in KeyEvent.KEYCODE_DPAD_UP..KeyEvent.KEYCODE_DPAD_CENTER &&
            key != KeyEvent.KEYCODE_BACK && key != KeyEvent.KEYCODE_ENTER &&
            key != KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE && key != KeyEvent.KEYCODE_MEDIA_REWIND &&
            key != KeyEvent.KEYCODE_MEDIA_FAST_FORWARD) return null
        val now = System.nanoTime()
        val direction = key in KeyEvent.KEYCODE_DPAD_UP..KeyEvent.KEYCODE_DPAD_RIGHT
        val reversed = direction && event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0 &&
            now - previousDown in 0..750_000_000L &&
            (formerDirection == key - 1 && (key == KeyEvent.KEYCODE_DPAD_DOWN || key == KeyEvent.KEYCODE_DPAD_RIGHT) ||
                key == formerDirection - 1 && (formerDirection == KeyEvent.KEYCODE_DPAD_DOWN || formerDirection == KeyEvent.KEYCODE_DPAD_RIGHT))
        val input = Input(++serial, key, event.action, event.repeatCount,
            (SystemClock.uptimeMillis() - event.eventTime).coerceAtLeast(0L), now, page, reversed)
        if (inputs.size >= INPUT_WINDOW) inputs.removeFirst()
        inputs.addLast(input)
        if (direction && event.action == KeyEvent.ACTION_DOWN) {
            pending?.takeIf { it.drawUs == null }?.let {
                it.superseded = true
                it.endedBy = "next_direction"
                pendingReplaced++
            }
            pending = input
            if (event.repeatCount == 0) {
                formerDirection = key
                previousDown = now
            }
        }
        return input
    }

    fun finish(input: Input?, handled: Boolean) {
        if (input == null) return
        val us = (System.nanoTime() - input.running) / 1000
        synchronized(this) {
            input.dispatchUs = us
            input.handled = handled
            if (handled) handledCount++
        }
        if (us >= 24_000 || input.deliveryMs >= 33 || input.sequence % 32 == 0L) {
            RuntimeDiagnostics.record("FOCUS", "REMOTE_EVENT_DISPATCH",
                "EVENT_ID" to input.sequence, "KEY" to input.key.toLong(), "ACTION" to input.action.toLong(),
                "REPEAT" to input.repeats.toLong(), "DELIVERY_MS" to input.deliveryMs, "DISPATCH_US" to us,
                "HANDLED" to if (handled) 1L else 0L, evidence = JSONObject().put("page", input.page))
        }
    }

    @Synchronized fun focused(target: Any) {
        val input = pending ?: return
        val elapsed = (System.nanoTime() - input.running) / 1000
        if (elapsed < 0 || input.focusUs != null) return
        input.target = target
        input.focusUs = elapsed
    }

    @Synchronized fun drawn(target: Any) {
        val input = pending ?: return
        if (input.target !== target || input.drawUs != null) return
        val elapsed = (System.nanoTime() - input.running) / 1000
        if (elapsed >= 0) input.drawUs = elapsed
        input.endedBy = "target_drawn"
        input.target = null
        pending = null
    }

    @Synchronized fun windowFrame(durationNs: Long, budgetNs: Double) {
        if (durationNs <= 0) return
        if (frames.size >= FRAME_WINDOW) {
            frames.removeFirst()
            if (overBudget.removeFirst()) recentLongFrames--
        }
        frames.addLast(durationNs / 1000)
        val late = durationNs > budgetNs
        overBudget.addLast(late)
        totalFrames++
        if (late) {
            frameBudgetExceeded++
            recentLongFrames++
        }
    }

    internal fun distribution(values: List<Long>): JSONObject {
        val ordered = values.sorted()
        fun percentile(percent: Int) = ordered.getOrNull((ordered.size * percent + 99) / 100 - 1)
        return JSONObject().put("samples", ordered.size).put("p50", percentile(50))
            .put("p95", percentile(95)).put("p99", percentile(99)).put("max", ordered.lastOrNull())
    }

    private data class Snapshot(val recent: List<Input>, val frames: List<Long>, val page: String, val display: String,
                                val count: Long, val handled: Long, val replaced: Long, val longFrames: Long,
                                val totalFrames: Long, val recentLongFrames: Int, val pending: Input?)
    fun summary(): JSONObject {
        // Keep the focus/input lock out of sorting and report serialization.
        val snapshot = synchronized(this) {
            Snapshot(inputs.toList(), frames.toList(), page, display, serial, handledCount, pendingReplaced,
                frameBudgetExceeded, totalFrames, recentLongFrames, pending)
        }
        val recent = snapshot.recent
        val down = recent.filter { it.action == KeyEvent.ACTION_DOWN }
        val directionDown = down.filter { it.key in KeyEvent.KEYCODE_DPAD_UP..KeyEvent.KEYCODE_DPAD_RIGHT }
        val now = System.nanoTime()
        val coverage = JSONObject()
            .put("inputCapacity", INPUT_WINDOW).put("retainedInputs", recent.size)
            .put("firstId", recent.firstOrNull()?.sequence).put("lastId", recent.lastOrNull()?.sequence)
            .put("down", down.size).put("up", recent.count { it.action == KeyEvent.ACTION_UP })
            .put("repeatedDown", down.count { it.repeats > 0 }).put("directionDown", directionDown.size)
            .put("focusObserved", directionDown.count { it.focusUs != null })
            .put("focusNotObserved", directionDown.count { it.focusUs == null })
            .put("drawNotObservedAfterFocus", directionDown.count { it.focusUs != null && it.drawUs == null })
            .put("superseded", directionDown.count { it.superseded })
            .put("pageChange", directionDown.count { it.endedBy == "page_change" })
            .put("dispatchReturnedFalse", recent.count { it.dispatchUs != null && !it.handled })
            .put("unfinishedDirection", if (snapshot.pending != null) 1 else 0)
            .put("pendingOver300ms", snapshot.pending?.let { now - it.running > SLOW_US * 1000L } == true)
            .put("focusOver300ms", down.count { (it.focusUs ?: 0L) > SLOW_US })
            .put("drawOver300ms", down.count { (it.drawUs ?: 0L) > SLOW_US })
            .put("directionWithoutFocus", directionDown.count { it.focusUs == null && it.endedBy != null })
        val detail = recent.filter { it.dispatchUs != null && it.sequence % 32 == 0L ||
            it.superseded && (it.dispatchUs ?: 0L) > 16_000 ||
            (it.drawUs ?: 0L) >= 50_000 || it.reverse }.takeLast(64)
        return JSONObject().put("unit", "microseconds").put("page", snapshot.page).put("displayMode", snapshot.display)
            .put("eventCount", snapshot.count).put("handled", snapshot.handled)
            .put("unhandled", snapshot.count - snapshot.handled).put("targetsSuperseded", snapshot.replaced)
            .put("screenPresentation", "unobservable_without_system_trace")
            .put("longWindowFrames", snapshot.longFrames).put("totalWindowFrames", snapshot.totalFrames)
            .put("recentLongWindowFrames", snapshot.recentLongFrames)
            .put("windowFrameCapacity", FRAME_WINDOW)
            .put("coverage", coverage)
            .put("delivery", distribution(recent.map { it.deliveryMs * 1000 }))
            .put("dispatch", distribution(recent.mapNotNull { it.dispatchUs }))
            .put("focus", distribution(down.mapNotNull { it.focusUs }))
            .put("focusCpuDraw", distribution(down.mapNotNull { it.drawUs }))
            .put("reverseFocus", distribution(down.filter { it.reverse }.mapNotNull { it.focusUs }))
            .put("windowFrame", distribution(snapshot.frames))
            .put("events", org.json.JSONArray(detail.map { input ->
                JSONObject().put("id", input.sequence).put("page", input.page).put("key", input.key)
                    .put("action", input.action).put("repeat", input.repeats).put("deliveryUs", input.deliveryMs * 1000)
                    .put("dispatchUs", input.dispatchUs).put("focusUs", input.focusUs).put("cpuDrawUs", input.drawUs)
                    .put("endedBy", input.endedBy).put("handled", input.handled).put("superseded", input.superseded).put("reverse", input.reverse)
            }))
    }
}
