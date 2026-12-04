package tv.herrin.app

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.referentialEqualityPolicy
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import kotlinx.coroutines.flow.first

/** The current placed node is the authority. Lazy items and popup windows can
 * detach between frames even while their composition-owned state is retained. */
internal class PlacedFocusRequester(val requester: FocusRequester = FocusRequester()) {
    private var coordinates by mutableStateOf<LayoutCoordinates?>(null, referentialEqualityPolicy())

    fun modifier(): Modifier = Modifier.focusRequester(requester).onGloballyPositioned { coordinates = it }

    fun request(): Boolean {
        if (coordinates?.isAttached != true) return false
        requester.requestFocus()
        return true
    }

    suspend fun awaitAndRequest() {
        snapshotFlow { coordinates?.isAttached == true }.first { it }
        request()
    }
}
