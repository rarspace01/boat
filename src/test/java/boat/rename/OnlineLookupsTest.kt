package boat.rename

import boat.media.MediaItem
import boat.media.MediaType
import boat.media.TheMovieDataBaseService
import boat.media.TheTVDBService
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

/** The lookups of the rename run which ask TMDB and TVDB: [OnlineRuntimeLookup], [OnlineShowNames], [OnlineSeriesIdLookup]. */
internal class OnlineLookupsTest {

    private val tmdb: TheMovieDataBaseService = mockk()
    private val tvdb: TheTVDBService = mockk()

    @Test
    fun shouldLookUpTheRuntimeOfAMovieOnce() {
        every { tmdb.movieRuntime("123") } returns 95
        val lookup = OnlineRuntimeLookup(tmdb, tvdb)

        assertThat(lookup.minutes("{tmdb-123}", null, null)).isEqualTo(95.0)
        assertThat(lookup.minutes("TMDB-123", null, null)).isEqualTo(95.0)

        verify(exactly = 1) { tmdb.movieRuntime("123") }
    }

    @Test
    fun shouldNotKnowTheRuntimeOfAMovieOfTvdbOrOfAnotherId() {
        val lookup = OnlineRuntimeLookup(tmdb, tvdb)

        assertThat(lookup.minutes("tvdb-123", null, null)).isNull()
        assertThat(lookup.minutes("imdb-tt123", null, null)).isNull()
        assertThat(lookup.minutes("", 1, 1)).isNull()
    }

    @Test
    fun shouldTryAMovieAgainWhoseRuntimeWasUnknown() {
        every { tmdb.movieRuntime("123") } returns null andThen 101
        val lookup = OnlineRuntimeLookup(tmdb, tvdb)

        assertThat(lookup.minutes("tmdb-123", null, null)).isNull()
        assertThat(lookup.minutes("tmdb-123", null, null)).isEqualTo(101.0)
    }

    @Test
    fun shouldFetchTheRuntimesOfASeasonOnceForAllEpisodes() {
        every { tvdb.episodeRuntimes("77", 2) } returns mapOf(1 to 42, 2 to 44)
        every { tmdb.episodeRuntimes("88", 1) } returns mapOf(1 to 23)
        val lookup = OnlineRuntimeLookup(tmdb, tvdb)

        assertThat(lookup.minutes("tvdb-77", 2, 1)).isEqualTo(42.0)
        assertThat(lookup.minutes("tvdb-77", 2, 2)).isEqualTo(44.0)
        assertThat(lookup.minutes("tvdb-77", 2, 3)).isNull()
        assertThat(lookup.minutes("tmdb-88", 1, 1)).isEqualTo(23.0)

        verify(exactly = 1) { tvdb.episodeRuntimes("77", 2) }
    }

    @Test
    fun shouldTryASeasonAgainWhichWasEmptyOrFailed() {
        every { tvdb.episodeRuntimes("77", 1) } returns emptyMap() andThenThrows IllegalStateException("down") andThen mapOf(1 to 30)
        val lookup = OnlineRuntimeLookup(tmdb, tvdb)

        assertThat(lookup.minutes("tvdb-77", 1, 1)).isNull()
        assertThat(lookup.minutes("tvdb-77", 1, 1)).isNull()
        assertThat(lookup.minutes("tvdb-77", 1, 1)).isEqualTo(30.0)
    }

    @Test
    fun shouldTakeTheNamesAndAliasesOfTvdbOnce() {
        every { tvdb.findById("77") } returns MediaItem("The Osugol", originalTitle = "Osugoru").apply {
            aliases = listOf("Osugol", "The Osugol")
        }
        val names = OnlineShowNames(tmdb, tvdb)

        assertThat(names.of("{tvdb-77}")).containsExactly("The Osugol", "Osugoru", "Osugol")
        assertThat(names.of("tvdb-77")).containsExactly("The Osugol", "Osugoru", "Osugol")

        verify(exactly = 1) { tvdb.findById("77") }
    }

    @Test
    fun shouldTakeTheNamesAndAlternativeTitlesOfTmdb() {
        every { tmdb.findById("88", MediaType.Series) } returns MediaItem("The Osugol")
        every { tmdb.seriesAlternativeTitles("88") } returns listOf("Osugol Show")

        assertThat(OnlineShowNames(tmdb, tvdb).of("tmdb-88")).containsExactly("The Osugol", "Osugol Show")
    }

    @Test
    fun shouldKnowNoNamesOfUnknownSeries() {
        every { tmdb.findById("88", MediaType.Series) } returns null
        every { tvdb.findById("77") } returns null andThenThrows IllegalStateException("down")
        val names = OnlineShowNames(tmdb, tvdb)

        assertThat(names.of("tmdb-88")).isEmpty()
        assertThat(names.of("tvdb-77")).isEmpty()
        assertThat(names.of("tvdb-77")).isEmpty()
        assertThat(names.of("no id")).isEmpty()
        verify(exactly = 2) { tvdb.findById("77") }
    }

    @Test
    fun shouldAskTmdbAndTvdbForTheSeriesIds() {
        val tmdbSeries = MediaItem("The Osugol", id = "tmdb-88")
        val tvdbSeries = MediaItem("The Osugol", id = "tvdb-77")
        every { tmdb.tvdbIdOfSeries("88") } returns "77"
        every { tmdb.findById("88", MediaType.Series) } returns tmdbSeries
        every { tvdb.findById("77") } returns tvdbSeries
        val lookup = OnlineSeriesIdLookup(tmdb, tvdb)

        assertThat(lookup.tvdbIdOf("88")).isEqualTo("77")
        assertThat(lookup.tmdbSeries("88")).isSameAs(tmdbSeries)
        assertThat(lookup.tvdbSeries("77")).isSameAs(tvdbSeries)
    }
}
