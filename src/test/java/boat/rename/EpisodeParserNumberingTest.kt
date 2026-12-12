package boat.rename

import boat.media.MediaItem
import boat.media.MediaType
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

/**
 * Whether a number like 305 is season 3 episode 5 or the absolute episode 305: decided by the folder, the other files
 * in it and the number of seasons of the series.
 */
internal class EpisodeParserNumberingTest {

    private fun series(seasonCount: Int?) = MediaItem("Some Show", year = 2011, type = MediaType.Series, id = "{tvdb-1}").also { it.seasonCount = seasonCount }

    private fun files(folder: File, vararg names: String): List<File> {
        folder.mkdirs()
        return names.map { File(folder, it).also { file -> file.writeText("x") } }
    }

    @Test
    fun shouldSplitAFourDigitNumberWithALeadingZero() {
        val file = File("/mock/Some Show", "Some Show 0305.mkv")

        assertThat(EpisodeParser.extractSeason(file)).isEqualTo(3)
        assertThat(EpisodeParser.extractSeasonAndEpisode(file, series(null))).isEqualTo(3 to 5)
        // the season folder says another season, the number is taken as it is
        assertThat(EpisodeParser.extractEpisode(File("/mock/Some Show/Season 2", "Some Show 0305.mkv"))).isEqualTo(305)
    }

    @Test
    fun shouldSplitANumberOnlyIfItsSeasonIsTheOneOfTheFolder() {
        assertThat(EpisodeParser.extractSeasonAndEpisode(File("/mock/Some Show/Season 3", "Some Show 305.mkv"), series(null))).isEqualTo(3 to 5)
        assertThat(EpisodeParser.extractSeasonAndEpisode(File("/mock/Some Show/Season 2", "Some Show 305.mkv"), series(null))).isEqualTo(2 to 305)
    }

    @Test
    fun shouldSplitANumberIfTheSeriesHasThatManySeasons() {
        val file = File("/mock/Some Show", "Some Show 305.mkv")

        assertThat(EpisodeParser.extractSeasonAndEpisode(file, series(4))).isEqualTo(3 to 5)
        // a series of 2 seasons has no season 3, of a single season none to split off
        assertThat(EpisodeParser.extractSeasonAndEpisode(file, series(2))).isEqualTo(1 to 305)
        assertThat(EpisodeParser.extractSeasonAndEpisode(file, series(1))).isEqualTo(1 to 305)
        assertThat(EpisodeParser.extractSeasonAndEpisode(file, series(null))).isEqualTo(1 to 305)
        // a movie has neither
        assertThat(EpisodeParser.extractSeasonAndEpisode(file, MediaItem("Some Movie", type = MediaType.Movie))).isEqualTo(null to null)
    }

    @Test
    fun shouldSplitTheNumbersOfAFolderWithSeasonsOnly(@TempDir root: File) {
        val (first, _, third) = files(File(root, "Some Show"), "Some Show 101.mkv", "Some Show 102.mkv", "Some Show 201.mkv")

        assertThat(EpisodeParser.extractSeason(first)).isEqualTo(1)
        assertThat(EpisodeParser.extractSeasonAndEpisode(third, series(null))).isEqualTo(2 to 1)
    }

    @Test
    fun shouldKeepTheNumbersOfAFolderWithAbsoluteNumbers(@TempDir root: File) {
        // episodes below and above 100
        val continuous = files(File(root, "Continuous"), "Some Show 99.mkv", "Some Show 101.mkv").last()
        // a run over a hundred, seasons have no episode 0
        val crossing = files(File(root, "Crossing"), "Some Show 199.mkv", "Some Show 200.mkv", "Some Show 201.mkv").last()
        // zero padded numbers are absolute
        val padded = files(File(root, "Padded"), "Some Show 099.mkv", "Some Show 105.mkv").last()

        listOf(continuous to 101, crossing to 201, padded to 105).forEach { (file, number) ->
            assertThat(EpisodeParser.extractSeasonAndEpisode(file, series(null))).describedAs(file.path).isEqualTo(1 to number)
            assertThat(EpisodeParser.extractSeason(file)).describedAs(file.path).isNull()
        }
    }

    @Test
    fun shouldReadAShowGluedToItsSeasonAndEpisodeOnlyInItsSeasonFolder() {
        assertThat(EpisodeParser.gluedSeasonEpisode(File("/mock/Some Show/Season 9", "Sirovipob901.Are You There.mkv"))).isEqualTo(Triple("Sirovipob", 9, 1))
        assertThat(EpisodeParser.gluedSeasonEpisode(File("/mock/Some Show/Season 8", "Sirovipob901.Are You There.mkv"))).isNull()
        assertThat(EpisodeParser.gluedSeasonEpisode(File("/mock/Some Show/Season 9", "Sirovipob900.Are You There.mkv"))).isNull()
        assertThat(EpisodeParser.gluedSeasonEpisode(File("/mock/Some Show", "Some Show.mkv"))).isNull()
    }
}
