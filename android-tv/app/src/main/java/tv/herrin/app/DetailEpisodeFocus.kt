package tv.herrin.app

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged

/** The row survives leaving detail. Only an explicit return or D-pad entry
 * moves focus. Publishing new metadata alone can never start a move. */
internal class DetailEpisodeFocus {
    val row = LazyListState()
    private val card = PlacedFocusRequester()
    private var focused = false

    fun entry(index: Int, selected: Int): Modifier {
        if (index != selected) return Modifier
        return card.modifier().onFocusChanged { focused = it.isFocused }
    }

    fun tryImmediate(activeIndex: Int): Boolean {
        if (activeIndex < 0) return false
        if (row.layoutInfo.visibleItemsInfo.none { it.index == activeIndex }) return false
        return if (runCatching { card.request() }.getOrDefault(false) && focused) {
            RuntimeDiagnostics.record("FOCUS", "DETAIL_CARD_RESTORED", "INDEX" to activeIndex.toLong())
            true
        } else false
    }

    suspend fun restore(column: LazyListState, index: () -> Int) {
        var requested = -1
        repeat(24) {
            withFrameNanos { }
            val activeIndex = index()
            if (activeIndex < 0) return@repeat
            if (requested != activeIndex && row.layoutInfo.visibleItemsInfo.none { it.index == activeIndex }) {
                requested = activeIndex
                row.requestScrollToItem(activeIndex)
                return@repeat
            }
            if (runCatching { card.request() }.getOrDefault(false) && focused) {
                RuntimeDiagnostics.record("FOCUS", "DETAIL_CARD_RESTORED", "INDEX" to activeIndex.toLong())
                return
            }
            val visible = column.layoutInfo.visibleItemsInfo
            if (visible.none { it.key == ROW } && visible.isNotEmpty()) {
                val next = if (visible.any { it.key == CAST }) column.firstVisibleItemIndex - 1
                    else visible.last().index + 1
                if (next in 0 until column.layoutInfo.totalItemsCount) column.scrollToItem(next)
            }
        }
        RuntimeDiagnostics.record("FOCUS", "DETAIL_CARD_UNAVAILABLE")
    }

    companion object {
        const val ROW = "detail-version-row"
        const val CAST = "detail-people-row"
        fun index(entries: List<PlaybackEpisode>, episode: Int, line: String): Int {
            val exact = entries.indexOfFirst { it.number == episode && it.lines.any { option -> option.id == line } }
            if (exact >= 0) return exact
            return entries.indexOfFirst { it.lines.isNotEmpty() }
        }
    }
}
