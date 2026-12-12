package boat.rename

import boat.media.MediaItem
import boat.media.MediaType
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import java.io.File

/**
 * Season and episode of the notations which are rarer: four digits, explicit episode markers, seasons in a folder,
 * numbers next to codec and audio tags, specials, and other files next to the one asked for.
 */
internal class EpisodeParserNotationsTest {

    private fun series(seasonCount: Int?) = MediaItem("Kolu Pabi", type = MediaType.Series, id = "{tvdb-1}").also { it.seasonCount = seasonCount }

    private fun seasonAndEpisode(path: String, seasonCount: Int?): String {
        val (season, episode) = EpisodeParser.extractSeasonAndEpisode(File("/mock/Kolu Pabi", path), series(seasonCount))
        return "$season/$episode"
    }

    @ParameterizedTest(name = "{0} is {1} without and {2} with four seasons")
    @CsvSource(
        delimiter = '|',
        value = [
            // four digits with a leading zero are season and episode, unless one of them is 0
            "Kolu Pabi 0310.mkv | 3/10 | 3/10",
            "Kolu Pabi 0100.mkv | 1/100 | 1/100",
            "Kolu Pabi 0000.mkv | null/null | null/null",
            // an explicit episode marker names the episode itself
            "Kolu Pabi E305.mkv | 1/305 | 1/305",
            "Kolu Pabi Ep 305.mkv | 1/305 | 1/305",
            // other numbers are split by the season count
            "Kolu Pabi 305 x264.mkv | 1/305 | 3/5",
            "Kolu Pabi DD5.1 305.mkv | 1/305 | 3/5",
            "Kolu Pabi KP305.mkv | 1/305 | 3/5",
            "Kolu Pabi - 305 - Title.mkv | 1/305 | 3/5",
            "Kolu Pabi 2009 305.mkv | 1/305 | 3/5",
            "Kolu Pabi 101 v2.mkv | 1/101 | 1/1",
            "305.mkv | 1/305 | 3/5",
            // a season in a folder
            "Season 2/Kolu Pabi 205.mkv | 2/5 | 2/5",
            "Season 2/Kolu Pabi 300.mkv | 2/300 | 2/300",
            "Season 0/Kolu Pabi 205.mkv | 0/205 | 0/205",
            "[2x05]/Kolu Pabi.mkv | 2/5 | 2/5",
            "Kolu Pabi S02/Kolu Pabi 05.mkv | 2/5 | 2/5",
            "Disc 2/Kolu Pabi 05.mkv | 2/5 | 2/5",
            "Kolu Pabi 2009/Kolu Pabi 05.mkv | 1/5 | 1/5",
            "Kolu Pabi Episode 12/video.mkv | 1/12 | 1/12",
            // other notations
            "Kolu Pabi 2x05.mkv | 2/5 | 2/5",
            "Kolu Pabi 1x01-1x02.mkv | 1/1 | 1/1",
            "Kolu Pabi 1 of 6.mkv | 1/1 | 1/1",
            // openings, air dates and specials of year seasons have no episode
            "Kolu Pabi NCOP 01.mkv | null/null | null/null",
            "Kolu Pabi 2019.05.03.mkv | null/null | null/null",
            "Kolu Pabi 2008X01 Special.mkv | 2008/null | 2008/null",
        ]
    )
    fun shouldReadTheNotation(path: String, withoutSeasonCount: String, withFourSeasons: String) {
        assertThat(seasonAndEpisode(path, null)).isEqualTo(withoutSeasonCount)
        assertThat(seasonAndEpisode(path, 4)).isEqualTo(withFourSeasons)
    }

    @Test
    fun shouldKeepTheNumberOfASpecialInTheSeasonOfTheSpecials() {
        val file = File("/mock/Kolu Pabi/Season 0", "Kolu Pabi 205.mkv")

        assertThat(EpisodeParser.extractSeason(file)).isZero
        assertThat(EpisodeParser.extractEpisode(file, series(4))).isEqualTo(205)
    }

    private fun episodeOf(folder: File, vararg names: String): String {
        folder.mkdirs()
        names.forEach { File(folder, it).writeText("x") }
        val file = File(folder, names.first())
        val (season, episode) = EpisodeParser.extractSeasonAndEpisode(file, series(4))
        return "${EpisodeParser.extractSeason(file)} $season/$episode"
    }

    @Test
    fun shouldDecideByTheOtherFilesOfTheFolder(@TempDir dir: File) {
        // the next episode of the season
        assertThat(episodeOf(File(dir, "a"), "Kolu 305.mkv", "Kolu 306.mkv")).isEqualTo("3 3/5")
        // zero padded or below 100: absolute numbers
        assertThat(episodeOf(File(dir, "b"), "Kolu 305.mkv", "Kolu 003.mkv")).isEqualTo("null 1/305")
        assertThat(episodeOf(File(dir, "c"), "Kolu 305.mkv", "Kolu 30.mkv")).isEqualTo("null 1/305")
        // a run which contains a hundred or crosses one can't be seasons
        assertThat(episodeOf(File(dir, "d"), "Kolu 305.mkv", "Kolu 306.mkv", "Kolu 400.mkv")).isEqualTo("null 1/305")
        assertThat(episodeOf(File(dir, "e"), "Kolu 399.mkv", "Kolu 400.mkv")).isEqualTo("null 1/399")
        // files without a number don't tell, the season count does
        assertThat(episodeOf(File(dir, "f"), "Kolu 305.mkv", "readme.txt")).isEqualTo("null 3/5")
    }
}
