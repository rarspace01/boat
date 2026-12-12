package boat.media

import boat.core.HttpHelper
import io.mockk.mockk
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

/** What the parsers of the TVDB answers make of unusual or broken answers, and which title they choose. */
internal class TheTVDBServiceParsingTest {

    private val service = TheTVDBService(mockk<HttpHelper>())

    private fun titleOf(media: String): String? = service.parseResponsePage("""{"data":[$media]}""")?.single()?.title

    @Test
    fun shouldNotReadAnythingFromAnswersWhichAreNoResults() {
        assertThat(service.parseResponsePage(null)).isNull()
        assertThat(service.parseResponsePage(" ")).isNull()
        assertThat(service.parseResponsePage("[]")).isEmpty()
        assertThat(service.parseResponsePage("""{"status":"failure"}""")).isEmpty()
        assertThat(service.parseResponsePage("""{"data":{"name":"not a list"}}""")).isEmpty()
        assertThat(service.parseResponsePage("not json {")).isEmpty()
        // no name, no title
        assertThat(service.parseResponsePage("""{"data":[{"type":"series"},{"name":null,"type":"movie"}]}""")).isEmpty()
    }

    @Test
    fun shouldReadTheTypeYearAndIdOfAResult() {
        val items = service.parseResponsePage(
            """{"data":[{"name":"Ubola","type":"movie","year":"2001-04-05","tvdb_id":"12"},{"name":"Ubola","type":"tv show","year":null},
            {"name":"Ubola","type":"person","year":"unknown"},{"name":"Ubola"}]}"""
        )!!

        assertThat(items.map { it.type }).containsExactly(MediaType.Movie, MediaType.Series, MediaType.Other, MediaType.Other)
        assertThat(items.map { it.year }).containsExactly(2001, null, null, null)
        assertThat(items.map { it.id }).containsExactly("{tvdb-12}", null, null, null)
    }

    @Test
    fun shouldPreferTheGermanTitleOfAGermanSeries() {
        assertThat(titleOf("""{"name":"Okifar","primary_language":"deu","translations":{"deu":"Okifar Deutsch"}}""")).isEqualTo("Okifar Deutsch")
        assertThat(titleOf("""{"name":"Okifar","primary_language":"ger","translations":{"de":{"name":"Okifar Objekt"}}}""")).isEqualTo("Okifar Objekt")
        assertThat(titleOf("""{"name":"Okifar","country":"aut","translations":[{"language":"en","name":"Okifar En"},{"language":"DEU","name":"Okifar Liste"}]}"""))
            .isEqualTo("Okifar Liste")
        // without a German translation the original name, which is the German one
        assertThat(titleOf("""{"name":"Okifar","originalCountry":"che","translations":{"deu":null,"de":{"name":""},"eng":"Okifar En"}}""")).isEqualTo("Okifar")
        assertThat(titleOf("""{"name":"Okifar","language":"de","translations":[{"language":"deu","name":null},"text",{"name":"Okifar Ohne"}]}"""))
            .isEqualTo("Okifar")
    }

    @Test
    fun shouldPreferTheEnglishTitleOfAnyOtherSeries() {
        assertThat(titleOf("""{"name":"Okifar","primary_language":"fra","secondary_name":"Okifar Second"}""")).isEqualTo("Okifar Second")
        assertThat(titleOf("""{"name":"Okifar","secondary_name":"","translations":{"eng":"Okifar Eng"}}""")).isEqualTo("Okifar Eng")
        assertThat(titleOf("""{"name":"Okifar","translations":{"eng":null,"en":{"name":"Okifar Objekt"}}}""")).isEqualTo("Okifar Objekt")
        assertThat(titleOf("""{"name":"Okifar","translations":[{"language":"jpn","name":"Okifar Jp"},{"language":"english","name":"Okifar Liste"}]}"""))
            .isEqualTo("Okifar Liste")
        assertThat(titleOf("""{"name":"Okifar","translations":[{"language":"eng","name":""},{"language":"en","name":null},"text"]}""")).isEqualTo("Okifar")
    }

    @Test
    fun shouldUseALatinAliasForANameInAnotherScript() {
        assertThat(titleOf("""{"name":"オキファル","aliases":["オキ","Okifaru"]}""")).isEqualTo("Okifaru")
        assertThat(titleOf("""{"name":"オキファル","aliases":[{"name":"オキ"},{"name":"Okifaru Objekt"}]}""")).isEqualTo("Okifaru Objekt")
        assertThat(titleOf("""{"name":"オキファル","aliases":[{"language":"jpn"}]}""")).isEqualTo("オキファル")
        assertThat(titleOf("""{"name":"オキファル","aliases":{"name":"Okifaru"}}""")).isEqualTo("オキファル")
        // a latin name keeps its name even with aliases
        assertThat(titleOf("""{"name":"Okifar","aliases":["Okifaru"]}""")).isEqualTo("Okifar")
    }

    @Test
    fun shouldReadAliasesImdbIdAndPosterOfASeriesPage() {
        val item = service.parseSeriesPage(
            """{"data":{"id":7,"name":"Ubola","firstAired":"2015-01-01","image":"https://img.example/u.jpg",
            "aliases":[{"name":"Ubola Alias"},{"name":null},"",{"language":"eng"}],
            "remoteIds":[{"id":"12","sourceName":"TMDB"},"text",{"id":"no-tt","sourceName":"IMDB"}],
            "translations":{"nameTranslations":["eng"]}}}"""
        )!!

        assertThat(item.aliases).containsExactly("Ubola Alias")
        // the IMDb entry is no IMDb id
        assertThat(item.imdbId).isNull()
        assertThat(item.posterUrl).isEqualTo("https://img.example/u.jpg")
        assertThat(item.year).isEqualTo(2015)
        assertThat(item.id).isEqualTo("{tvdb-7}")
        assertThat(service.parseSeriesPage("""{"data":{"id":7,"name":"Ubola","remoteIds":[{"id":"tt0000007","sourceName":"IMDB"}],"image":""}}""")!!)
            .extracting({ it.imdbId }, { it.posterUrl }).containsExactly("tt0000007", null)
    }

    @Test
    fun shouldNotReadASeriesPageWhichIsNone() {
        assertThat(service.parseSeriesPage(null)).isNull()
        assertThat(service.parseSeriesPage("[1]")).isNull()
        assertThat(service.parseSeriesPage("""{"data":[]}""")).isNull()
        assertThat(service.parseSeriesPage("""{"status":"failure"}""")).isNull()
        assertThat(service.parseSeriesPage("not json {")).isNull()
        // seasons which aren't official or have no number don't count
        assertThat(service.parseSeriesPage("""{"data":{"id":1,"name":"Ubola","translations":[],"seasons":["text",{"number":3},{"number":null,"type":{"type":"official"}},
            {"number":2,"type":"official"},{"number":1,"type":{"type":null}},{"number":4,"type":{"type":"official"}}]}}""")?.seasonCount).isEqualTo(4)
        assertThat(service.parseSeriesPage("""{"data":{"id":1,"name":"Ubola","seasons":{"number":1}}}""")?.seasonCount).isNull()
    }

    @Test
    fun shouldReadOnlyTheNamedOfficialSeasons() {
        val page = """{"data":{"seasons":["text",{"number":1,"name":"Erste","type":{"type":"official"}},{"number":2,"name":null,"type":{"type":"official"}},
            {"number":3,"name":" ","type":{"type":"official"}},{"number":4,"name":"Dvd","type":{"type":"dvd"}},{"number":0,"name":"Specials","type":{"type":"official"}},
            {"number":null,"name":"Ohne","type":{"type":"official"}},{"number":5,"name":"Ohne Typ"},{"number":6,"name":"Typ null","type":{"type":null}},
            {"number":7,"name":"Typ Text","type":"official"}]}}"""

        assertThat(service.parseSeasonNames(page)).isEqualTo(mapOf(1 to "Erste"))
        assertThat(service.parseSeasonNames(null)).isEmpty()
        assertThat(service.parseSeasonNames(" ")).isEmpty()
        assertThat(service.parseSeasonNames("""{"data":[]}""")).isEmpty()
        assertThat(service.parseSeasonNames("""{"data":{"seasons":{"number":1}}}""")).isEmpty()
        assertThat(service.parseSeasonNames("""{"data":{}}""")).isEmpty()
        assertThat(service.parseSeasonNames("""{"status":"failure"}""")).isEmpty()
        assertThat(service.parseSeasonNames("not json {")).isEmpty()
    }

    @Test
    fun shouldSkipEpisodesWithoutUsableNumbers() {
        val page = """{"data":{"episodes":[{"seasonNumber":null,"number":1},{"seasonNumber":1,"number":null,"runtime":20},{"seasonNumber":1,"number":0},
            {"seasonNumber":1,"number":3,"absoluteNumber":0,"runtime":0},{"seasonNumber":1,"number":4,"runtime":null},{"number":5},{"seasonNumber":1},
            {"seasonNumber":1,"number":6,"runtime":30}]},"links":{"next":null}}"""

        val (episodes, hasNext) = service.parseEpisodeTable(page)!!
        assertThat(episodes).containsExactly(TheTVDBService.EpisodeNumbers(1, 3, null), TheTVDBService.EpisodeNumbers(1, 4, null), TheTVDBService.EpisodeNumbers(1, 6, null))
        assertThat(hasNext).isFalse()
        assertThat(service.parseEpisodeTable("""{"data":{"episodes":[]},"links":"none"}""")!!.second).isFalse()
        assertThat(service.parseEpisodeTable("""{"data":{"episodes":[]}}""")!!.second).isFalse()
        assertThat(service.parseEpisodeTable(" ")).isNull()

        // no episode 0, like in the table and the runtimes
        assertThat(service.parseEpisodeNumbers(page, 1)).containsExactlyInAnyOrder(3, 4, 6)
        assertThat(service.parseEpisodeNumbers(null, 1)).isEmpty()
        assertThat(service.parseEpisodeRuntimes(page, 1)).isEqualTo(mapOf(6 to 30))
        assertThat(service.parseEpisodeRuntimes(page, 2)).isEmpty()
        assertThat(service.parseEpisodeRuntimes(" ", 1)).isEmpty()
        assertThat(service.parseEpisodeRuntimes("""{"status":"failure"}""", 1)).isEmpty()
    }
}
