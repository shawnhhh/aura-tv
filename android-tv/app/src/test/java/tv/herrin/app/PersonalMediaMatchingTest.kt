package tv.herrin.app

import org.junit.Assert.*
import org.junit.Test

class PersonalMediaMatchingTest {
    @Test fun originalFilenameMatchesLocalizedTmdbMetadataButAmbiguousAndWrongIdentitiesStayUnmatched() {
        val discovery = HerrinTmdbDiscovery(ArtworkJsonFetcher { _, _ -> null })
        val localized = discovery.parsePage("""{"results":[{"id":157336,"title":"星际穿越","original_title":"Interstellar","release_date":"2014-11-05"}]}""", "movie").single()
        val expected = HerrinFilmIdentity(1, "movie", listOf("Interstellar"), 2014)
        assertEquals(localized, PersonalMediaMatching.choose(expected, listOf(localized), discovery))
        assertNull(PersonalMediaMatching.choose(expected, listOf(localized.copy(year = "1999")), discovery))
        assertNull(PersonalMediaMatching.choose(expected, listOf(localized.copy(id = "tmdb-tv-157336")), discovery))
        assertNull(PersonalMediaMatching.choose(expected, listOf(localized, localized.copy(id = "tmdb-movie-42")), discovery))
    }

    @Test fun automaticFilesWithoutEpisodeEvidenceMayBeTvButNeverGuessAcrossAmbiguousTypes() {
        val discovery = HerrinTmdbDiscovery(ArtworkJsonFetcher { _, _ -> null })
        val tv = discovery.parsePage("""{"results":[{"id":55,"name":"共同的名字","original_name":"Shared Title","first_air_date":"2020-04-10"}]}""", "tv").single()
        val movie = discovery.parsePage("""{"results":[{"id":66,"title":"共同的名字","original_title":"Shared Title","release_date":"2020-04-10"}]}""", "movie").single()
        val unknown = HerrinFilmIdentity(1, "movie", listOf("Shared Title"), 2020)
        assertEquals(tv, PersonalMediaMatching.chooseUnclassified(unknown, listOf(tv), discovery))
        assertEquals(movie, PersonalMediaMatching.chooseUnclassified(unknown, listOf(movie), discovery))
        assertNull(PersonalMediaMatching.chooseUnclassified(unknown, listOf(movie, tv), discovery))
        assertNull(PersonalMediaMatching.chooseUnclassified(unknown.copy(year = 2022), listOf(tv), discovery))
        assertNull(PersonalMediaMatching.chooseUnclassified(unknown, listOf(tv, tv.copy(id = "tmdb-tv-77")), discovery))
    }

    @Test fun multipleTyposNeedIndependentContextAndMustNotEraseSequelDigits() {
        val discovery = HerrinTmdbDiscovery(ArtworkJsonFetcher { _, _ -> null })
        val film = discovery.parsePage("""{"results":[{"id":101,"title":"星际穿越特别版","original_title":"Interstellar Adventure","release_date":"2014-11-05"}]}""", "movie").single()
        val wrongYear = film.copy(id = "tmdb-movie-102", year = "2020")
        val wrongType = film.copy(id = "tmdb-tv-103")
        val result = PersonalMediaMatching.decide(listOf("Interstillar Advanture"), 2014, "movie",
            listOf(film, wrongYear, wrongType), discovery)
        assertEquals(film, result.film)
        assertEquals("FUZZY_CORROBORATED", result.reason)
        assertTrue(result.evidence.any { it.id == 102 && it.reason == "YEAR_CONFLICT" })
        assertTrue(result.evidence.any { it.id == 103 && it.reason == "TYPE_CONFLICT" })
        assertNull(PersonalMediaMatching.decide(listOf("Interstillar Advanture"), null, null,
            listOf(film), discovery).film)
        assertEquals(0, PersonalMediaMatching.titleSimilarity("interstellar2adventure", "interstellar3adventure"))
        assertEquals(0, PersonalMediaMatching.titleSimilarity("interstellaradventureii", "interstellaradventureiii"))
    }

    @Test fun equallySupportedFuzzyIdentitiesAndUnknownYearExactRemakesRemainAmbiguous() {
        val discovery = HerrinTmdbDiscovery(ArtworkJsonFetcher { _, _ -> null })
        val film = discovery.parsePage("""{"results":[{"id":101,"title":"Interstellar Adventure","release_date":"2014-11-05"}]}""", "movie").single()
        val other = film.copy(id = "tmdb-movie-102")
        val result = PersonalMediaMatching.decide(listOf("Interstillar Advanture"), 2014, "movie",
            listOf(film, other), discovery)
        assertTrue(result.ambiguous)
        assertNull(result.film)
        val remake = other.copy(year = "2020")
        val unknownYear = PersonalMediaMatching.decide(listOf("Interstellar Adventure"), null, "movie",
            listOf(film, remake), discovery)
        assertTrue(unknownYear.ambiguous)
        assertNull(unknownYear.film)
    }

    @Test fun boundedTitleDistanceRejectsShortAndUnrelatedNames() {
        assertTrue(PersonalMediaMatching.titleSimilarity("interstillaradvanture", "interstellaradventure") >= 85)
        assertEquals(0, PersonalMediaMatching.titleSimilarity("cat", "car"))
        assertEquals(0, PersonalMediaMatching.titleSimilarity("interstellaradventure", "completelyunrelated"))
        assertEquals(0, PersonalMediaMatching.titleSimilarity("interstellaradventure", "星际穿越"))
    }
}
