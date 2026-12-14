package boat.rename

import boat.media.TheMovieDataBaseService
import boat.media.TheTVDBService
import boat.media.TheTVDBService.EpisodeNumbers
import io.mockk.every
import io.mockk.mockk
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.time.LocalDate

internal class OnlineAiredEpisodesTest {

    private val today = LocalDate.of(2026, 12, 14)
    private val tmdb: TheMovieDataBaseService = mockk()
    private val tvdb: TheTVDBService = mockk {
        every { episodeNumberTable("1") } returns listOf(
            EpisodeNumbers(1, 1, 1, LocalDate.of(2026, 1, 1)),
            EpisodeNumbers(1, 2, 2, today),
            EpisodeNumbers(1, 3, 3, today.plusDays(1)),
            EpisodeNumbers(1, 4, 4, null),
        )
        every { episodeNumberTable("9") } returns emptyList()
    }
    private val airedEpisodes = OnlineAiredEpisodes(tmdb, tvdb)

    @Test
    fun `should only count the episodes which have aired`() {
        assertThat(airedEpisodes.of("tvdb-1", today)).containsExactlyInAnyOrder(1 to 1, 1 to 2)
    }

    @Test
    fun `should look a TMDB series up by its TVDB id`() {
        every { tmdb.tvdbIdOfSeries("7") } returns "1"
        every { tmdb.tvdbIdOfSeries("8") } returns null

        assertThat(airedEpisodes.of("tmdb-7", today)).hasSize(2)
        assertThat(airedEpisodes.of("tmdb-8", today)).isNull()
    }

    @Test
    fun `should know nothing of a series without episodes or an id`() {
        assertThat(airedEpisodes.of("tvdb-9", today)).isNull()
        assertThat(airedEpisodes.of("imdb-1", today)).isNull()
    }
}
