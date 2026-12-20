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
import org.junit.jupiter.api.Test

/**
 * The real answers of OpenSubtitles to the search of [OpenSubtitles]. Without a key it checks that the search url is
 * taken as it is written (not redirected) and refused; with `OPENSUBTITLES_APIKEY` that a search by hash is read and
 * only gives hash matches. Only searches: nothing is downloaded, the download limit of the account isn't touched.
 */
@Tag("live")
internal class OpenSubtitlesLiveContractTest {

    private val settings = BoatSettings()
    private val httpHelper = HttpHelper(settings)

    /** The hash of the example video of the OpenSubtitles documentation. */
    private val exampleHash = "8e245d9679d31e12"

    private val url = OpenSubtitles.searchUrl(exampleHash, listOf("en"))

    @Test
    fun theSearchUrlIsTakenAsWrittenAndRefusedWithoutAKey() {
        val response = httpHelper.getPageResponse(url, mapOf("User-Agent" to OpenSubtitles.USER_AGENT, "Accept" to "application/json"))

        // a redirect (unsorted parameters) would be answered with 301, not refused
        assertThat(response.status).`as`("HTTP status without a key").isIn(401, 403)
        assertThat(OpenSubtitles({ "not a key" }, httpHelper::getPageResponse).searchByHash(exampleHash, listOf("en")))
            .isInstanceOf(SubtitleSearch.Refused::class.java)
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
        assertThat(OpenSubtitles({ settings.openSubtitlesApiKey }, httpHelper::getPageResponse).searchByHash(exampleHash, listOf("en")))
            .isInstanceOf(SubtitleSearch.Found::class.java)
    }
}
