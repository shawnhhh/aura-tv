package tv.herrin.app

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.LazyListState
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.*
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

@Composable
internal fun PersonalLibraryShelves(shelves: List<HerrinMyLibrary.Shelf>, reduced: Boolean, restore: String,
                                    requester: (String) -> FocusRequester, focus: (Film, String) -> Unit,
                                    open: (Film, String, Boolean) -> Unit, correct: (Film) -> Unit) {
    val states = remember { mutableMapOf<String, LazyListState>() }
    val scope = rememberCoroutineScope()
    var move by remember { mutableStateOf<Job?>(null) }
    val current by rememberUpdatedState(shelves)
    fun tagsFor(shelf: HerrinMyLibrary.Shelf): List<String> =

            shelf.films.map { film ->
                if ((shelf.id == "history" || shelf.id == "favorites") && film.id.startsWith("personal-index:") ||
                    shelf.id == "favorites" && shelves.firstOrNull { it.id == "history" }?.films?.any { it.id == film.id } == true)
                    "my-${shelf.id}-${film.id}"
                else "card-${film.id}"
            }
    for (shelf in shelves) key(shelf.id) {
        val row = states.getOrPut(shelf.id) { LazyListState() }
        val tags = tagsFor(shelf)
        LaunchedEffect(Unit) {
            val target = tags.indexOf(restore)
            if (target >= 0) {
                if (row.layoutInfo.visibleItemsInfo.none { it.index == target }) row.scrollToItem(target)
                withFrameNanos { }
                runCatching { requester(restore).requestFocus() }
            }
        }
        Text(shelf.title, fontSize = 18.sp, fontWeight = FontWeight.SemiBold,
            modifier = Modifier.testTag(if (shelf.id == "history") "recent-heading" else "my-shelf-${shelf.id}"))
        LazyRow(state = row, contentPadding = PaddingValues(10.dp), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            items(shelf.films.zip(tags), key = { it.first.id }) { (film, tag) ->
                Poster(film, Modifier.testTag(tag).focusRequester(requester(tag))
                    .focusProperties { if (shelf.id == shelves.first().id) up = requester("my-manage-personal-sources") }
                    .onPreviewKeyEvent { event ->
                    if (event.type == KeyEventType.KeyDown && film.id.startsWith("personal-index:") &&
                        event.nativeKeyEvent.keyCode == android.view.KeyEvent.KEYCODE_MENU) {
                        correct(film)
                        true
                    } else if (event.type == KeyEventType.KeyDown &&
                        event.nativeKeyEvent.keyCode in setOf(android.view.KeyEvent.KEYCODE_DPAD_UP,
                            android.view.KeyEvent.KEYCODE_DPAD_DOWN)) {
                        val delta = if (event.nativeKeyEvent.keyCode == android.view.KeyEvent.KEYCODE_DPAD_UP) -1 else 1
                        val from = current.indexOfFirst { it.id == shelf.id }
                        val target = current.getOrNull(from + delta) ?: return@onPreviewKeyEvent false
                        val targetTag = tagsFor(target).first()
                        move?.cancel()
                        move = scope.launch {
                            states.getOrPut(target.id) { LazyListState() }.scrollToItem(0)
                            repeat(RemoteMotionPolicy.FOCUS_RETRY_FRAMES) {
                                withFrameNanos { }
                                if (current.none { it.id == target.id && tagsFor(it).firstOrNull() == targetTag }) return@launch
                                if (runCatching { requester(targetTag).requestFocus() }.isSuccess) return@launch
                            }
                        }
                        true
                    } else false
                }, reduced, onFocus = { focus(film, tag) }, onClick = { open(film, tag, shelf.id == "history") })
            }
        }
        Spacer(Modifier.height(18.dp))
    }
}
