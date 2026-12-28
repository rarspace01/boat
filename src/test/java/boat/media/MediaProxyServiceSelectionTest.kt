package boat.media

import com.google.gson.Gson
import io.mockk.every
import io.mockk.mockk
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

/** The search of the search page ([MediaProxyService.searchWithTrailingYear]) from the answers of TMDB and TVDB to its order. */
class MediaProxyServiceSelectionTest {

    private val tmdbService: TheMovieDataBaseService = mockk()
    private val tvdbService: TheTVDBService = mockk()
    private lateinit var mediaProxyService: MediaProxyService

    private val rare = movie("The Kuvelo", 1914, 3, "{tmdb-1}")
    private val known = movie("The Kuvelo", 2021, 500, "{tmdb-2}")
    private val sharedArticle = movie("The Darim", 2021, 9000, "{tmdb-3}")
    private val series = MediaItem("The Kuvelo", "The Kuvelo", 2018, MediaType.Series, "{tvdb-4}")
    private val otherSeries = MediaItem("The Pabi", "The Pabi", 2018, MediaType.Series, "{tvdb-5}")

    private fun movie(title: String, year: Int, votes: Int, id: String) =
        MediaItem(title, title, year, MediaType.Movie, id).apply { voteCount = votes }

    @BeforeEach
    fun setUp() {
        mediaProxyService = MediaProxyService(tmdbService, tvdbService)
        every { tmdbService.search(any()) } returns emptyList()
        every { tvdbService.search(any()) } returns emptyList()
        every { tmdbService.search(any(), any<Int>(), any()) } returns emptyList()
        every { tvdbService.search(any(), any<Int>()) } returns emptyList()
    }

    @Test
    fun shouldSortByRatingsAndLeaveOutSharedArticles() {
        every { tmdbService.search("The Kuvelo") } returns listOf(rare, sharedArticle, known)
        every { tvdbService.search("The Kuvelo") } returns listOf(otherSeries, series)

        assertThat(mediaProxyService.searchWithTrailingYear("The Kuvelo")).containsExactly(known, rare, series)
    }

    @Test
    fun shouldNotChangeTheSearchOfTheOthersWhichShareItsCache() {
        every { tmdbService.search("The Kuvelo") } returns listOf(rare, sharedArticle, known)

        mediaProxyService.searchWithTrailingYear("The Kuvelo")
        assertThat(mediaProxyService.search("The Kuvelo")).containsExactly(rare, known, sharedArticle)
        assertThat(mediaProxyService.findExactMatch("The Kuvelo", null)).isEqualTo(rare)
    }

    @Test
    fun shouldPutTheMovieOfTheTypedYearFirst() {
        every { tmdbService.search("The Kuvelo", 1914, MediaType.Movie) } returns listOf(rare)
        every { tmdbService.search("The Kuvelo 1914") } returns listOf(known, rare)

        assertThat(mediaProxyService.searchWithTrailingYear("The Kuvelo 1914")).containsExactly(rare, known)
    }

    @Test
    fun shouldLeaveOutSeriesWhichShareAnArticleAndTheYear() {
        every { tvdbService.search("The Kuvelo", 2018) } returns listOf(otherSeries, series)

        assertThat(mediaProxyService.searchWithTrailingYear("The Kuvelo 2018")).containsExactly(series)
    }

    /** A limit: TMDB finds movies by alternative titles, with a year those of a longer name are listed whatever they are called. */
    @Test
    fun shouldStillListTheMoviesTmdbFindsForALongerNameAndAYear() {
        every { tmdbService.search("The Kuvelo", 2021, MediaType.Movie) } returns listOf(sharedArticle, known)
        every { tmdbService.search("The Pabi", 2021, MediaType.Movie) } returns listOf(sharedArticle)

        assertThat(mediaProxyService.searchWithTrailingYear("The Kuvelo 2021")).containsExactly(known, sharedArticle)
        // less than 8 letters
        assertThat(mediaProxyService.searchWithTrailingYear("The Pabi 2021")).isEmpty()
    }

    @Test
    fun shouldListBothMoviesWithTheSameNameAndYear() {
        val namesake = movie("The Kuvelo", 2021, 1, "{tmdb-9}")
        every { tmdbService.search("The Kuvelo") } returns listOf(namesake, known)

        assertThat(mediaProxyService.searchWithTrailingYear("The Kuvelo")).containsExactly(known, namesake)
        // who takes the first one still gets the one of before, and only that
        assertThat(mediaProxyService.search("The Kuvelo")).containsExactly(namesake)
        assertThat(mediaProxyService.search("The Kuvelo", null)).containsExactly(namesake)
    }

    @Test
    fun shouldListBothMoviesOfTheTypedYearOnce() {
        val namesake = movie("The Kuvelo", 2021, 1, "{tmdb-9}")
        // both searches find them
        every { tmdbService.search("The Kuvelo", 2021, MediaType.Movie) } returns listOf(namesake, known)
        every { tmdbService.search("The Kuvelo 2021") } returns listOf(namesake, known)

        assertThat(mediaProxyService.searchWithTrailingYear("The Kuvelo 2021")).containsExactly(known, namesake)
        assertThat(mediaProxyService.search("The Kuvelo", 2021, MediaType.Movie)).containsExactly(namesake)
    }

    @Test
    fun shouldStillListASeriesOfBothDatabasesOnce() {
        val tmdbSeries = MediaItem("The Kuvelo", "The Kuvelo", 2018, MediaType.Series, "{tmdb-7}")
        every { tmdbService.search("The Kuvelo") } returns listOf(tmdbSeries)
        every { tvdbService.search("The Kuvelo") } returns listOf(series)

        assertThat(mediaProxyService.searchWithTrailingYear("The Kuvelo")).containsExactly(series)
    }

    @Test
    fun shouldKeepTheRatingsInTheCache() {
        val gson = Gson()

        assertThat(gson.fromJson(gson.toJson(known), MediaItem::class.java).voteCount).isEqualTo(500)
        // an entry of before
        assertThat(gson.fromJson("""{"title":"The Kuvelo","type":"Movie"}""", MediaItem::class.java).voteCount).isNull()
    }
}
