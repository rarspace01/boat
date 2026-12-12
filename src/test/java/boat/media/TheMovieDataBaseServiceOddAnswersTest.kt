package boat.media

import boat.core.HttpHelper
import io.mockk.every
import io.mockk.mockk
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

/**
 * Answers of TMDB which are empty, broken or miss fields: they are taken as unknown, never as an error.
 */
internal class TheMovieDataBaseServiceOddAnswersTest {

    private val httpHelper: HttpHelper = mockk()
    private val service = TheMovieDataBaseService(httpHelper).also { it.pause = {} }

    @Test
    fun shouldTakeEmptyAndBrokenAnswersAsUnknown() {
        listOf(null, "", "not json", "[]", "{}").forEach { page ->
            assertThat(service.parseImdbId(page)).isNull()
            assertThat(service.parseSeasonNames(page)).isEmpty()
            assertThat(service.parseAlternativeTitles(page)).isEmpty()
            assertThat(service.parseTheatricalYears(page)).isEmpty()
            assertThat(service.parseRuntime(page)).isNull()
            assertThat(service.parseEpisodeRuntimes(page)).isEmpty()
            assertThat(service.parseEpisodeNumbers(page)).isEmpty()
            assertThat(service.parseFoundSeriesId(page)).isNull()
            assertThat(service.parseDetailsPage(page, MediaType.Movie)).isNull()
        }
    }

    @Test
    fun shouldOnlyTakeAnImdbIdOfIMDb() {
        assertThat(service.parseImdbId("""{"imdb_id":"tt123"}""")).isEqualTo("tt123")
        assertThat(service.parseImdbId("""{"imdb_id":null}""")).isNull()
        assertThat(service.parseImdbId("""{"imdb_id":"nm123"}""")).isNull()
    }

    @Test
    fun shouldSkipSeasonsWithoutNumberOrName() {
        val page = """{"seasons":[
            {"season_number":0,"name":"Specials"},
            {"season_number":1,"name":"Wobe"},
            {"season_number":null,"name":"Lada"},
            {"season_number":2,"name":null},
            {"season_number":3,"name":" "},
            {"name":"Pumo"},
            "not an object",
            {"season_number":4,"name":"Rabe"}]}"""

        assertThat(service.parseSeasonNames(page)).containsExactlyEntriesOf(mapOf(1 to "Wobe", 4 to "Rabe"))
        assertThat(service.parseSeasonNames("""{"seasons":"none"}""")).isEmpty()
    }

    @Test
    fun shouldSkipAlternativeTitlesWithoutTitle() {
        val page = """{"results":[{"title":"Wobe"},{"title":null},{"title":""},{"iso":"DE"},"text"]}"""

        assertThat(service.parseAlternativeTitles(page)).containsExactly("Wobe")
        assertThat(service.parseAlternativeTitles("""{"results":{}}""")).isEmpty()
    }

    @Test
    fun shouldOnlyTakeTheTheatricalReleasesWithADate() {
        val page = """{"results":[{"release_dates":[
            {"type":1,"release_date":"2009-05-01T00:00:00.000Z"},
            {"type":3,"release_date":"2010-01-01T00:00:00.000Z"},
            {"type":4,"release_date":"2011-01-01T00:00:00.000Z"},
            {"type":null,"release_date":"2008-01-01T00:00:00.000Z"},
            {"type":2,"release_date":null},
            {"type":2,"release_date":"soon"}]}]}"""

        assertThat(service.parseTheatricalYears(page)).containsExactly(2009, 2010)
    }

    @Test
    fun shouldSkipEpisodesWithoutNumberOrRuntime() {
        val page = """{"episodes":[
            {"episode_number":1,"runtime":42},
            {"episode_number":2,"runtime":0},
            {"episode_number":3,"runtime":null},
            {"episode_number":null,"runtime":30},
            {"runtime":30}]}"""

        assertThat(service.parseEpisodeRuntimes(page)).containsExactlyEntriesOf(mapOf(1 to 42))
        assertThat(service.parseEpisodeNumbers(page)).containsExactlyInAnyOrder(1, 2, 3)
    }

    @Test
    fun shouldReadTheDetailsOfASeriesAndAMovie() {
        val series = service.parseDetailsPage(
            """{"id":5,"name":"Kolu Pabi","original_name":"Kolu Pabi","first_air_date":"2001-02-03","number_of_seasons":4}""",
            MediaType.Series
        )!!
        val movie = service.parseDetailsPage("""{"id":6,"original_title":"Kuvelo","release_date":"no date","season_count":1}""", MediaType.Movie)!!

        assertThat(series.type).isEqualTo(MediaType.Series)
        assertThat(series.year).isEqualTo(2001)
        assertThat(series.seasonCount).isEqualTo(4)
        assertThat(movie.title).isEqualTo("Kuvelo")
        assertThat(movie.year).isNull()
        assertThat(movie.seasonCount).isEqualTo(1)
        assertThat(service.parseDetailsPage("""{"id":7}""", MediaType.Movie)).isNull()
        assertThat(service.parseDetailsPage("""{"name":"no id"}""", MediaType.Series)).isNull()
    }

    @Test
    fun shouldTakeTheTypeOfATypedSearchAndSkipResultsWithoutAType() {
        val page = """{"results":[{"id":1,"title":"Kuvelo"},{"id":2,"media_type":"person","name":"Someone"}]}"""

        assertThat(service.parseResponsePage(page, "movie")!!.map { it.type }).containsExactly(MediaType.Movie)
        assertThat(service.parseResponsePage(page)).isEmpty()
        assertThat(service.parseResponsePage("""{"results":{}}""")).isNull()
    }

    @Test
    fun shouldTakeAnOtherTypeAsOther() {
        val page = """{"results":[{"id":1,"media_type":"collection","title":"Kuvelo Collection"}]}"""

        assertThat(service.parseResponsePage(page)!!.single().type).isEqualTo(MediaType.Other)
    }

    @Test
    fun shouldFindTheTmdbIdOfATvdbSeries() {
        assertThat(service.parseFoundSeriesId("""{"tv_results":[{"id":77}]}""")).isEqualTo("77")
        assertThat(service.parseFoundSeriesId("""{"tv_results":[]}""")).isNull()
    }

    @Test
    fun shouldTryARequestWhichWasOneTooManyOnceMore() {
        every { httpHelper.getPageResponse(any()) } returnsMany listOf(
            HttpHelper.PageResponse(429, ""),
            HttpHelper.PageResponse(429, ""),
        )

        assertThat(service.search("Kuvelo")).isNull()
        assertThat(service.search(null)).isEmpty()
    }
}
