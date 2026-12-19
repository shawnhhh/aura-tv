package tv.herrin.app

import android.content.Context
import androidx.test.platform.app.InstrumentationRegistry
import com.github.catvod.Runtime
import com.github.catvod.utils.Crypto
import com.github.catvod.utils.Local
import org.junit.Assert.*
import org.junit.Test
import java.util.UUID

class SpiderLocalStorageTest {
    @Test fun legacyValueMigratesAndASuccessiveInstanceRestoresOnlyItsOwnSlot() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        Runtime.set(context.applicationContext)
        val site = "fixture-${UUID.randomUUID()}"
        val other = Local("other-$site")
        val name = "spider_local_" + Crypto.sha256(site)
        val legacy = context.getSharedPreferences(name, Context.MODE_PRIVATE)
        val secure = context.getSharedPreferences(name + "_encrypted", Context.MODE_PRIVATE)
        val original = Local(site)
        val value = """{"session":"fixture-private-token"}"""
        try {
            assertTrue(legacy.edit().putString("account", value).commit())
            assertEquals(value, original.get("account"))
            assertFalse(legacy.contains("account"))
            assertEquals(1, secure.all.size)
            assertTrue(secure.all.values.none { it.toString().contains("fixture-private-token") })
            assertEquals(value, Local(site).get("account"))
            assertNull(other.get("account"))
            other.set("account", """{"session":"different"}""")
            original.delete("account")
            assertNull(Local(site).get("account"))
            assertEquals("""{"session":"different"}""", other.get("account"))
        } finally {
            original.clear()
            other.clear()
        }
    }
}
