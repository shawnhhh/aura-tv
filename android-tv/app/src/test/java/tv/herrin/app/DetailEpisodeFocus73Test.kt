package tv.herrin.app

import org.junit.Assert.assertEquals
import org.junit.Test

class DetailEpisodeFocus73Test {
    @Test fun restoredVersionUsesSourceNumberAndLineWithValidFallback() {
        val line = PlaybackLine("v","route","https://example.org/a")
        val choices = listOf(PlaybackEpisode(1,"empty",emptyList()),PlaybackEpisode(3,"film",listOf(line)),
            PlaybackEpisode(9,"edition",listOf(line)))
        assertEquals(2,DetailEpisodeFocus.index(choices,9,"v"))
        assertEquals(1,DetailEpisodeFocus.index(choices,8,"v"))
        assertEquals(1,DetailEpisodeFocus.index(choices,9,"retired"))
        assertEquals(-1,DetailEpisodeFocus.index(emptyList(),1,"v"))
    }
}
