package tv.herrin.app

/** Completing a Deferred on Main.immediate can run the caller's finally block
 * (including removal and a new bind) before complete() returns. */
internal fun <K,V> MutableMap<K,V>.takeWaiters(): List<V> = values.toList().also { clear() }
internal fun <V> MutableList<V>.takeWaiters(): List<V> = toList().also { clear() }

/** Only local construction failures can invalidate a shared loader.
 * Do not make retry decisions from strings supplied by a provider. */
internal enum class SpiderBootFault(val shared: Boolean = false) {
    JNI(true), LINKAGE(true), INITIALIZER(true), CONSTRUCTOR(true), SITE_INIT(true),
    JAR, CLASS_MISSING, NETWORK, DENIED, OTHER;
    companion object {
        fun from(error: Throwable, phase: SpiderStartupTrace.Stage?): SpiderBootFault {
            val chain = generateSequence(error) { it.cause }.take(8).toList()
            return when {
                chain.any { it is SecurityException || it is java.security.GeneralSecurityException } -> DENIED
                chain.any { it is java.io.IOException } -> NETWORK
                phase == SpiderStartupTrace.Stage.DOWNLOAD -> JAR
                chain.any { it is UnsatisfiedLinkError } -> JNI
                chain.any { it is ClassNotFoundException } -> CLASS_MISSING
                chain.any { it is LinkageError } -> LINKAGE
                error !is SpiderInitializationFailure -> OTHER
                phase == SpiderStartupTrace.Stage.INITIALIZER -> INITIALIZER
                phase == SpiderStartupTrace.Stage.CONSTRUCT -> CONSTRUCTOR
                phase == SpiderStartupTrace.Stage.SPIDER_INIT -> SITE_INIT
                else -> OTHER
            }
        }
    }
}

/** Access only under the existing request mutex. An isolated bad site never
 * resets a healthy warehouse. Bound recovery across consecutive page visits. */
internal class SpiderBindingRecovery(private val now: () -> Long) {
    private data class Record(val site: String, val fault: SpiderBootFault, val at: Long)
    private val recent = linkedMapOf<String, Record>()
    private val lastReset = linkedMapOf<String, Long>()

    fun healthy(key: String) { recent.remove(key) }

    fun shouldRebind(key: String, site: String, fault: SpiderBootFault): Boolean {
        if (!fault.shared || site.isBlank()) { healthy(key); return false }
        val time = now()
        val first = recent.remove(key)
        if (recent.size >= 48) recent.remove(recent.keys.first())
        recent[key] = Record(site,fault,time)
        return first != null && first.site != site && first.fault == fault &&
            time - first.at in 0..12_000L && lastReset[key]?.let { time - it >= 60_000L } != false
    }

    fun rebound(key: String) {
        healthy(key)
        lastReset.remove(key)
        if (lastReset.size >= 48) lastReset.remove(lastReset.keys.first())
        lastReset[key] = now()
    }
}
