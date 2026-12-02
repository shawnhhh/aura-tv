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
        var target: Any? = null
    }

    private val inputs = ArrayDeque<Input>()
    private val frames = ArrayDeque<Long>()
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
        pending?.takeIf { it.drawUs == null }?.superseded = true
        pending = null
        page = next
    }

    @Synchronized fun display(width: Int, height: Int, refreshHz: Float) {
        display = "${width}x$height @ ${refreshHz} Hz"
    }

    @Synchronized fun begin(event: KeyEvent): Input? {
        val key = event.keyCode
        if (key !in KeyEvent.KEYCODE_DPAD_UP..KeyEvent.KEYCODE_DPAD_CENTER &&
            key != KeyEvent.KEYCODE_BACK && key != KeyEvent.KEYCODE_ENTER &&
            key != KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE && key != KeyEvent.KEYCODE_MEDIA_REWIND &&
            key != KeyEvent.KEYCODE_MEDIA_FAST_FORWARD) return null
        val now = System.nanoTime()
        val direction = key in KeyEvent.KEYCODE_DPAD_UP..KeyEvent.KEYCODE_DPAD_RIGHT
        val reversed = direction && now - previousDown in 0..400_000_000L &&
            (formerDirection == key - 1 && (key == KeyEvent.KEYCODE_DPAD_DOWN || key == KeyEvent.KEYCODE_DPAD_RIGHT) ||
                key == formerDirection - 1 && (formerDirection == KeyEvent.KEYCODE_DPAD_DOWN || formerDirection == KeyEvent.KEYCODE_DPAD_RIGHT))
        val input = Input(++serial, key, event.action, event.repeatCount,
            (SystemClock.uptimeMillis() - event.eventTime).coerceAtLeast(0L), now, page, reversed)
        if (inputs.size >= 512) inputs.removeFirst()
        inputs.addLast(input)
        if (direction && event.action == KeyEvent.ACTION_DOWN) {
            pending?.takeIf { it.drawUs == null }?.let { it.superseded = true; pendingReplaced++ }
            pending = input
            formerDirection = key
            previousDown = now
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
        if (elapsed !in 0..300_000) return
        input.target = target
        input.focusUs = elapsed
    }

    @Synchronized fun drawn(target: Any) {
        val input = pending ?: return
        if (input.target !== target || input.drawUs != null) return
        val elapsed = (System.nanoTime() - input.running) / 1000
        if (elapsed in 0..300_000) input.drawUs = elapsed
        input.target = null
        pending = null
    }

    @Synchronized fun windowFrame(durationNs: Long, budgetNs: Double) {
        if (durationNs <= 0) return
        if (frames.size >= 600) frames.removeFirst()
        frames.addLast(durationNs / 1000)
        if (durationNs > budgetNs) frameBudgetExceeded++
    }

    internal fun distribution(values: List<Long>): JSONObject {
        val ordered = values.sorted()
        fun percentile(percent: Int) = ordered.getOrNull((ordered.size * percent + 99) / 100 - 1)
        return JSONObject().put("samples", ordered.size).put("p50", percentile(50))
            .put("p95", percentile(95)).put("p99", percentile(99)).put("max", ordered.lastOrNull())
    }

    private data class Snapshot(val recent: List<Input>, val frames: List<Long>, val page: String, val display: String,
                                val count: Long, val handled: Long, val replaced: Long, val longFrames: Long)
    fun summary(): JSONObject {
        // Keep the focus/input lock out of sorting and report serialization.
        val snapshot = synchronized(this) {
            Snapshot(inputs.toList(), frames.toList(), page, display, serial, handledCount, pendingReplaced, frameBudgetExceeded)
        }
        val recent = snapshot.recent
        val down = recent.filter { it.action == KeyEvent.ACTION_DOWN }
        val detail = recent.filter { it.dispatchUs != null && it.sequence % 32 == 0L ||
            it.superseded && (it.dispatchUs ?: 0L) > 16_000 ||
            (it.drawUs ?: 0L) >= 50_000 || it.reverse }.takeLast(64)
        return JSONObject().put("unit", "microseconds").put("page", snapshot.page).put("displayMode", snapshot.display)
            .put("eventCount", snapshot.count).put("handled", snapshot.handled)
            .put("unhandled", snapshot.count - snapshot.handled).put("targetsSuperseded", snapshot.replaced)
            .put("screenPresentation", "unobservable_without_system_trace")
            .put("longWindowFrames", snapshot.longFrames)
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
                    .put("handled", input.handled).put("superseded", input.superseded).put("reverse", input.reverse)
            }))
    }
}
