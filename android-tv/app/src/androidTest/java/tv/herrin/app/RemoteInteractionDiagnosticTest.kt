package tv.herrin.app

import android.util.Log
import android.view.KeyEvent
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource

/** Exercises app timing with injected OS events, independently of the pinned ABBA workload. */
class RemoteInteractionDiagnosticTest {
    @get:Rule(order = 0) val cleanPreferences = object : ExternalResource() {
        override fun before() {
            val context = InstrumentationRegistry.getInstrumentation().targetContext
            HerrinPersonalCredentialStore(context, "tmdb").clear()
            check(context.getSharedPreferences("herrin", 0).edit().clear().commit())
        }
    }
    @get:Rule(order = 1) val compose = createAndroidComposeRule<MainActivity>()

    @Test fun osKeyDeliveryFocusAndDrawAppearInTheSameTimeline() {
        val first = compose.onNodeWithTag("card-orbit")
        compose.waitUntil(12_000) {
            runCatching {
                compose.onNodeWithTag("splash-curtain").assertDoesNotExist()
                first.assertIsDisplayed()
            }.isSuccess
        }
        first.performSemanticsAction(SemanticsActions.RequestFocus) { it() }
        first.assertIsFocused()
        val before = RemoteInteractionDiagnostics.summary().getLong("eventCount")
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        repeat(4) {
            instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_RIGHT)
            compose.waitForIdle()
            instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_LEFT)
            first.assertIsFocused()
        }
        compose.waitUntil(5_000) {
            RemoteInteractionDiagnostics.summary().getJSONObject("focusCpuDraw").getInt("samples") > 0
        }
        val report = RemoteInteractionDiagnostics.summary()
        assertEquals(16L, report.getLong("eventCount") - before)
        for (stage in listOf("delivery", "dispatch", "focus", "focusCpuDraw")) {
            val measured = report.getJSONObject(stage)
            assertTrue("$stage must contain samples", measured.getInt("samples") > 0)
        }
        assertEquals("unobservable_without_system_trace", report.getString("screenPresentation"))
        report.remove("events")
        Log.i("HerrinPerf", "remote_timing=$report")
    }
}
