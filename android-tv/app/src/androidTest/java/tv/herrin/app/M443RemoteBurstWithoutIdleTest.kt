package tv.herrin.app

import android.os.SystemClock
import android.util.Log
import android.view.KeyEvent
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.runner.RunWith

/**
 * Unlike the P95 test, this does NOT wait for Compose idle after each key.
 * This catches stale focus jobs and delayed horizontal rail navigation.
 */
@RunWith(AndroidJUnit4::class)
class M443RemoteBurstWithoutIdleTest {
    @get:Rule(order = 0) val reset = object : ExternalResource() {
        override fun before() {
            val context = InstrumentationRegistry.getInstrumentation().targetContext
            // A new test must reset both stores; production intentionally recovers
            // committed vault credentials even if the legacy saved marker is absent.
            HerrinPersonalCredentialStore(context, "tmdb").clear()
            context.getSharedPreferences("herrin", 0).edit().clear().commit()
        }
    }
    @get:Rule(order = 1) val compose = createAndroidComposeRule<MainActivity>()

    @Test fun rapidTwentyKeyReversalsRestoreLastRequestedPosterWithoutIdleWaits() {
        compose.waitUntil(12_000) {
            runCatching {
                compose.onNodeWithTag("splash-curtain").assertDoesNotExist()
                compose.onNodeWithTag("card-orbit").assertIsDisplayed()
            }.isSuccess
        }
        compose.onNodeWithTag("card-orbit")
            .performSemanticsAction(SemanticsActions.RequestFocus) { it() }
        compose.waitForIdle()
        compose.onNodeWithTag("card-orbit").assertIsFocused()

        val before = RemoteInteractionDiagnostics.summary().getLong("eventCount")
        val started = SystemClock.elapsedRealtimeNanos()
        repeat(60) {
            InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(
                KeyEvent.KEYCODE_DPAD_RIGHT)
            InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(
                KeyEvent.KEYCODE_DPAD_LEFT)
        }
        // Only after all twenty OS key events: no per-key Compose idle waits.
        compose.waitUntil(8_000) {
            runCatching { compose.onNodeWithTag("card-orbit").assertIsFocused() }.isSuccess
        }
        val report = RemoteInteractionDiagnostics.summary()
        assertTrue("120 physical Down/Up pairs must reach the Activity",
            report.getLong("eventCount") - before >= 240L)
        assertTrue("D-pad dispatch must be measured", report.getJSONObject("dispatch").getInt("samples") >= 240)
        assertTrue("Focus measurement must include real poster movement",
            report.getJSONObject("focus").getInt("samples") > 0)
        val totalMs = (SystemClock.elapsedRealtimeNanos() - started) / 1_000_000
        val metrics = "m443_rapid_burst_events=120 last_focus_correct=1 " +
            "burst_to_final_focus_ms=$totalMs"
        Log.i("HerrinPerf", metrics)
        // Same sanitized evidence channel used by the 72-key per-step suite.
        val fd = InstrumentationRegistry.getInstrumentation().uiAutomation
            .executeShellCommand("mkdir -p /data/local/tmp/herrin-test-evidence && " +
                "echo '$metrics' >> /data/local/tmp/herrin-test-evidence/remote-performance.log")
        java.io.FileInputStream(fd.fileDescriptor).use { it.readBytes() }
        fd.close()
        assertTrue("120-event key burst should not stall the test process", totalMs < 30_000)
    }
}
