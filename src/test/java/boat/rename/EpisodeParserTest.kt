package boat.rename

import boat.media.MediaItem
import boat.media.MediaType
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

class EpisodeParserTest {
    private val show = MediaItem("Some Show", year = 2011, type = MediaType.Series, id = "{tvdb-1}").also { it.seasonCount = 1 }

    private fun parse(name: String) = EpisodeParser.extractSeasonAndEpisode(File("/mock/Some Show Complete", name), show)

    @Test
    fun explicitEpisodeMarkersOver100AreNotSplitIntoSeasonAndEpisode() {
        assertThat(parse("Some.Show.2011.E101.1080p.mkv")).isEqualTo(Pair(1, 101))
        assertThat(parse("Some Show - Ep125.mkv")).isEqualTo(Pair(1, 125))
        assertThat(parse("Some Show - Episode 148.mkv")).isEqualTo(Pair(1, 148))
    }

    @Test
    fun explicitSeasonAndEpisodeOver100IsKept() {
        assertThat(parse("Some Show.S01E148.1080p.mkv")).isEqualTo(Pair(1, 148))
    }

    @Test
    fun bareNumbersOver100OfSingleSeasonShowsAreAbsoluteEpisodes() {
        assertThat(parse("Some Show - 101.mkv")).isEqualTo(Pair(1, 101))
        assertThat(parse("[Group] Some Show (2011) - 125 (BD 1080p) [ABCD1234].mkv")).isEqualTo(Pair(1, 125))
        assertThat(parse("Some Show - 148 [1080p].mkv")).isEqualTo(Pair(1, 148))
    }

    @Test
    fun batchOfSiblingsCrossingAHundredIsAbsolute(@TempDir dir: File) {
        val seasons = MediaItem("Other Show", year = 2011, type = MediaType.Series, id = "{tvdb-2}").also { it.seasonCount = 3 }
        (198..202).forEach { File(dir, "[Group] Other Show - $it [1080p].mkv").writeText("") }
        assertThat(EpisodeParser.extractSeasonAndEpisode(File(dir, "[Group] Other Show - 201 [1080p].mkv"), seasons)).isEqualTo(Pair(1, 201))
    }

    @Test
    fun siblingsOfSeveralSeasonsStaySplit(@TempDir dir: File) {
        val seasons = MediaItem("Other Show", year = 2011, type = MediaType.Series, id = "{tvdb-2}").also { it.seasonCount = 3 }
        listOf(101, 102, 201, 202).forEach { File(dir, "Other Show $it - Title.mkv").writeText("") }
        assertThat(EpisodeParser.extractSeasonAndEpisode(File(dir, "Other Show 201 - Title.mkv"), seasons)).isEqualTo(Pair(2, 1))
    }
}
