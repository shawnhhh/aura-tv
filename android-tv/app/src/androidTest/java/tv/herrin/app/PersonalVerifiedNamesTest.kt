package tv.herrin.app

import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test

class PersonalVerifiedNamesTest {
    @Test fun persistedOfficialNamesDoNotMergeSameTitleDifferentTypesOrYears() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val title = "测试影片 " + java.util.UUID.randomUUID()
        val original = Film("tmdb-movie-8", title, "", "电影", "2025", "", 0)
        PersonalMediaIndex(context).use { it.rememberOfficialNames(original, "movie", 8) }
        PersonalMediaIndex(context).use { index ->
            assertEquals("movie" to 8, index.verifiedIdentity(title, 2025, null))
            assertNull(index.verifiedIdentity(title, 2024, null))
            index.rememberOfficialNames(original.copy(id = "tmdb-tv-19"), "tv", 19)
            assertNull(index.verifiedIdentity(title, 2025, null))
            assertEquals("movie" to 8, index.verifiedIdentity(title, 2025, "movie"))
        }
    }
}
