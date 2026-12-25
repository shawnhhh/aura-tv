package tv.herrin.app

import android.view.KeyEvent
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.focus.FocusRequester
import kotlinx.coroutines.Job

/** Consolidates detail-screen focus/scroll state into one remembered object so
 * Herrin() lambda captures stay well below JVM/DEX 255-argument method limits. */
internal class DetailFocusState {
    var lastLineFocus by mutableStateOf("detail-first-line")
    var focusedTarget: String? = null
    var manualFocusEpoch: Int = 0
    var restorePlaybackFocus by mutableStateOf(false)
    var favoriteAttached by mutableStateOf(false)
    var favoriteFocused: Boolean = false
    var job: Job? = null

    fun cancelJob() {
        job?.cancel()
        job = null
    }

    fun replaceJob(next: Job) {
        job?.cancel()
        job = next
    }
}

internal object DetailRegionFocus {
    const val LINE_ROW = "detail-line-row"

    fun isLineTarget(target: String): Boolean =
        target == "detail-first-line" || target.startsWith("detail-line-")

    /** When DPAD_DOWN arrives while an asynchronous scroll up to a detached line
     * row is still mid-flight (before the line button itself acquires focus),
     * cancel the in-flight UP move and route directly back into the episode row. */
    fun shouldInterceptPendingLineDown(
        screen: String,
        keyCode: Int,
        isKeyDown: Boolean,
        pendingJobActive: Boolean,
        focusId: String,
        focusedTarget: String?
    ): Boolean = screen == "detail" &&
        isKeyDown &&
        keyCode == KeyEvent.KEYCODE_DPAD_DOWN &&
        pendingJobActive &&
        isLineTarget(focusId) &&
        focusedTarget != focusId

    /** Attach the target's LazyColumn item before requesting it; caller cancels superseded moves. */
    suspend fun move(
        list: LazyListState,
        target: FocusRequester,
        down: Boolean,
        targetKey: Any? = null,
        isFocused: () -> Boolean = { true }
    ) {
        if (tryFocus(target, isFocused)) return
        repeat(16) {
            val visible = list.layoutInfo.visibleItemsInfo
            val match = targetKey?.let { key -> visible.firstOrNull { it.key == key } }
            val next = when {
                match != null -> match.index
                down -> (visible.lastOrNull()?.index ?: return) + 1
                else -> list.firstVisibleItemIndex - 1
            }
            val canScroll = next in 0 until list.layoutInfo.totalItemsCount
            if (canScroll) list.scrollToItem(next)
            withFrameNanos { }
            if (tryFocus(target, isFocused)) return
            if (match == null && !canScroll) return
        }
    }

    private fun tryFocus(target: FocusRequester, isFocused: () -> Boolean): Boolean =
        runCatching { target.requestFocus(); true }.getOrDefault(false) && isFocused()
}
