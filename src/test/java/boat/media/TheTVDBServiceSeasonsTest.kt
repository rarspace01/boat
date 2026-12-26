package boat.media

import boat.core.HttpHelper
import io.mockk.mockk
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

internal class TheTVDBServiceSeasonsTest {

    private val service = TheTVDBService(mockk<HttpHelper>())

    private fun series(seasons: String) =
        """{"data":{"id":334824,"name":"Dobi","year":"2017","seasons":$seasons}}"""

    @Test
    fun shouldCountTheOfficialSeasonsWithoutSpecialsAndOtherOrders() {
        val page = series(
            """[{"number":0,"type":{"type":"official"}},{"number":1,"type":{"type":"official"}},{"number":2,"type":{"type":"official"}},
            {"number":3,"type":{"type":"official"}},{"number":0,"type":{"type":"dvd"}},{"number":5,"type":{"type":"dvd"}},{"number":1,"type":{"type":"absolute"}}]"""
        )

        assertThat(service.parseSeriesPage(page)?.seasonCount).isEqualTo(3)
    }

    @Test
    fun shouldCountMoreThanTenSeasonsInAnyOrder() {
        val official = (17 downTo 0).joinToString(",") { """{"number":$it,"type":{"id":1,"name":"Aired Order","type":"official","alternateName":null}}""" }
        val page = series("""[$official,{"number":20,"type":{"id":2,"name":"DVD Order","type":"dvd","alternateName":null}}]""")

        assertThat(service.parseSeriesPage(page)?.seasonCount).isEqualTo(17)
    }

    @Test
    fun shouldNotMakeUpASeasonCount() {
        assertThat(service.parseSeriesPage(series("[]"))?.seasonCount).isNull()
        assertThat(service.parseSeriesPage("""{"data":{"id":1,"name":"No seasons field","year":"2000"}}""")?.seasonCount).isNull()
        assertThat(service.parseSeriesPage(series("""[{"number":0,"type":{"type":"official"}}]"""))?.seasonCount).isNull()
    }

    @Test
    fun shouldReadTheEpisodeNumbersOfASeasonAlsoWithoutRuntime() {
        val page = """{"data":{"episodes":[{"seasonNumber":1,"number":1,"runtime":24},{"seasonNumber":1,"number":2,"runtime":null},{"seasonNumber":2,"number":1,"runtime":24}]}}"""

        assertThat(service.parseEpisodeNumbers(page, 1)).containsExactlyInAnyOrder(1, 2)
        assertThat(service.parseEpisodeNumbers("""{"status":"failure"}""", 1)).isEmpty()
    }

    @Test
    fun shouldReadTheEpisodeTableWithAbsoluteNumbers() {
        val page = """{"data":{"episodes":[{"seasonNumber":0,"number":1,"absoluteNumber":null},{"seasonNumber":1,"number":2,"absoluteNumber":2},
            {"seasonNumber":2,"number":1,"absoluteNumber":59},{"seasonNumber":2,"number":2}]},"links":{"next":"https://x?page=1"}}"""

        val (episodes, hasNext) = service.parseEpisodeTable(page)!!

        assertThat(episodes).containsExactly(
            TheTVDBService.EpisodeNumbers(1, 2, 2), TheTVDBService.EpisodeNumbers(2, 1, 59), TheTVDBService.EpisodeNumbers(2, 2, null)
        )
        assertThat(hasNext).isTrue()
        assertThat(service.parseEpisodeTable("""{"data":{"episodes":[]},"links":{"next":null}}""")).isEqualTo(emptyList<TheTVDBService.EpisodeNumbers>() to false)
        assertThat(service.parseEpisodeTable("""{"status":"failure"}""")).isNull()
    }

    @Test
    fun shouldReadTheAirDateOfAnEpisode() {
        val page = """{"data":{"episodes":[{"seasonNumber":1,"number":1,"aired":"2009-03-01"},{"seasonNumber":1,"number":2,"aired":null},
            {"seasonNumber":1,"number":3,"aired":"soon"}]},"links":{"next":null}}"""

        val (episodes, _) = service.parseEpisodeTable(page)!!

        assertThat(episodes.map { it.aired }).containsExactly(java.time.LocalDate.of(2009, 3, 1), null, null)
    }

    @Test
    fun shouldReadTheGermanNames() {
        assertThat(service.parseTranslation("""{"data":{"name":"Kolu","aliases":["Pabi","Kolu"],"language":"deu"}}""")).containsExactly("Kolu", "Pabi")
        assertThat(service.parseTranslation("""{"data":{"name":null}}""")).isEmpty()
        assertThat(service.parseTranslation("""{"status":"failure","data":null}""")).isEmpty()
    }

    @Test
    fun shouldReadTheGermanTitlesOfTmdb() {
        val tmdb = TheMovieDataBaseService(boat.core.HttpHelper())
        assertThat(tmdb.parseGermanTitles("""{"title":"Der Pabi","alternative_titles":{"titles":[{"iso_3166_1":"DE","title":"Kolu"},{"iso_3166_1":"US","title":"The Pabi"}]}}"""))
            .containsExactly("Der Pabi", "Kolu")
        assertThat(tmdb.parseGermanTitles("""{"name":"Pabi","alternative_titles":{"results":[{"iso_3166_1":"AT","title":"Kolu"}]}}""")).containsExactly("Pabi", "Kolu")
        assertThat(tmdb.parseGermanTitles("""{"success":false}""")).isEmpty()
    }

    @Test
    fun shouldReadTheNamesOfTheEpisodes() {
        val page = """{"data":{"episodes":[{"seasonNumber":1,"number":1,"name":"Alu","aired":"2009-03-01"},{"seasonNumber":1,"number":2,"name":null},
            {"seasonNumber":0,"number":1,"name":"Special"}]},"links":{"next":null}}"""

        assertThat(service.parseEpisodeTitles(page)!!.first).containsExactly(
            TheTVDBService.EpisodeTitle(1, 1, listOf("Alu"), java.time.LocalDate.of(2009, 3, 1)), TheTVDBService.EpisodeTitle(1, 2, emptyList())
        )
        assertThat(service.parseEpisodeTitles("")).isNull()
    }
}
