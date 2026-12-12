package tv.herrin.app

import kotlinx.coroutines.CancellationException
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.coroutineContext

/** Yield only at request boundaries. A playback lease never cancels an
 * in-flight Binder operation or closes the provider's proxy. */
internal class SpiderDiscoveryTurn(private val paused: () -> Boolean) : AbstractCoroutineContextElement(Key) {
    class Yield : CancellationException("Foreground playback owns the Spider")
    companion object Key : kotlin.coroutines.CoroutineContext.Key<SpiderDiscoveryTurn> {
        suspend fun beforeRequest() {
            if (coroutineContext[Key]?.paused?.invoke() == true) throw Yield()
        }
    }
}
