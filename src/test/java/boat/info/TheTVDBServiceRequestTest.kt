package boat.info

import boat.utilities.HttpHelper
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

/** The urls the lookups of [TheTVDBService] ask for after the login and what they read from the answers. */
internal class TheTVDBServiceRequestTest {

    private val httpHelper: HttpHelper = mockk()
    private val service = TheTVDBService(httpHelper)
    private val api = "https://api4.thetvdb.com/v4"
    private val bearer = mapOf("Authorization" to "Bearer t")

    private fun loggedIn() {
        every { httpHelper.getPage("$api/login", anyNullable<String>(), anyNullable<Map<String, String>>()) } returns """{"data":{"token":"t"}}"""
    }

    private fun answer(url: String, page: String) {
        every { httpHelper.getPage(url, null, bearer) } returns page
    }

    private fun searchUrl(query: String) = "$api/search?q=$query&type=series"

    private fun hit(id: Int, name: String) = """{"tvdb_id":"$id","name":"$name","type":"series","year":"2020"}"""

    @Test
    fun shouldAlsoSearchAnAbbreviationWithDots() {
        loggedIn()
        answer(searchUrl("OSG"), """{"data":[${hit(1, "OSG")}]}""")
        answer(searchUrl("O.S.G"), """{"data":[${hit(1, "OSG")}]}""")
        answer(searchUrl("O.S.G."), """{"data":[${hit(2, "O.S.G.")}]}""")

        val found = service.search("OSG", 2020)!!

        assertThat(found.map { it.title }).containsExactly("OSG", "O.S.G.")
    }

    @Test
    fun shouldAlsoSearchADottedNameWithoutDots() {
        loggedIn()
        answer(searchUrl("O.S.G."), """{"data":[]}""")
        answer(searchUrl("OSG"), """{"data":[${hit(1, "OSG")}]}""")

        assertThat(service.search("O.S.G.")!!.map { it.title }).containsExactly("OSG")
        verify { httpHelper.getPage(searchUrl("OSG"), null, bearer) }
    }

    @Test
    fun shouldSearchOnlyOnceForADotOnly() {
        loggedIn()
        answer(searchUrl("."), """{"data":[]}""")

        assertThat(service.search(".")).isEmpty()
        assertThat(service.search(null)).isEmpty()
        verify(exactly = 1) { httpHelper.getPage(match { it.contains("/search?") }, null, bearer) }
    }

    @Test
    fun shouldReadTheOfficialSeasonNames() {
        loggedIn()
        answer(
            "$api/series/77/extended?meta=translations&short=true",
            """{"data":{"seasons":[{"number":1,"name":"Beginnings","type":{"type":"official"}},{"number":2,"name":"DVD One","type":{"type":"dvd"}},
                {"number":0,"name":"Specials","type":{"type":"official"}},{"number":3,"name":" ","type":{"type":"official"}},"odd"]}}"""
        )

        assertThat(service.seasonNames("77")).containsExactlyEntriesOf(mapOf(1 to "Beginnings"))
        assertThat(service.parseSeasonNames("""{"data":{}}""")).isEmpty()
        assertThat(service.parseSeasonNames("not json {")).isEmpty()
    }

    @Test
    fun shouldReadTheEpisodesOfASeason() {
        loggedIn()
        answer(
            "$api/series/77/episodes/default?season=2&page=0",
            """{"data":{"episodes":[{"seasonNumber":2,"number":1,"runtime":42},{"seasonNumber":2,"number":2,"runtime":0},{"seasonNumber":1,"number":1,"runtime":40}]}}"""
        )

        assertThat(service.episodeRuntimes("77", 2)).containsExactlyEntriesOf(mapOf(1 to 42))
        assertThat(service.episodeNumbers("77", 2)).containsExactlyInAnyOrder(1, 2)
        assertThat(service.parseEpisodeRuntimes("not json {", 1)).isEmpty()
        assertThat(service.parseEpisodeNumbers("not json {", 1)).isEmpty()
    }

    @Test
    fun shouldReadTheEpisodeTableOverAllPages() {
        loggedIn()
        answer("$api/series/77/episodes/default?page=0", """{"data":{"episodes":[{"seasonNumber":1,"number":1,"absoluteNumber":1}]},"links":{"next":"page=1"}}""")
        answer("$api/series/77/episodes/default?page=1", """{"data":{"episodes":[{"seasonNumber":2,"number":1,"absoluteNumber":2}]},"links":{"next":null}}""")

        assertThat(service.episodeNumberTable("77")).containsExactly(
            TheTVDBService.EpisodeNumbers(1, 1, 1), TheTVDBService.EpisodeNumbers(2, 1, 2)
        )
    }

    @Test
    fun shouldStopTheEpisodeTableAtAnUnusablePage() {
        loggedIn()
        answer("$api/series/77/episodes/default?page=0", """{"data":{"episodes":[{"seasonNumber":1,"number":1}]},"links":{"next":"page=1"}}""")
        answer("$api/series/77/episodes/default?page=1", "")

        assertThat(service.episodeNumberTable("77")).containsExactly(TheTVDBService.EpisodeNumbers(1, 1, null))
    }

    @Test
    fun shouldAskNothingWithoutLogin() {
        every { httpHelper.getPage("$api/login", anyNullable<String>(), anyNullable<Map<String, String>>()) } returns "not json {"

        assertThat(service.seasonNames("77")).isEmpty()
        assertThat(service.episodeRuntimes("77", 1)).isEmpty()
        assertThat(service.episodeNumberTable("77")).isEmpty()
        assertThat(service.episodeNumbers("77", 1)).isEmpty()
        assertThat(service.findById("77")).isNull()
        verify(exactly = 0) { httpHelper.getPage(match { it.contains("/series/") }, anyNullable<String>(), anyNullable<Map<String, String>>()) }
    }

    @Test
    fun shouldReadNothingFromUnusableSearchAnswers() {
        assertThat(service.parseResponsePage("[]")).isEmpty()
        assertThat(service.parseResponsePage("""{"data":{}}""")).isEmpty()
        assertThat(service.parseResponsePage("""{"data":[1]}""")).isEmpty()
        assertThat(service.parseSeriesPage("not json {")).isNull()
        assertThat(service.parseSeriesPage("[]")).isNull()
    }
}
