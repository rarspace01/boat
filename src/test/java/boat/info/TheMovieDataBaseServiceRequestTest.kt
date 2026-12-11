package boat.info

import boat.expectedErrors
import boat.utilities.HttpHelper
import io.github.resilience4j.ratelimiter.RateLimiter
import io.github.resilience4j.ratelimiter.RateLimiterConfig
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.time.Duration

/** The urls the lookups of [TheMovieDataBaseService] ask for and what they read from the answers. */
internal class TheMovieDataBaseServiceRequestTest {

    private val httpHelper: HttpHelper = mockk()
    private val service = TheMovieDataBaseService(httpHelper).apply { pause = {} }
    private val api = "https://api.themoviedb.org/3"

    private fun answer(url: String, page: String) {
        every { httpHelper.getPageResponse(url) } returns HttpHelper.PageResponse(200, page)
    }

    @Test
    fun shouldSearchWithAndWithoutTheYear() {
        answer("$api/search/multi?api_key=123456&query=The+Osugol", """{"results":[{"media_type":"tv","id":7,"name":"The Osugol","original_name":"The Osugol","first_air_date":"2020-03-01"}]}""")
        answer("$api/search/multi?api_key=123456&query=The+Osugol&year=2020", """{"results":[{"media_type":"movie","id":8,"title":"The Osugol","release_date":"2020-05-01"}]}""")

        val series = service.search("The Osugol")!!.single()
        assertThat(series.type).isEqualTo(MediaType.Series)
        assertThat(series.year).isEqualTo(2020)
        assertThat(series.id).isEqualTo("{tmdb-7}")
        val movie = service.search("The Osugol", 2020)!!.single()
        assertThat(movie.type).isEqualTo(MediaType.Movie)
        assertThat(movie.originalTitle).isNull()
        assertThat(service.search(null)).isEmpty()
    }

    @Test
    fun shouldSearchOnlyMoviesOrOnlySeriesOfAYear() {
        answer("$api/search/tv?api_key=123456&query=The+Osugol&first_air_date_year=2020", """{"results":[{"id":7,"name":"The Osugol","original_name":"Osugoru"}]}""")
        answer("$api/search/movie?api_key=123456&query=The+Osugol&year=2021", """{"results":[{"id":8,"original_title":"Osugoru","release_date":"not a date"}]}""")

        assertThat(service.search("The Osugol", 2020, MediaType.Series)!!.single().originalTitle).isEqualTo("Osugoru")
        val movie = service.search("The Osugol", 2021, MediaType.Movie)!!.single()
        assertThat(movie.title).isEqualTo("Osugoru")
        assertThat(movie.year).isNull()
    }

    @Test
    fun shouldFindASeriesOrAMovieById() {
        answer("$api/tv/7?api_key=123456", """{"id":7,"name":"The Osugol","original_name":"The Osugol","number_of_seasons":3,"seasons":[{"season_number":0,"name":"Specials"},{"season_number":1,"name":"Beginnings"},{"season_number":2,"name":" "}]}""")
        answer("$api/movie/8?api_key=123456", """{"id":8,"title":"The Osugol","runtime":97}""")

        val series = service.findById("7", MediaType.Series)!!
        assertThat(series.seasonCount).isEqualTo(3)
        assertThat(service.findById("8", MediaType.Movie)!!.type).isEqualTo(MediaType.Movie)
        assertThat(service.seasonNames("7")).containsExactlyEntriesOf(mapOf(1 to "Beginnings"))
        assertThat(service.movieRuntime("8")).isEqualTo(97)
    }

    @Test
    fun shouldReadTheExternalIdsOfASeries() {
        answer("$api/tv/7/external_ids?api_key=123456", """{"tvdb_id":77,"imdb_id":"tt0123456"}""")
        answer("$api/tv/9/external_ids?api_key=123456", """{"tvdb_id":null,"imdb_id":"nm123"}""")

        assertThat(service.tvdbIdOfSeries("7")).isEqualTo("77")
        assertThat(service.imdbId("7")).isEqualTo("tt0123456")
        assertThat(service.tvdbIdOfSeries("9")).isNull()
        assertThat(service.imdbId("9")).isNull()
    }

    @Test
    fun shouldReadTheEpisodesOfASeason() {
        answer("$api/tv/7/season/2?api_key=123456", """{"episodes":[{"episode_number":1,"runtime":42},{"episode_number":2,"runtime":null},{"runtime":40}]}""")

        assertThat(service.episodeRuntimes("7", 2)).containsExactlyEntriesOf(mapOf(1 to 42))
        assertThat(service.episodeNumbers("7", 2)).containsExactlyInAnyOrder(1, 2)
    }

    @Test
    fun shouldReadTheOtherTitlesYearsAndIdsOfTmdb() {
        answer("$api/tv/7/alternative_titles?api_key=123456", """{"results":[{"title":"Osugol Show"},{"title":""}]}""")
        answer("$api/movie/8/release_dates?api_key=123456", """{"results":[{"release_dates":[{"type":3,"release_date":"2021-01-01T00:00:00Z"},{"type":4,"release_date":"2022-01-01T00:00:00Z"}]}]}""")
        answer("$api/find/77?external_source=tvdb_id&api_key=123456", """{"tv_results":[{"id":7}]}""")

        assertThat(service.seriesAlternativeTitles("7")).containsExactly("Osugol Show")
        assertThat(service.movieTheatricalYears("8")).containsExactly(2021)
        assertThat(service.tmdbIdOfTvdbSeries("77")).isEqualTo("7")
    }

    @Test
    fun shouldTellNothingForUnreadableAnswers() {
        every { httpHelper.getPageResponse(any()) } returns HttpHelper.PageResponse(200, "not json {")

        assertThat(service.parseSeasonNames("[]")).isEmpty()
        assertThat(service.seasonNames("7")).isEmpty()
        assertThat(service.movieRuntime("8")).isNull()
        assertThat(service.parseRuntime("""{"runtime":0}""")).isNull()
        assertThat(service.episodeRuntimes("7", 1)).isEmpty()
        assertThat(service.episodeNumbers("7", 1)).isEmpty()
        assertThat(service.tvdbIdOfSeries("7")).isNull()
        assertThat(service.parseAlternativeTitles("[]")).isEmpty()
        assertThat(service.parseTheatricalYears("{}")).isEmpty()
        assertThat(service.parseDetailsPage("[]", MediaType.Movie)).isNull()
        assertThat(service.parseDetailsPage("""{"title":"no id"}""", MediaType.Movie)).isNull()
        assertThat(service.parseDetailsPage("not json {", MediaType.Movie)).isNull()
        assertThat(service.parseResponsePage("""{"results":[{"media_type":"person","id":1,"title":"Someone"}]}""")!!.single().type)
            .isEqualTo(MediaType.Other)
        assertThat(service.parseResponsePage("""{"results":[{"media_type":"movie","id":1}]}""")).isEmpty()
    }

    @Test
    fun shouldGiveUpWhenTheTurnOfARequestDoesNotCome() {
        service.rateLimiter = RateLimiter.of(
            "tmdb-test",
            RateLimiterConfig.custom().limitForPeriod(1).limitRefreshPeriod(Duration.ofHours(1)).timeoutDuration(Duration.ZERO).build()
        )
        every { httpHelper.getPageResponse(any()) } returns HttpHelper.PageResponse(200, """{"results":[]}""")

        assertThat(service.search("The Osugol")).isEmpty()
        val errors = expectedErrors(TheMovieDataBaseService::class.java) {
            assertThat(service.search("The Osugol")).isNull()
        }

        assertThat(errors.map { it.formattedMessage }).containsExactly("gave up waiting for the turn of a TMDB request")
        verify(exactly = 1) { httpHelper.getPageResponse(any()) }
    }
}
