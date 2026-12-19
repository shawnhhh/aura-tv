package tv.herrin.app

import androidx.compose.runtime.Composable
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import kotlin.reflect.KProperty

/**
 * Tracks the last focused TV control tag across navigation and configuration changes
 * without backed Compose Snapshot state. Mutating [value] on every D-pad move therefore
 * never invalidates the enclosing screen composable, while still emitting focus diagnostics.
 */
internal class FocusIdTracker(initial: String) {
    var value: String = initial
        private set
    private var contextProvider: () -> Pair<String, String> = { "" to "" }

    fun bindContext(provider: () -> Pair<String, String>) {
        contextProvider = provider
    }

    operator fun getValue(thisRef: Any?, property: KProperty<*>): String = value

    operator fun setValue(thisRef: Any?, property: KProperty<*>, next: String) {
        if (value == next) return
        value = next
        val (screen, category) = contextProvider()
        if (screen.isNotEmpty()) {
            RuntimeDiagnostics.record("FOCUS", "VISIBLE_TARGET", identity = "$screen:$category:$next")
        }
    }

    companion object {
        val Saver: Saver<FocusIdTracker, String> = Saver(
            save = { it.value },
            restore = { FocusIdTracker(it) }
        )
    }
}

@Composable
internal fun rememberFocusIdTracker(
    initial: String,
    screenProvider: () -> String,
    categoryProvider: () -> String
): FocusIdTracker {
    val tracker = rememberSaveable(saver = FocusIdTracker.Saver) { FocusIdTracker(initial) }
    tracker.bindContext { screenProvider() to categoryProvider() }
    return tracker
}
