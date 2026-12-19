package tv.herrin.app

import java.io.File
import java.io.InputStream
import java.util.UUID
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future

/** Owns a single report and one redeemable download ticket for the paired server. */
internal class DiagnosticExportJob(
    private val clock: () -> Long = { System.nanoTime() / 1_000_000 },
    private val worker: ExecutorService = Executors.newSingleThreadExecutor { action ->
        Thread(action, "herrin-zip-export").apply { isDaemon = true }
    },
    private val generate: (String, String, Boolean, () -> Unit) -> File,
    private val event: (String, String, Long, Throwable?) -> Unit
) : AutoCloseable {
    enum class Phase { COLLECTING, COMPRESSING, READY, DOWNLOADING, SENT, FAILED }
    data class State(val id: String, val phase: Phase, val failure: String? = null, val bytes: Long = 0)
    data class Download(val id: String, val stream: InputStream, val bytes: Long)

    private class Job(val id: String, var until: Long, val leaseEnd: Long) {
        var phase = Phase.COLLECTING
        var failure: String? = null
        var ticket: String? = null
        var ticketUntil = 0L
        var file: File? = null
        var transfer: Download? = null
        var worker: Future<*>? = null
        val state get() = State(id, phase, failure, file?.length() ?: 0)
    }

    private var job: Job? = null
    private var closed = false

    @Synchronized fun start(operation: String, includeMedia: Boolean): State? {
        reap()
        if (closed || job?.phase in setOf(Phase.COLLECTING, Phase.COMPRESSING, Phase.DOWNLOADING)) return null
        clear()
        val now = clock()
        val current = Job(UUID.randomUUID().toString(), now + GENERATION_MS, now + MAX_EXPORT_MS)
        job = current
        event("ZIP_AUTHORIZED", current.id, if (includeMedia) 1 else 0, null)
        current.worker = worker.submit {
            try {
                val archive = generate(current.id, operation, includeMedia) {
                    synchronized(this) {
                        if (job !== current || current.phase != Phase.COLLECTING)
                            throw InterruptedException("Export retired")
                        current.phase = Phase.COMPRESSING
                    }
                }
                synchronized(this) {
                    if (job !== current || current.phase == Phase.FAILED || clock() >= current.until) {
                        archive.delete()
                        return@synchronized
                    }
                    current.file = archive
                    current.phase = Phase.READY
                    current.until = minOf(current.leaseEnd, clock() + READY_MS)
                    event("ZIP_READY", current.id, archive.length(), null)
                }
            } catch (failure: Exception) {
                synchronized(this) {
                    if (job === current && current.phase != Phase.FAILED) {
                        val stage = current.phase.name
                        current.phase = Phase.FAILED
                        current.failure = stage
                        current.until = minOf(current.leaseEnd, clock() + READY_MS)
                        event("ZIP_FAILED_$stage", current.id, 0, failure)
                    }
                }
            }
        }
        return current.state
    }

    @Synchronized fun status(id: String): State? {
        reap()
        return job?.takeIf { it.id == id }?.state
    }

    @Synchronized fun ticket(id: String): String? {
        reap()
        val current = job?.takeIf { it.id == id && it.phase == Phase.READY } ?: return null
        val now = clock()
        if (now >= current.ticketUntil) current.ticket = null
        current.ticketUntil = minOf(current.until, now + TICKET_MS)
        return current.ticket ?: UUID.randomUUID().toString().also { current.ticket = it }
    }

    @Synchronized fun redeem(ticket: String): Download? {
        reap()
        val current = job?.takeIf { it.phase == Phase.READY && it.ticket == ticket && clock() < it.ticketUntil }
            ?: return null
        current.ticket = null
        val file = checkNotNull(current.file)
        return try {
            Download(current.id, file.inputStream(), file.length()).also {
                current.phase = Phase.DOWNLOADING
                current.until = minOf(current.leaseEnd, clock() + TRANSFER_MS)
                current.transfer = it
            }
        } catch (failure: java.io.IOException) {
            current.phase = Phase.FAILED
            current.failure = "FILE"
            event("ZIP_FILE_FAILED", current.id, 0, failure)
            null
        }
    }

    @Synchronized fun finish(download: Download, sent: Boolean, bytes: Long, failure: Throwable?) {
        val current = job?.takeIf { it.transfer === download } ?: return
        current.transfer = null
        runCatching { download.stream.close() }
        current.until = minOf(current.leaseEnd, clock() + READY_MS)
        if (sent) {
            current.phase = Phase.SENT
            current.file?.delete()
            current.file = null
        } else current.phase = Phase.READY
        event(if (sent) "ZIP_TRANSFER_COMPLETE" else "ZIP_TRANSFER_INTERRUPTED", current.id, bytes, failure)
    }

    @Synchronized fun keepsSession(): Boolean {
        reap()
        return job?.phase in setOf(Phase.COLLECTING, Phase.COMPRESSING, Phase.READY, Phase.DOWNLOADING,
            Phase.SENT, Phase.FAILED)
    }

    private fun reap() {
        val current = job ?: return
        if (clock() < current.until) return
        if (clock() >= current.leaseEnd) {
            event("ZIP_LEASE_EXPIRED", current.id, 0, null)
            clear()
        } else if (current.phase == Phase.COLLECTING || current.phase == Phase.COMPRESSING) {
            current.failure = "TIMEOUT"
            current.phase = Phase.FAILED
            current.until = minOf(current.leaseEnd, clock() + READY_MS)
            current.worker?.cancel(true)
            event("ZIP_GENERATION_TIMEOUT", current.id, 0, null)
        } else if (current.phase == Phase.DOWNLOADING) {
            event("ZIP_TRANSFER_TIMEOUT", current.id, 0, null)
            current.transfer?.let { runCatching { it.stream.close() } }
            current.transfer = null
            current.phase = Phase.READY
            current.until = minOf(current.leaseEnd, clock() + READY_MS)
        } else clear()
    }

    @Synchronized fun clear() {
        val current = job ?: return
        job = null
        current.worker?.cancel(true)
        current.transfer?.let { runCatching { it.stream.close() } }
        current.file?.delete()
    }

    @Synchronized override fun close() {
        closed = true
        clear()
        worker.shutdownNow()
    }

    companion object {
        private const val MAX_EXPORT_MS = 45 * 60_000L
        private const val GENERATION_MS = 15 * 60_000L
        private const val TRANSFER_MS = 20 * 60_000L
        private const val READY_MS = 10 * 60_000L
        private const val TICKET_MS = 2 * 60_000L
    }
}
