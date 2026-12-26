package boat.mediathek

import boat.media.TheTVDBService.EpisodeTitle
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.time.LocalDate

internal class MediathekEpisodesTest {

    private fun tvdb(vararg names: String, season: Int = 1) =
        names.mapIndexed { index, name -> EpisodeTitle(season, index + 1, listOf(name), LocalDate.of(2000 + index, 1, 1)) }

    private fun entry(title: String, season: Int? = null, episode: Int? = null, firstShown: Int? = null) =
        MediathekEntry("A", title, "https://x/$title.mp4", season, episode, firstShown)

    private fun numbers(entries: List<MediathekEntry>, episodes: List<EpisodeTitle>) =
        MediathekEpisodes.assign(entries, episodes).map { (_, episode) -> episode?.let { it.season to it.episode } }

    @Test
    fun shouldCountASeasonOfTheBroadcasterOnInTheSingleSeasonOfTvdb() {
        val episodes = tvdb("Alu", "Belo", "Coru", "Dima", "Elpo", "Fari")

        // the title of S03E02 is written differently at TVDB
        assertThat(numbers(listOf(entry("Coru", 2, 1), entry("Elpo", 3, 1), entry("Fari and more", 3, 2)), episodes))
            .containsExactly(1 to 3, 1 to 5, 1 to 6)
    }

    @Test
    fun shouldNotGuessWithoutATitleOrWithContradictingOnes() {
        val episodes = tvdb("Alu", "Belo", "Coru", "Dima", "Elpo")

        assertThat(numbers(listOf(entry("Unknown", 7, 1)), episodes)).containsExactly(null)
        assertThat(numbers(listOf(entry("Alu", 2, 1), entry("Elpo", 2, 2)), episodes)).containsExactly(null, null)
        assertThat(numbers(listOf(entry("Alu", 1, 1)), emptyList())).containsExactly(null)
        // beyond the last episode
        assertThat(numbers(listOf(entry("Elpo", 2, 1), entry("New", 2, 2)), episodes)).containsExactly(1 to 5, null)
    }

    @Test
    fun shouldPickATitleWhichIsThereTwiceByTheSeasonsAroundItOrTheYear() {
        val episodes = tvdb("Alu", "Belo", "Coru", "Alu", "Elpo", "Fari")

        assertThat(numbers(listOf(entry("Coru", 2, 1), entry("Alu", 3, 1), entry("Elpo", 4, 1)), episodes)).containsExactly(1 to 3, 1 to 4, 1 to 5)
        assertThat(numbers(listOf(entry("Alu")), episodes)).containsExactly(null)
        assertThat(numbers(listOf(entry("Alu", firstShown = 2003)), episodes)).containsExactly(1 to 4)
    }

    @Test
    fun shouldKeepTheSameNumbersIfTheTitlesAreInEverySeason() {
        val episodes = tvdb("Folge 1", "Folge 2") + tvdb("Folge 1", "Folge 2", season = 2)

        assertThat(numbers(listOf(entry("Folge 1", 1, 1), entry("Folge 2", 2, 2)), episodes)).containsExactly(1 to 1, 2 to 2)
    }

    @Test
    fun shouldDropTheSeasonWithFewerTitlesIfTheOrderContradicts() {
        val episodes = tvdb("Alu", "Belo", "Coru", "Dima", "Elpo", "Fari")

        assertThat(numbers(listOf(entry("Fari", 2, 1), entry("Coru", 3, 1), entry("Dima", 3, 2)), episodes)).containsExactly(null, 1 to 3, 1 to 4)
    }
}
