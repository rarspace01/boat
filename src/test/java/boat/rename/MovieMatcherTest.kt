package boat.rename

import boat.media.MediaItem
import boat.media.MediaProxyService
import boat.media.MediaType
import io.mockk.every
import io.mockk.mockk
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

internal class MovieMatcherTest {

    private val mediaProxyService: MediaProxyService = mockk()
    private val matcher = MovieMatcher(mediaProxyService)

    private val series = MediaItem("The Osugol", year = 2020, type = MediaType.Series, id = "{tvdb-1}")
    private val movie = MediaItem("The Osugol", year = 2020, type = MediaType.Movie, id = "{tmdb-2}")

    @BeforeEach
    fun nothingFound() {
        every { mediaProxyService.search(anyNullable<String>(), anyNullable<MediaType>()) } returns emptyList()
        every { mediaProxyService.search(anyNullable<String>(), any<Int>(), anyNullable<MediaType>()) } returns emptyList()
        every { mediaProxyService.isRereleasedIn(any(), any()) } returns false
    }

    @Test
    fun shouldFindASeriesOfTheYear() {
        every { mediaProxyService.search("The Osugol", 2020, MediaType.Series) } returns listOf(series)

        assertThat(matcher.searchMediaForFile("The Osugol", 2020, MediaType.Series, isSeriesPath = true)).isEqualTo(series)
    }

    @Test
    fun shouldSearchWithoutTheYearIfTheYearFindsNothing() {
        every { mediaProxyService.search("The Osugol", MediaType.Series) } returns listOf(series)

        assertThat(matcher.searchMediaForFile("The Osugol", 2019, MediaType.Series, isSeriesPath = true)).isEqualTo(series)
    }

    @Test
    fun shouldTakeTheYearAsPartOfTheNameIfThatFindsTheSeries() {
        val named = MediaItem("The Osugol 2049", type = MediaType.Series, id = "{tvdb-3}")
        every { mediaProxyService.search("The Osugol", 2049, MediaType.Series) } returns listOf(movie)
        every { mediaProxyService.search("The Osugol 2049", MediaType.Series) } returns listOf(named)

        assertThat(matcher.searchMediaForFile("The Osugol", 2049, MediaType.Series, isSeriesPath = true)).isEqualTo(named)
    }

    @Test
    fun shouldKeepTheFirstResultIfTheNameWithTheYearFindsNoBetterOne() {
        val other = MediaItem("Something Else", type = MediaType.Movie)
        every { mediaProxyService.search("The Osugol", 2020, MediaType.Series) } returns listOf(movie)
        every { mediaProxyService.search("The Osugol 2020", MediaType.Series) } returns listOf(other)

        assertThat(matcher.searchMediaForFile("The Osugol", 2020, MediaType.Series, isSeriesPath = false)).isEqualTo(movie)
    }

    @Test
    fun shouldFindNothingForABlankName() {
        assertThat(matcher.searchMediaForFile(" ", 2020, MediaType.Series, isSeriesPath = true)).isNull()
    }

    @Test
    fun shouldFindAMovieByMostOfTheWordsOfItsTitle() {
        val found = MediaItem("Osugol Dark Return", type = MediaType.Movie)
        every { mediaProxyService.search("Osugol Dark Return Extended", MediaType.Movie) } returns
            listOf(MediaItem("Osugol Dark Return", type = MediaType.Series), MediaItem("Unrelated Title", type = MediaType.Movie), found)

        assertThat(matcher.searchMovieByTitle("Osugol Dark Return Extended")).isSameAs(found)
    }

    @Test
    fun shouldMatchTheOriginalTitleOfAMovie() {
        val found = MediaItem("Another Name", originalTitle = "Osugoru Kaisen", type = MediaType.Movie)
        every { mediaProxyService.search("Osugoru Kaisen", MediaType.Movie) } returns listOf(found)

        assertThat(matcher.searchMovieByTitle("Osugoru Kaisen")).isSameAs(found)
    }

    @Test
    fun shouldNotFindAMovieByASingleWordOrByFewSharedWords() {
        every { mediaProxyService.search("Osugol Dark Return Again", MediaType.Movie) } returns listOf(MediaItem("Osugol Light", type = MediaType.Movie))

        assertThat(matcher.searchMovieByTitle("Osugol")).isNull()
        assertThat(matcher.searchMovieByTitle("The Osugol")).isNull()
        assertThat(matcher.searchMovieByTitle("Osugol Dark Return Again")).isNull()
    }
}
