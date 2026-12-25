package tv.herrin.app

import android.app.ActivityManager
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/** Real Messenger/DEX/OS process recovery; the fixture deliberately ignores Thread.interrupt(). */
class P0SpiderDeadlineRecoveryTest {
    private val inst=InstrumentationRegistry.getInstrumentation()
    @Test fun revokedConfigurationCannotStartAnOldSearchUnderNewConsent()=runBlocking {
        val bridge=TvBoxSpiderBridge(inst.targetContext)
        val site=TvBoxSite("fixture",true,key="revoked",spiderApi="csp_Fixture")
        val config=TvBoxConfig.Single(listOf(site),emptyList(),true)
        val old=bridge.configurationTicket()
        bridge.close()
        val result=withContext(SpiderSearchAuthority(old)){bridge.browse(site,config,searchOnly=true)}
        assertTrue(result is SpiderResult.Failure)
        assertTrue((result as SpiderResult.Failure).message.contains("配置已改变"))
        assertEquals(0,withContext(Dispatchers.Main.immediate){bridge.pendingSearchRequests()})
    }
    private fun cacheJar(context:Context):Pair<File,String>{
        val bytes=inst.context.assets.open("m467-spider.jar").use{it.readBytes()}
        val hash=MessageDigest.getInstance("MD5").digest(bytes).joinToString(""){"%02x".format(it)}
        val file=File(File(context.codeCacheDir,"herrin-spider").apply{mkdirs()},"$hash.jar")
        file.delete();file.writeBytes(bytes);check(file.setReadOnly())
        return file to "https://example.invalid/original-fixture.jar;md5;$hash"
    }
    @Test fun firstBrokenSiteDoesNotLeaveNextApprovedSiteWithAClosedProxy() = runBlocking {
        val context = inst.targetContext
        val (file,jar) = cacheJar(context)
        val first = TvBoxSite("missing",true,key="missing",spiderApi="csp_AbsentFromFixture")
        val second = TvBoxSite("approved",true,key="sibling",spiderApi="csp_Fixture")
        val config = TvBoxConfig.Single(listOf(first,second),emptyList(),true,spiderJar=jar)
        val worker = TvBoxSpiderWorker(context)
        try {
            val failure = worker.browse(first,config,loadHome=false) as SpiderResult.Failure
            assertEquals(SpiderBootFault.CLASS_MISSING,failure.bootFault)
            assertTrue(worker.browse(second,config,loadHome=false) is SpiderResult.Ready)
            val found = (worker.search(second,"Original synthetic fixture") as SpiderResult.Ready).value.single()
            val film = (worker.details(found) as SpiderResult.Ready).value
            for (episode in 1..2) {
                val ready = worker.play(film,episode,"spider-0",true) as PlaybackResult.Ready
                val request = java.net.URL(ready.media.uri).openConnection() as java.net.HttpURLConnection
                try {
                    request.connectTimeout = 3000
                    request.readTimeout = 3000
                    assertEquals(200,request.responseCode)
                    assertTrue(request.inputStream.use { it.read() } >= 0)
                } finally { request.disconnect() }
            }
        } finally { worker.close(); file.delete() }
    }
    @Test fun searchActivationNeverCallsHomeAndStillPublishesSignedSearchResults()=runBlocking {
        val state=ConcurrentHashMap<String,Any>().apply{listOf("inits","destroys","homes","searches","bootstraps").forEach{put(it,AtomicInteger())}}
        val context=object:ContextWrapper(inst.targetContext){override fun getSystemService(name:String):Any?=
            if(name=="herrin.fixture.lifecycle")state else super.getSystemService(name)}
        val (file,jar)=cacheJar(context)
        val site=TvBoxSite("original",true,key="p0-search-only",spiderApi="csp_Fixture")
        val config=TvBoxConfig.Single(listOf(site),emptyList(),true,spiderJar=jar)
        val worker=TvBoxSpiderWorker(context)
        try{
            val runtime = java.util.concurrent.locks.ReentrantReadWriteLock(true)
            val first = SpiderActivationAccess(runtime)
            val activated=worker.browse(site,config,loadHome=false,access=first) as SpiderResult.Ready
            assertFalse(first.shared)
            assertTrue(activated.value.isEmpty());assertEquals(0,(state["homes"] as AtomicInteger).get())
            val found=worker.search(site,"Original synthetic fixture") as SpiderResult.Ready
            assertEquals(1,found.value.size)
            assertTrue(worker.details(found.value.single()) is SpiderResult.Ready)
            val sibling = site.copy(key = "p0-sibling", spiderApi = "csp_Sibling")
            val both = config.copy(sites = listOf(site, sibling))
            val access = SpiderActivationAccess(runtime)
            // Hold the same read lock a slow in-flight search would own.
            runtime.readLock().lock()
            try {
                val added = withTimeout(5_000) { worker.browse(sibling,both,loadHome=false,access=access) }
                assertTrue(added is SpiderResult.Ready)
                assertTrue(access.shared)
                val other = worker.searchWarmSiteBlocking(sibling, "Synthetic sibling") as SpiderResult.Ready
                assertEquals("sibling",other.value.films.single().spiderVodId)
                val original = worker.searchWarmSiteBlocking(site, "Original synthetic fixture") as SpiderResult.Ready
                assertEquals("fixture",original.value.films.single().spiderVodId)
            } finally { runtime.readLock().unlock() }
            val reselect = SpiderActivationAccess(runtime)
            assertTrue(worker.browse(site,both,loadHome=false,access=reselect) is SpiderResult.Ready)
            assertFalse(reselect.shared)
            assertTrue(worker.details(found.value.single()) is SpiderResult.Ready)
        }finally{worker.close();file.delete()}
    }
    @Test fun uninterruptibleSixthNodeIsReapedAndSeventhGetsFreshProofProxyAndDecodedFrames()=runBlocking {
        val context=inst.targetContext
        val (file,jar)=cacheJar(context)
        val marker=File(context.filesDir,"p0-fixture-hang-entered").apply{delete()}
        val sixth=TvBoxSite("original sixth",true,key="p0-sixth",spiderApi="csp_Fixture")
        val seventh=sixth.copy(key="p0-seventh")
        val config=TvBoxConfig.Single(listOf(sixth,seventh),emptyList(),true,spiderJar=jar)
        val bridge=TvBoxSpiderBridge(context)
        val manager=context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        fun child()=manager.runningAppProcesses.orEmpty().firstOrNull{it.processName=="${context.packageName}:spider"}?.pid
        try{
            assertTrue(bridge.browse(sixth,config,searchOnly=true) is SpiderResult.Ready)
            val old=(bridge.search(sixth,"Original synthetic fixture") as SpiderResult.Ready).value.single()
            val oldDetail=(bridge.details(old) as SpiderResult.Ready).value
            val oldPid=requireNotNull(child());assertNotEquals(android.os.Process.myPid(),oldPid)
            val mainPid=android.os.Process.myPid()
            val hung=async(Dispatchers.Default){withTimeoutOrNull(1200){withContext(SpiderRequestBudget(4000)){
                bridge.search(sixth,"__HERRIN_TEST_IGNORE_INTERRUPT__")
            }}}
            withTimeout(1000){while(!marker.exists())delay(10)}
            assertNull(hung.await())
            val cancelledAt=android.os.SystemClock.elapsedRealtime()
            val remainingChild=if(child()==oldPid)1 else 0
            assertEquals(0,withContext(Dispatchers.Main.immediate){bridge.pendingSearchRequests()})
            withTimeout(5000){while(child()==oldPid)delay(25)}
            val reapedMs=android.os.SystemClock.elapsedRealtime()-cancelledAt
            assertEquals(mainPid,android.os.Process.myPid())
            val recovered=withTimeout(6000){bridge.browse(seventh,config,searchOnly=true)}
            assertTrue("Fresh seventh node activation: $recovered",recovered is SpiderResult.Ready)
            assertNotEquals(oldPid,child())
            assertTrue(bridge.details(oldDetail) is SpiderResult.Failure)
            assertTrue(bridge.play(oldDetail,1,"spider-0",true) is PlaybackResult.Unavailable)
            val found=(bridge.search(seventh,"Original synthetic fixture") as SpiderResult.Ready).value.single()
            val fresh=(bridge.details(found) as SpiderResult.Ready).value
            assertEquals(seventh.key,fresh.spiderOrigin?.site)
            val media=bridge.play(fresh,1,"spider-0",true) as? PlaybackResult.Ready
                ?:throw AssertionError("Fresh source must resolve under its own proxy authority")
            assertTrue(HerrinRemoteMediaProbe(authorizeLocal={tv.herrin.app.nativeplayback.FongMiSessionAuthorization.isApproved(it,seventh.key)}).canRead(media.media))
            ActivityScenario.launch<PlaybackTestActivity>(Intent(context,PlaybackTestActivity::class.java).putExtra("fixture",media.media.uri)).use{scenario->
                var frames=0;var failure:String?=null
                val end=System.currentTimeMillis()+20_000
                while(frames<4 &&failure==null &&System.currentTimeMillis()<end){
                    scenario.onActivity{frames=it.player.videoDecoderCounters?.renderedOutputBufferCount?:0;failure=it.player.playerError?.errorCodeName}
                    if(frames<4)delay(80)
                }
                assertNull(failure);assertTrue("Fresh seventh node must decode actual synthetic video",frames>=4)
            }
            android.util.Log.i("HerrinSourceRecovery","uninterruptible_fixture_reaped=1 fresh_media_verified=1 old_proof_rejected=1 main_process_preserved=1 pending=0 child_after_cancel=$remainingChild child_after_recovery=0 cancel_to_exit_ms=$reapedMs physical_tcl=0")
            Unit
        }finally{bridge.close();marker.delete();file.delete()}
    }
    @Test fun blockedChildMessageLoopIsRetiredByHostBeforeItsOwnTenSecondWatchdog()=runBlocking {
        val context=inst.targetContext
        val (file,jar)=cacheJar(context)
        val marker=File(context.filesDir,"p0-fixture-main-blocked").apply{delete()}
        val sixth=TvBoxSite("blocked fixture",true,key="p0-blocked-sixth",spiderApi="csp_Fixture")
        val seventh=sixth.copy(key="p0-blocked-seventh")
        val config=TvBoxConfig.Single(listOf(sixth,seventh),emptyList(),true,spiderJar=jar)
        val bridge=TvBoxSpiderBridge(context)
        val manager=context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        fun child()=manager.runningAppProcesses.orEmpty().firstOrNull{it.processName==context.packageName+":spider"}?.pid
        val mainPid=android.os.Process.myPid()
        val before=SpiderHostRetirement.requests.get()
        try {
            assertTrue(bridge.browse(sixth,config,searchOnly=true) is SpiderResult.Ready)
            val oldPid=requireNotNull(child());assertNotEquals(mainPid,oldPid)
            val hung=async(Dispatchers.Default){withTimeoutOrNull(2000){withContext(SpiderRequestBudget(10_000)){
                bridge.search(sixth,"__HERRIN_TEST_BLOCK_MAIN__")
            }}}
            withTimeout(1500){while(!marker.exists())delay(10)}
            val mainCallback=CompletableDeferred<Unit>()
            android.os.Handler(android.os.Looper.getMainLooper()).post{mainCallback.complete(Unit)}
            withTimeout(1200){mainCallback.await()}
            assertNull(hung.await())
            val cancelledAt=android.os.SystemClock.elapsedRealtime()
            withTimeout(2500){while(child()==oldPid)delay(20)}
            val reapedMs=android.os.SystemClock.elapsedRealtime()-cancelledAt
            assertTrue("Parent must retire the child before its 10s internal watchdog",SpiderHostRetirement.requests.get()>before)
            assertEquals(mainPid,android.os.Process.myPid())
            assertEquals(0,withContext(Dispatchers.Main.immediate){bridge.pendingSearchRequests()})
            val recovered=withTimeout(6000){bridge.browse(seventh,config,searchOnly=true)}
            assertTrue("Fresh node after blocked child: $recovered",recovered is SpiderResult.Ready)
            val fresh=(bridge.search(seventh,"Original synthetic fixture") as SpiderResult.Ready).value.single()
            assertEquals(seventh.key,fresh.spiderOrigin?.site)
            android.util.Log.i("HerrinSourceRecovery","blocked_child_main_reaped_by_host=1 main_callback_alive=1 pending=0 cancel_to_exit_ms=$reapedMs physical_tcl=0")
            Unit
        }finally{bridge.close();marker.delete();file.delete()}
    }
}
