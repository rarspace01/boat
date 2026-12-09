package boat.info

import boat.utilities.HttpHelper
import io.mockk.mockk
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

internal class TheMovieDataBaseServiceResponseTest {

    private val service = TheMovieDataBaseService(mockk<HttpHelper>())

    @Test
    fun shouldReturnNullIfThereWasNoUsableAnswer() {
        assertThat(service.parseResponsePage(null)).isNull()
        assertThat(service.parseResponsePage("")).isNull()
        assertThat(service.parseResponsePage("<html>502 Bad Gateway</html>")).isNull()
        assertThat(service.parseResponsePage("[]")).isNull()
        assertThat(service.parseResponsePage("""{"status_code":7,"status_message":"Invalid API key","success":false}""")).isNull()
    }

    @Test
    fun shouldReturnAnEmptyListForAnAnswerWithoutResults() {
        assertThat(service.parseResponsePage("""{"page":1,"results":[],"total_results":0}""")).isEmpty()
    }

    @Test
    fun shouldReadTheTvdbIdOfASeries() {
        assertThat(service.parseTvdbId("""{"id":34549,"imdb_id":"tt1","tvdb_id":184871,"tvrage_id":null}""")).isEqualTo("184871")
        assertThat(service.parseTvdbId("""{"id":34549,"tvdb_id":null}""")).isNull()
        assertThat(service.parseTvdbId("""{"status_code":34,"success":false}""")).isNull()
        assertThat(service.parseTvdbId("<html>502 Bad Gateway</html>")).isNull()
        assertThat(service.parseTvdbId(null)).isNull()
    }

    @Test
    fun shouldReadTheAlternativeTitlesOfASeries() {
        assertThat(service.parseAlternativeTitles("""{"id":1,"results":[{"iso_3166_1":"US","title":"Hrefib, M.D.","type":""},{"iso_3166_1":"DE","title":"Dr. Hrefib","type":""},{"title":null}]}"""))
            .containsExactly("Hrefib, M.D.", "Dr. Hrefib")
        assertThat(service.parseAlternativeTitles("""{"status_code":34,"success":false}""")).isEmpty()
        assertThat(service.parseAlternativeTitles("<html>502 Bad Gateway</html>")).isEmpty()
        assertThat(service.parseAlternativeTitles(null)).isEmpty()
    }

    @Test
    fun shouldReadTheTheatricalYearsOfAMovie() {
        val page = """{"id":1,"results":[
            {"iso_3166_1":"US","release_dates":[{"type":1,"release_date":"1981-10-15T00:00:00.000Z"},{"type":3,"release_date":"1983-04-15T00:00:00.000Z"},{"type":5,"release_date":"2001-01-01T00:00:00.000Z"}]},
            {"iso_3166_1":"GB","release_dates":[{"type":3,"release_date":"1983-01-16T00:00:00.000Z"},{"type":2,"release_date":null}]}]}"""

        assertThat(service.parseTheatricalYears(page)).containsExactly(1981, 1983)
        assertThat(service.parseTheatricalYears(null)).isEmpty()
        assertThat(service.parseTheatricalYears("""{"status_code":34,"success":false}""")).isEmpty()
    }

    @Test
    fun shouldReadTheEpisodeNumbersAlsoWithoutRuntime() {
        val page = """{"episodes":[{"episode_number":1,"runtime":24},{"episode_number":2,"runtime":null},{"episode_number":4}]}"""

        assertThat(service.parseEpisodeNumbers(page)).containsExactlyInAnyOrder(1, 2, 4)
        assertThat(service.parseEpisodeNumbers("""{"success":false}""")).isEmpty()
        assertThat(service.parseEpisodeNumbers(null)).isEmpty()
    }

    @Test
    fun shouldReadTheTmdbIdFoundByATvdbId() {
        assertThat(service.parseFoundSeriesId("""{"movie_results":[],"tv_results":[{"id":46298,"name":"Dobi"}]}""")).isEqualTo("46298")
        assertThat(service.parseFoundSeriesId("""{"movie_results":[],"tv_results":[]}""")).isNull()
        assertThat(service.parseFoundSeriesId("""{"success":false}""")).isNull()
    }
}
