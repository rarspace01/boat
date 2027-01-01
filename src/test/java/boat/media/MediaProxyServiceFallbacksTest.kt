package boat.media

import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

/**
 * The fallbacks between TMDB and TVDB, the lookups which fail, and the ids which can't be read.
 */
class MediaProxyServiceFallbacksTest {

    private val tmdbService: TheMovieDataBaseService = mockk()
    private val tvdbService: TheTVDBService = mockk()
    private lateinit var mediaProxyService: MediaProxyService

    private val movie = MediaItem("Kuvelo Darim", "Kuvelo Darim", 2010, MediaType.Movie, "{tmdb-11}")
    private val tmdbSeries = MediaItem("Kolu Pabi", "Kolu Pabi", 2001, MediaType.Series, "{tmdb-12}")
    private val tvdbSeries = MediaItem("Kolu Pabi", "Kolu Pabi", 2001, MediaType.Series, "{tvdb-13}")
    private val koluMovie = MediaItem("Kolu Pabi", "Kolu Pabi", 2003, MediaType.Movie, "{tmdb-22}")

    @BeforeEach
    fun setUp() {
        mediaProxyService = MediaProxyService(tmdbService, tvdbService)
    }

    @Test
    fun shouldFindNothingForABlankName() {
        assertThat(mediaProxyService.search(null)).isEmpty()
        assertThat(mediaProxyService.search(" ", 2010)).isEmpty()
        assertThat(mediaProxyService.search("", MediaType.Movie)).isEmpty()
        assertThat(mediaProxyService.search(null, 2010, MediaType.Movie)).isEmpty()
        assertThat(mediaProxyService.searchWithTrailingYear(" ")).isEmpty()
        verify(exactly = 0) { tmdbService.search(any()) }
    }

    @Test
    fun shouldPreferTheTvdbSeriesOverTheSameTmdbSeries() {
        every { tmdbService.search("Kolu Pabi") } returns listOf(tmdbSeries, koluMovie)
        every { tvdbService.search("Kolu Pabi") } returns listOf(tvdbSeries)

        assertThat(mediaProxyService.search("Kolu Pabi")).containsExactlyInAnyOrder(tvdbSeries, koluMovie)
    }

    @Test
    fun shouldKeepTheResultsOfOneDatabaseIfTheOtherFails() {
        every { tmdbService.search("Kolu Pabi") } returns null
        every { tvdbService.search("Kolu Pabi") } returns listOf(tvdbSeries)

        assertThat(mediaProxyService.search("Kolu Pabi")).containsExactly(tvdbSeries)
        // an incomplete answer is asked again
        mediaProxyService.search("Kolu Pabi")
        verify(atLeast = 1) { tmdbService.search("Kolu Pabi") }
    }

    @Test
    fun shouldOnlyTakeTheMoviesOfTmdbForAMovieSearch() {
        every { tmdbService.search("Kuvelo Darim") } returns listOf(movie, tmdbSeries)

        assertThat(mediaProxyService.search("Kuvelo Darim", MediaType.Movie)).containsExactly(movie)
    }

    @Test
    fun shouldFindNoMovieIfTmdbFails() {
        every { tmdbService.search("Kuvelo Darim") } returns null

        assertThat(mediaProxyService.search("Kuvelo Darim", MediaType.Movie)).isEmpty()
    }

    @Test
    fun shouldSearchTheSeriesOfBothDatabases() {
        every { tmdbService.search("Kolu Pabi") } returns listOf(tmdbSeries, movie)
        every { tvdbService.search("Kolu Pabi") } returns null

        assertThat(mediaProxyService.search("Kolu Pabi", MediaType.Series)).containsExactly(tmdbSeries)
    }

    @Test
    fun shouldSearchEverythingWithoutAType() {
        every { tmdbService.search("Kolu Pabi") } returns listOf(koluMovie)
        every { tvdbService.search("Kolu Pabi") } returns listOf(tvdbSeries)
        every { tmdbService.search("Kolu Pabi", 2001) } returns listOf(koluMovie)
        every { tvdbService.search("Kolu Pabi", 2001) } returns listOf(tvdbSeries)

        assertThat(mediaProxyService.search("Kolu Pabi", null)).contains(koluMovie, tvdbSeries)
        assertThat(mediaProxyService.search("Kolu Pabi", 2001, null)).contains(koluMovie, tvdbSeries)
    }

    @Test
    fun shouldSearchTheSeriesOfAYearInBothDatabases() {
        every { tmdbService.search("Kolu Pabi", 2001, MediaType.Series) } returns listOf(tmdbSeries)
        every { tvdbService.search("Kolu Pabi", 2001) } returns listOf(tvdbSeries)

        assertThat(mediaProxyService.search("Kolu Pabi", 2001, MediaType.Series)).containsExactly(tvdbSeries)
    }

    @Test
    fun shouldAddTheMoviesFoundByAnAlternativeTitleOfADistinctiveName() {
        val alternative = MediaItem("Something Else", "Something Else", 2010, MediaType.Movie, "{tmdb-14}")
        every { tmdbService.search("Kuvelo Darim", 2010, MediaType.Movie) } returns listOf(movie, alternative)
        every { tmdbService.search("Daca", 2010, MediaType.Movie) } returns null

        assertThat(mediaProxyService.search("Kuvelo Darim", 2010, MediaType.Movie)).contains(movie, alternative)
        assertThat(mediaProxyService.search("Daca", 2010, MediaType.Movie)).isEmpty()
    }

    @Test
    fun shouldSearchAQueryWithoutATrailingYearAsItIs() {
        every { tmdbService.search("Kolu Pabi") } returns listOf(koluMovie)
        every { tvdbService.search("Kolu Pabi") } returns emptyList()

        assertThat(mediaProxyService.searchWithTrailingYear("Kolu Pabi")).containsExactly(koluMovie)
    }

    @Test
    fun shouldSearchTheTrailingYearAsReleaseYear() {
        every { tmdbService.search("Kuvelo Darim", 2010, MediaType.Movie) } returns listOf(movie)
        every { tmdbService.search("Kuvelo Darim", 2010, MediaType.Series) } returns emptyList()
        every { tvdbService.search("Kuvelo Darim", 2010) } returns emptyList()
        every { tmdbService.search("Kuvelo Darim (2010)") } returns listOf(movie)
        every { tvdbService.search("Kuvelo Darim (2010)") } returns emptyList()

        assertThat(mediaProxyService.searchWithTrailingYear("Kuvelo Darim (2010)")).containsExactly(movie)
    }

    @Test
    fun shouldTellTheNamesOfTheSeasons() {
        every { tvdbService.seasonNames("13") } returns mapOf(1 to "Wobe")
        every { tmdbService.seasonNames("12") } returns emptyMap()
        every { tmdbService.seasonNames("15") } throws IllegalStateException("offline")

        assertThat(mediaProxyService.seasonNames("{tvdb-13}")).containsEntry(1, "Wobe")
        assertThat(mediaProxyService.seasonNames("{tmdb-12}")).isEmpty()
        assertThat(mediaProxyService.seasonNames("{tmdb-15}")).isEmpty()
        assertThat(mediaProxyService.seasonNames("no id")).isEmpty()
    }

    @Test
    fun shouldNotResolveAnIdWhichCannotBeRead() {
        assertThat(mediaProxyService.findByRemoteMediaId(null)).isNull()
        assertThat(mediaProxyService.findByRemoteMediaId(" ")).isNull()
        assertThat(mediaProxyService.findByRemoteMediaId("{imdb-1}")).isNull()
    }

    @Test
    fun shouldResolveATmdbIdOfAMovieAndASeriesByTheNameHint() {
        val sameIdSeries = MediaItem("Bacozami Bap", "Bacozami Bap", 2008, MediaType.Series, "{tmdb-11}")
        every { tmdbService.findById("11", MediaType.Movie) } returns movie
        every { tmdbService.findById("11", MediaType.Series) } returns sameIdSeries

        assertThat(mediaProxyService.findByRemoteMediaId("{tmdb-11}", "Bacozami Bap S01E01")).isEqualTo(sameIdSeries)
    }

    @Test
    fun shouldNotResolveATmdbIdWhichIsNotFound() {
        every { tmdbService.findById("16", MediaType.Movie) } returns null

        assertThat(mediaProxyService.findByRemoteMediaId("{tmdb-16}", mediaType = MediaType.Movie)).isNull()
    }

    @Test
    fun shouldTellTheImdbIdOfASeries() {
        every { tvdbService.findById("13") } returns tvdbSeries.copy().also { it.imdbId = "tt13" }
        every { tmdbService.imdbId("12") } returns "tt12"
        every { tvdbService.findById("17") } throws IllegalStateException("offline")

        assertThat(mediaProxyService.seriesImdbIdOf("{tvdb-13}", null)).isEqualTo("tt13")
        assertThat(mediaProxyService.seriesImdbIdOf("{tmdb-12}", MediaType.Series)).isEqualTo("tt12")
        assertThat(mediaProxyService.seriesImdbIdOf("{tvdb-17}", MediaType.Series)).isNull()
    }

    @Test
    fun shouldNotTellAnImdbIdWhichCannotBeTold() {
        assertThat(mediaProxyService.seriesImdbIdOf("{tmdb-12}", MediaType.Movie)).isNull()
        assertThat(mediaProxyService.seriesImdbIdOf(null, MediaType.Series)).isNull()
        assertThat(mediaProxyService.seriesImdbIdOf("no id", MediaType.Series)).isNull()
        // a TMDB id is a movie or a series
        assertThat(mediaProxyService.seriesImdbIdOf("{tmdb-12}", null)).isNull()
    }

    @Test
    fun shouldTakeTheImdbIdOfACachedTvdbSeries() {
        val cached = tvdbSeries.copy().also { it.imdbId = "tt99" }
        mediaProxyService.mediaCache.put("search:Kolu Pabi", MediaCache.Entry(System.currentTimeMillis(), listOf(cached)))

        assertThat(mediaProxyService.seriesImdbIdOf("{tvdb-13}", MediaType.Series)).isEqualTo("tt99")
        verify(exactly = 0) { tvdbService.findById(any()) }
    }

    @Test
    fun shouldTellTheTheatricalYearsOfATmdbMovieOnly() {
        every { tmdbService.movieTheatricalYears("11") } returns listOf(2005, 2008, 2009, 2010, 2011)
        every { tmdbService.movieTheatricalYears("18") } throws IllegalStateException("offline")
        every { tmdbService.movieTheatricalYears("19") } returns emptyList()

        assertThat(mediaProxyService.theatricalYearsOf(movie)).containsExactly(2008, 2009, 2010)
        assertThat(mediaProxyService.theatricalYearsOf(movie.copy(id = "{tmdb-18}"))).isEmpty()
        assertThat(mediaProxyService.theatricalYearsOf(movie.copy(id = "{tmdb-19}"))).isEmpty()
        assertThat(mediaProxyService.theatricalYearsOf(tmdbSeries)).isEmpty()
        assertThat(mediaProxyService.theatricalYearsOf(movie.copy(id = null))).isEmpty()
        assertThat(mediaProxyService.theatricalYearsOf(movie.copy(id = " "))).isEmpty()
        assertThat(mediaProxyService.theatricalYearsOf(movie.copy(id = "no id"))).isEmpty()
        assertThat(mediaProxyService.theatricalYearsOf(movie.copy(id = "{tvdb-11}"))).isEmpty()
        assertThat(mediaProxyService.theatricalYearsOf(movie.copy(year = null))).isEmpty()
    }

    @Test
    fun shouldTellTheSeasonCountOfASeries() {
        every { tvdbService.findById("13") } returns tvdbSeries.copy().also { it.seasonCount = 4 }
        every { tmdbService.findById("12", MediaType.Series) } returns tmdbSeries.copy().also { it.seasonCount = 3 }
        every { tmdbService.findById("20", MediaType.Series) } throws IllegalStateException("offline")

        assertThat(mediaProxyService.seasonCountOf(tvdbSeries)).isEqualTo(4)
        assertThat(mediaProxyService.seasonCountOf(tmdbSeries)).isEqualTo(3)
        assertThat(mediaProxyService.seasonCountOf(tmdbSeries.copy(id = "{tmdb-20}"))).isNull()
        assertThat(mediaProxyService.seasonCountOf(tmdbSeries.copy().also { it.seasonCount = 7 })).isEqualTo(7)
        assertThat(mediaProxyService.seasonCountOf(movie)).isNull()
        assertThat(mediaProxyService.seasonCountOf(tmdbSeries.copy(id = null))).isNull()
        assertThat(mediaProxyService.seasonCountOf(tmdbSeries.copy(id = "no id"))).isNull()
    }

    @Test
    fun shouldFindTheExactMatchWithAndWithoutAYear() {
        every { tmdbService.search("Kuvelo Darim") } returns listOf(movie)
        every { tvdbService.search("Kuvelo Darim") } returns emptyList()
        every { tmdbService.search("Kuvelo Darim", 2010) } returns listOf(movie)
        every { tvdbService.search("Kuvelo Darim", 2010) } returns emptyList()

        assertThat(mediaProxyService.findExactMatch("Kuvelo Darim", null)).isEqualTo(movie)
        assertThat(mediaProxyService.findExactMatch("Kuvelo Darim", 2010)).isEqualTo(movie)
    }

    @Test
    fun shouldFindATitleWhichContainsTheYear() {
        val withYear = MediaItem("Space 1999", "Space 1999", 1975, MediaType.Series, "{tvdb-21}")
        every { tmdbService.search("Space", 1999) } returns emptyList()
        every { tvdbService.search("Space", 1999) } returns null
        every { tmdbService.search("Space 1999") } returns emptyList()
        every { tvdbService.search("Space 1999") } returns listOf(withYear)

        val match = mediaProxyService.lookUpExactMatch("Space", 1999)

        assertThat(match.item).isEqualTo(withYear)
        // TVDB couldn't be asked for the year
        assertThat(match.complete).isFalse
    }

    @Test
    fun shouldKeepTheEntriesWhichFailOrFindNothingOnARefresh() {
        mediaProxyService.mediaCache.put("search:Kolu Pabi", MediaCache.Entry(System.currentTimeMillis(), listOf(tvdbSeries)))
        mediaProxyService.mediaCache.put("search:Kuvelo Darim", MediaCache.Entry(System.currentTimeMillis(), listOf(movie)))
        every { tmdbService.search("Kolu Pabi") } throws IllegalStateException("offline")
        every { tvdbService.search("Kolu Pabi") } returns emptyList()
        every { tmdbService.search("Kuvelo Darim") } returns emptyList()
        every { tvdbService.search("Kuvelo Darim") } returns emptyList()

        assertThat(mediaProxyService.refreshCache(entriesPerSecond = 1000)).isZero
        assertThat(mediaProxyService.search("Kolu Pabi")).containsExactly(tvdbSeries)
        assertThat(mediaProxyService.search("Kuvelo Darim")).containsExactly(movie)
    }

    @Test
    fun shouldTellTheOtherYearsOfAMovieTheClosestFirst() {
        every { tmdbService.movieTheatricalYears("11") } returns listOf(1990, 2007, 2008, 2009, 2010, 2011, 2013, 2014)

        assertThat(mediaProxyService.otherYearsOf(movie)).containsExactly(2009, 2011, 2008, 2007, 2013)
        assertThat(mediaProxyService.otherYearsOf(tmdbSeries)).isEmpty()
        assertThat(mediaProxyService.otherYearsOf(movie.copy(year = null))).isEmpty()
    }
}
