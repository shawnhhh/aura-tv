package tv.herrin.app

import android.util.Log
import java.util.ArrayDeque

/**
 * Process-local bounded event ring. Only fixed host-defined codes and integers
 * may enter this journal; do not pass URLs, source names, cookies or exceptions.
 */
internal object HerrinPlaybackDiagnosticJournal {
    private val events = ArrayDeque<String>(256)
    private val stageCodes = setOf("LOOKUP", "SOURCE", "SPIDER", "PROXY", "MEDIA3", "RECOVERY", "CONFIG", "PERSONAL")
    private val eventCode = Regex("[A-Z][A-Z0-9_]{1,63}")
    private val detailCode = Regex("[A-Z][A-Z0-9_]{1,31}(?:=[0-9]{1,12})?(?: [A-Z][A-Z0-9_]{1,31}=[0-9]{1,12}){0,3}")
    @Synchronized fun record(stage: String, event: String, detail: String = "", session: String? = PlaybackDiagnosticSession.id()) {
        if (stage !in stageCodes || !eventCode.matches(event)) return
        val safe = detail.takeIf { it.isNotBlank() && detailCode.matches(it) }
        val safeSession = session?.takeIf { it.matches(Regex("[a-f0-9-]{36}")) }
        val line = "T+${(System.nanoTime() / 1_000_000)}ms " + (safeSession?.let { "SID=$it " } ?: "") + "$stage $event" +
            (safe?.let { " $it" } ?: "")
        if (events.size == 256) events.removeFirst()
        events.addLast(line)
        val module = when {
            event.startsWith("AUTH_") || event.startsWith("ACTIVITY_FOREGROUND_") -> "AUTHORIZATION"
            stage == "LOOKUP" -> "DETAIL"
            stage == "PERSONAL" -> if (event.startsWith("SCRAPE")) "SCRAPING" else "PERSONAL"
            stage == "CONFIG" -> if (event.startsWith("BROWSE") || event.startsWith("MODULE")) "NAVIGATION" else "SETTINGS"
            else -> "PLAYBACK"
        }
        val fields = safe.orEmpty().split(' ').mapNotNull { field ->
            field.substringAfter('=', "").toLongOrNull()?.let { field.substringBefore('=') to it }
        }
        RuntimeDiagnostics.record(module, event, *fields.toTypedArray(), session = safeSession,
            level = if (event.contains("FAILED") || event.contains("ERROR") || event.contains("REJECTED")) "WARN" else "INFO")
        // Diagnostics must not turn an accepted source result into a failure.
        // The bounded ring remains available if Android logging is unavailable
        // (including plain JVM discovery tests).
        runCatching { Log.i("HerrinPlaybackDiag", line) }
    }
    @Synchronized fun export(): String =
        "HERRIN PLAYBACK DIAGNOSTICS (SAFE / NO TOKENS)\n" +
            events.joinToString("\n").ifBlank { "NO_EVENTS" }
    @Synchronized fun clear() { events.clear() }
}
