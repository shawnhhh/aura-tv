package tv.herrin.app

/** The existing activation mutex serializes calls. A dead Binder is not
 * evidence about the availability of any of the sites in its JAR. */
internal class SpiderActivationRecovery(private val now: () -> Long) {
    private data class Failure(val count: Int, val at: Long)
    private val failures = linkedMapOf<String, Failure>()

    fun recovering(key: String): Boolean = failures.containsKey(key)

    // Null means this JAR is still cooling down after successive cold starts
    // died. Successful activations, other JARs and explicit playback do not wait.
    fun delayBefore(key: String): Long? {
        val failure = failures[key] ?: return 0L
        val age = (now() - failure.at).coerceAtLeast(0)
        if (failure.count >= 3 && age < 6_000L) return null
        val grace = if (failure.count == 1) 400L else 900L
        return (grace - age).coerceAtLeast(0)
    }

    /** Authorize just one recovery of a search warmup on the first observed
     * transport loss. Never retry plugin, authorization or player errors. */
    fun lost(key: String): Boolean {
        val time = now()
        val last = failures.remove(key)
        val count = if (last == null || time - last.at > 12_000L) 1 else minOf(last.count + 1, 3)
        if (failures.size >= 48) failures.remove(failures.keys.first())
        failures[key] = Failure(count, time)
        return count == 1
    }

    fun healthy(key: String) { failures.remove(key) }
}
