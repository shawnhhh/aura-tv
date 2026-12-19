package tv.herrin.app

import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test

class DiagnosticExportJobTest {
    @Test fun slowPreparationAndSlowTransferHaveSeparateDeadlinesAndTicketCanBeReissued() {
        var now = 0L
        val compressed = CountDownLatch(1)
        val prepare = CountDownLatch(1)
        val started = CountDownLatch(1)
        val file = File.createTempFile("herrin-zip-test", ".zip").apply { writeText("archive-body") }
        DiagnosticExportJob(clock = { now }, generate = { _, _, _, phase ->
            started.countDown()
            assertTrue(prepare.await(5, TimeUnit.SECONDS))
            phase()
            file
        }, event = { code, _, _, _ -> if (code == "ZIP_READY") compressed.countDown() }).use { jobs ->
            val job = jobs.start("", true)!!
            assertTrue(started.await(5, TimeUnit.SECONDS))
            now += 121_000
            assertTrue(jobs.keepsSession())
            assertEquals(DiagnosticExportJob.Phase.COLLECTING, jobs.status(job.id)?.phase)
            assertNull(jobs.start("", false))
            prepare.countDown()
            assertTrue(compressed.await(5, TimeUnit.SECONDS))
            val ticket = jobs.ticket(job.id)!!
            now += 120_000
            assertNull(jobs.redeem(ticket))
            val first = jobs.ticket(job.id)!!
            val transfer = jobs.redeem(first)!!
            assertNull(jobs.redeem(first))
            now += 180_000
            assertEquals(DiagnosticExportJob.Phase.DOWNLOADING, jobs.status(job.id)?.phase)
            jobs.finish(transfer, false, 1, java.io.IOException("controlled socket disconnect"))
            assertTrue(file.exists())
            val retry = jobs.redeem(jobs.ticket(job.id)!!)!!
            assertEquals("archive-body", retry.stream.reader().readText())
            jobs.finish(retry, true, retry.bytes, null)
            assertFalse(file.exists())
            assertEquals(DiagnosticExportJob.Phase.SENT, jobs.status(job.id)?.phase)
        }
    }

    @Test fun revocationDeletesPreparedFileAndInvalidatesUnusedTicket() {
        val ready = CountDownLatch(1)
        val file = File.createTempFile("herrin-zip-test", ".zip")
        val jobs = DiagnosticExportJob(generate = { _, _, _, phase -> phase(); file },
            event = { code, _, _, _ -> if (code == "ZIP_READY") ready.countDown() })
        jobs.use {
            val job = jobs.start("", false)!!
            assertTrue(ready.await(5, TimeUnit.SECONDS))
            val ticket = jobs.ticket(job.id)!!
            jobs.close()
            assertFalse(file.exists())
            assertNull(jobs.redeem(ticket))
            assertFalse(jobs.keepsSession())
        }
    }
}
