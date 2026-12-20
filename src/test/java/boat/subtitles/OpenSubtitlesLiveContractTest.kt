package boat.subtitles

import boat.core.BoatSettings
import boat.core.HttpHelper
import boat.hoster.LiveContract
import boat.hoster.LiveContract.Type.ARRAY
import boat.hoster.LiveContract.Type.BOOLEAN
import boat.hoster.LiveContract.Type.NUMBER
import boat.hoster.LiveContract.Type.OBJECT
import boat.hoster.LiveContract.Type.STRING
import boat.hoster.LiveContract.assertFields
import boat.hoster.LiveContract.read
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test

/**
 * The real answers of OpenSubtitles to the search of [OpenSubtitles]. Without a key it checks that the search url is
 * taken as it is written (not redirected); with `OPENSUBTITLES_APIKEY` that a search by hash is read and only gives hash
 * matches, and that a search by hash and id together gives both. Only searches: nothing is downloaded, the download
 * limit of the account isn't touched.
 */
@Tag("live")
internal class OpenSubtitlesLiveContractTest {

    private val settings = BoatSettings()
    private val httpHelper = HttpHelper(settings)

    /** The hash of the example video of the OpenSubtitles documentation. */
    private val exampleHash = "8e245d9679d31e12"

    private val url = OpenSubtitles.searchUrl(exampleHash, listOf("en"))

    @Test
    fun theSearchUrlIsTakenAsWritten() {
        val response = httpHelper.getPageResponse(url, mapOf("User-Agent" to OpenSubtitles.USER_AGENT, "Accept" to "application/json"))

        // a redirect (unsorted parameters) would be answered with 301; without a key OpenSubtitles refuses some
        // addresses (403) and answers others
        assertThat(response.status).`as`("HTTP status without a key").isIn(200, 401, 403)
    }

    @Test
    fun aSearchByHashOnlyGivesHashMatches() {
        LiveContract.assumeRealKey(BoatSettings.OPENSUBTITLES_APIKEY, settings.openSubtitlesApiKey)
        val headers = mapOf("Api-Key" to settings.openSubtitlesApiKey!!, "User-Agent" to OpenSubtitles.USER_AGENT, "Accept" to "application/json")

        val response = httpHelper.getPageResponse(url, headers)

        assertThat(response.status).`as`("HTTP status of the search").isBetween(200, 299)
        val answer = read(response.page, "subtitles")
        assertFields(answer, "subtitles", mapOf("data" to ARRAY, "total_count" to NUMBER))
        answer.path("data").forEach { item ->
            val attributes = item.path("attributes")
            assertFields(attributes, "subtitle attributes", mapOf(
                "language" to STRING, "download_count" to NUMBER, "hearing_impaired" to BOOLEAN, "foreign_parts_only" to BOOLEAN,
                "moviehash_match" to BOOLEAN, "files" to ARRAY, "feature_details" to OBJECT,
            ))
            // moviehash_match=only: OpenSubtitles leaves the others out itself
            assertThat(attributes.path("moviehash_match").asBoolean()).`as`("moviehash_match of $attributes").isTrue()
            assertThat(attributes.path("files").path(0).path("file_id").isNumber).`as`("file_id of $attributes").isTrue()
        }
        assertThat(OpenSubtitles(settings, httpHelper).searchByHash(exampleHash, listOf("en")))
            .isInstanceOf(SubtitleSearch.Found::class.java)
    }

    @Test
    fun aSearchByHashAndIdGivesTheHashMatchesFirstAndTheOtherSubtitlesOfTheEpisode() {
        LiveContract.assumeRealKey(BoatSettings.OPENSUBTITLES_APIKEY, settings.openSubtitlesApiKey)
        val client = OpenSubtitles(settings, httpHelper)
        val hashAnswer = httpHelper.getPageResponse(url, mapOf(
            "Api-Key" to settings.openSubtitlesApiKey!!, "User-Agent" to OpenSubtitles.USER_AGENT, "Accept" to "application/json"))
        assertThat(hashAnswer.status).`as`("HTTP status of the search by hash: ${hashAnswer.page.take(300)}").isBetween(200, 299)
        // an episode the example hash was uploaded for
        val episode = read(hashAnswer.page, "subtitles").path("data")
            .map { it.path("attributes").path("feature_details") }
            .firstOrNull { it.path("feature_type").asString().equals("Episode", ignoreCase = true) }
        assumeTrue(episode != null, "the example hash has no episode on OpenSubtitles anymore: ${hashAnswer.page.take(500)}")
        val query = SubtitleQuery.EpisodeByImdb(episode!!.path("parent_imdb_id").asString(), episode.path("season_number").asInt(), episode.path("episode_number").asInt())

        val combined = client.searchByHashAndId(exampleHash, query, listOf("en")) as SubtitleSearch.Found
        val byId = client.searchById(query, listOf("en")) as SubtitleSearch.Found

        assertThat(combined.matches).`as`("the hash matches").anyMatch { it.hashMatch }
        assertThat(combined.matches.dropWhile { it.hashMatch }).`as`("the hash matches come first").noneMatch { it.hashMatch }
        // every subtitle of the episode is there, the one of the hash as a hash match
        assertThat(combined.matches.map { it.fileId }).containsAll(byId.matches.map { it.fileId })
    }
}
