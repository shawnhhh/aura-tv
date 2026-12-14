package tv.herrin.app

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.InterruptedIOException
import java.net.SocketTimeoutException

/** In-memory result from this save request only. Never cross a connection, credential or root change. */
internal class ValidatedDirectory(
    private val account: PersonalConnections.Connection,
    private val files: List<PersonalRemoteFile>
) {
    fun forScan(saved: PersonalConnections.Connection, path: String): List<PersonalRemoteFile>? {
        if (!saved.enabled || path != saved.rootPath || account != saved) return null
        return files.takeIf { entries ->
            entries.all { it.path != path && PersonalStoragePolicy.contains(path,it.path) }
        }
    }
}

/** Only DAV directory reads use the slow path. A scan can repeat one idempotent
 * PROPFIND in total, including on a large tree. Interactive browsing stays short. */
internal class WebDavScanBudget(private val retrying: () -> Unit) {
    private var slow = false

    suspend fun <T> read(list: suspend (Boolean) -> T): T {
        currentCoroutineContext().ensureActive()
        try {
            return list(slow)
        } catch (failure: InterruptedIOException) {
            currentCoroutineContext().ensureActive()
            if (slow || !timedOut(failure)) throw failure
            slow = true
            retrying()
            currentCoroutineContext().ensureActive()
            return list(true)
        }
    }

    companion object {
        fun timedOut(failure: Throwable) = failure is SocketTimeoutException ||
            failure is InterruptedIOException && failure.message == "timeout"
    }
}

internal fun scanFailureNotice(states: List<String>): String? = when {
    "timeout" in states -> "目录读取超时，请在媒体库管理中重新扫描"
    "offline" in states -> "目录读取失败，请检查连接后重新扫描"
    "cancelled" in states -> "扫描已取消，可在媒体库管理中重新扫描"
    else -> null
}
