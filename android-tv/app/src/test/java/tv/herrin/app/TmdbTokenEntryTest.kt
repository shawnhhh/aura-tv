package tv.herrin.app

import org.junit.Assert.*
import org.junit.Test

class TmdbTokenEntryTest {
    @Test fun distinguishesV3KeysFromBearerCopyAndUsesTheCorrectTransport() {
        val key = "deadbeef".repeat(4)
        val bearer = "AAA.AAA.".repeat(10)
        val route = "https://api.tmdb.org/3/search/multi?query=fixture"
        assertEquals(key, TmdbTokenEntry.assemble(key, emptyList(), false))
        assertEquals(bearer, TmdbTokenEntry.assemble(" Bearer $bearer ", emptyList(), false))
        assertTrue(TmdbTokenEntry.isApiKey(key))
        assertFalse(TmdbTokenEntry.isApiKey(bearer))
        assertEquals("$route&api_key=$key", TmdbTokenEntry.requestUrl(route, key))
        assertEquals(route, TmdbTokenEntry.requestUrl(route, bearer))
    }

    @Test fun splitPartsNeedNotBeFull200Characters() {
        val token = "A".repeat(137) + "B".repeat(69) + "C".repeat(63)
        assertEquals(token, TmdbTokenEntry.assemble("",
            listOf(token.take(137), token.substring(137, 206), token.drop(206)), true))
        assertEquals(token, TmdbTokenEntry.assemble(token, listOf("", "", ""), false))
        assertEquals(token, TmdbTokenEntry.assemble("", TmdbTokenEntry.split(token), true))
        assertEquals(token, TmdbTokenEntry.assemble("",
            listOf(" Bearer " + token.take(137), token.substring(137, 206), token.drop(206)), true))
    }

    @Test fun emptyFirstGapOversizeAndInvalidCharactersRejectWithoutSaving() {
        val good = "A".repeat(100)
        assertNull(TmdbTokenEntry.assemble("", listOf("", good, ""), true))
        assertNull(TmdbTokenEntry.assemble("", listOf("Bearer ", good, ""), true))
        assertNull(TmdbTokenEntry.assemble("", listOf(good, "", good), true))
        assertNull(TmdbTokenEntry.assemble("", listOf("A".repeat(201), "", ""), true))
        assertNull(TmdbTokenEntry.assemble("", listOf("A".repeat(80), " ", "B".repeat(80)), true))
        assertNull(TmdbTokenEntry.assemble("", listOf("A".repeat(80), "\\nB", ""), true))
        assertNull(TmdbTokenEntry.assemble("short", listOf("", "", ""), false))
    }
}
