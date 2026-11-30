package tv.herrin.app

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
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
    for (shelf in shelves) key(shelf.id) {
        val row = rememberLazyListState()
        val tags = remember(shelf) {
            shelf.films.map { film ->
                if ((shelf.id == "history" || shelf.id == "favorites") && film.id.startsWith("personal-index:") ||
                    shelf.id == "favorites" && shelves.firstOrNull { it.id == "history" }?.films?.any { it.id == film.id } == true)
                    "my-${shelf.id}-${film.id}"
                else "card-${film.id}"
            }
        }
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
                    } else false
                }, reduced, onFocus = { focus(film, tag) }, onClick = { open(film, tag, shelf.id == "history") })
            }
        }
        Spacer(Modifier.height(18.dp))
    }
}
