package tv.herrin.app

import java.net.SocketTimeoutException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test

class PersonalDirectory77Test {
    private fun account(port: Int) = PersonalConnections.Connection("fixture", "Library", "http",
        "localhost",port,"test","local-only","",false,true,"root")

    @Test fun validatedRootIsForExactlyOneSavedAccountAndSubtree() {
        val c = account(1234)
        val rows = listOf(PersonalRemoteFile("root/a.mkv",false,10,"v1"))
        val validated = ValidatedDirectory(c, rows)
        assertEquals(rows, validated.forScan(c,"root"))
        for (other in listOf(c.copy(id="new"),c.copy(protocol="https"),c.copy(port=1235),
                c.copy(username="different"),c.copy(password="revoked"),c.copy(enabled=false),
                c.copy(basePath="elsewhere"),c.copy(rootPath="dir"))) assertNull(validated.forScan(other,"root"))
        assertNull(validated.forScan(c,"root/child"))
        assertNull(ValidatedDirectory(c,listOf(rows.single().copy(path="root2/film.mp4"))).forScan(c,"root"))
        assertTrue(scanFailureNotice(listOf("timeout"))!!.contains("超时"))
        assertNull(scanFailureNotice(listOf("complete")))
    }

    @Test fun stalledDavHeadersRecoverOnceOnTheSameDirectory() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val xml = """<d:multistatus xmlns:d="DAV:"><d:response><d:href>/root/S01E01.mkv</d:href>
                <d:propstat><d:prop><d:resourcetype/></d:prop></d:propstat></d:response></d:multistatus>"""
            server.enqueue(MockResponse().setResponseCode(207).setHeadersDelay(5,TimeUnit.SECONDS).setBody(xml))
            server.enqueue(MockResponse().setResponseCode(207).setBody(xml))
            var retries = 0
            val budget = WebDavScanBudget { retries++ }
            PersonalRemoteFiles.Session(account(server.port), "root",budget).use { remote ->
                assertEquals("root/S01E01.mkv",remote.list("root").single().path)
                assertEquals(1,retries)
                assertEquals(2,server.requestCount)
                repeat(2) {
                    val req = server.takeRequest()
                    assertEquals("PROPFIND",req.method)
                    assertEquals("/root/",req.path)
                    assertEquals("1",req.getHeader("Depth"))
                }
                var calls = 0
                try {
                    budget.read<Unit> { slow -> assertTrue(slow); calls++; throw SocketTimeoutException() }
                    fail("second directory may not start another retry")
                } catch (_: SocketTimeoutException) { assertEquals(1,calls) }
            }
        }
    }

    @Test fun deniedOrCancelledRequestsNeverRetry() = runBlocking {
        var retries = 0
        val budget = WebDavScanBudget { retries++ }
        for (status in listOf(401,403,404,429,503)) {
            try { budget.read<Unit> { throw SourceHttpFailure(status) }; fail("denial") }
            catch (e: SourceHttpFailure) { assertEquals(status,e.code) }
        }
        var reads = 0
        val operation = launch {
            budget.read<Unit> {
                reads++
                cancel()
                throw SocketTimeoutException()
            }
        }
        operation.join()
        assertTrue(operation.isCancelled)
        assertEquals(1,reads)
        assertEquals(0,retries)
    }
}
