package boat.subtitles

import boat.core.BoatSettings
import boat.core.HttpHelper
import boat.hoster.LiveContract
import com.google.gson.JsonParser
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test

/**
 * The real answers of the subtitle providers besides OpenSubtitles. BSPlayer: it hands out a session and answers a
 * search by hash (the example video of the OpenSubtitles documentation has no subtitles there, so it only checks that
 * the answer is read). Subtis: the latest title it has is found by the size of its file, and fetched. Subvault: a long
 * running series of TheTVDB has English subtitles, and one of them can be fetched. SubDL, with `SUBDL_APIKEY`: a movie
 * of TMDB has English subtitles (only searched, a download counts against the daily limit). Nothing of the library is
 * touched.
 */
@Tag("live")
internal class SubtitleProvidersLiveContractTest {

    private val settings = BoatSettings()
    private val httpHelper = HttpHelper(settings)

    @Test
    fun bsPlayerAnswersASearchByHash() {
        val search = BsPlayerSubtitles(httpHelper).searchByHash("8e245d9679d31e12", 12_909_756, listOf("en", "de"))

        assertThat(search).`as`("the search of BSPlayer").isInstanceOf(SubtitleSearch.Found::class.java)
    }

    @Test
    fun subvaultHasTheSubtitlesOfAnEpisodeByTheTvdbIdOfItsSeries() {
        val subvault = SubvaultSubtitles(httpHelper)

        val search = subvault.searchById(SubtitleQuery.EpisodeByTvdb(81189, 1, 1, null), listOf("en"))

        assertThat(search).`as`("the search of Subvault").isInstanceOf(SubtitleSearch.Found::class.java)
        val matches = (search as SubtitleSearch.Found).matches
        assertThat(matches).`as`("English subtitles of the episode").isNotEmpty().allMatch { it.language == "en" && it.downloadable && !it.hashMatch }
        assertThat(matches.mapNotNull { it.release }).`as`("the releases they were made for").isNotEmpty()
        val file = subvault.fetch(matches.first().url!!)
        assertThat(file).`as`("the subtitle file").isInstanceOf(Fetched.File::class.java)
        assertThat(String((file as Fetched.File).bytes)).`as`("an srt").contains("-->")
    }

    @Test
    fun subtisFindsItsLatestTitleByTheSizeOfTheFile() {
        val recent = JsonParser.parseString(httpHelper.getPageResponse("${SubtisSubtitles.API_URL}/titles/recent/1", emptyMap()).page)
            .asJsonObject["results"].asJsonArray.first().asJsonObject["slug"].asString
        val subtitles = JsonParser.parseString(httpHelper.getPageResponse("${SubtisSubtitles.API_URL}/subtitles/movie/$recent", emptyMap()).page)
        val bytes = subtitles.asJsonObject["results"].asJsonArray.first().asJsonObject["subtitle"].asJsonObject["bytes"].asLong
        val subtis = SubtisSubtitles(httpHelper)

        val search = subtis.searchByHash("0000000000000001", bytes, listOf("es"))

        assertThat(search).`as`("the search of Subtis").isInstanceOf(SubtitleSearch.Found::class.java)
        val match = (search as SubtitleSearch.Found).matches.single()
        assertThat(match.hashMatch).`as`("found by the size, not the hash").isFalse()
        val file = subtis.fetch(match.url!!)
        assertThat(file).`as`("the subtitle file, behind the redirect of its link").isInstanceOf(Fetched.File::class.java)
        assertThat(String((file as Fetched.File).bytes)).`as`("an srt").contains("-->")
    }

    @Test
    fun subDlHasTheSubtitlesOfAMovieByItsTmdbId() {
        LiveContract.assumeRealKey(BoatSettings.SUBDL_APIKEY, settings.subDlApiKey)

        // a well-known movie, SubDL has many subtitles of it
        val search = SubDlSubtitles(settings.subDlApiKey!!, httpHelper).searchById(SubtitleQuery.Movie(603), listOf("en"))

        assertThat(search).`as`("the search of SubDL").isInstanceOf(SubtitleSearch.Found::class.java)
        assertThat((search as SubtitleSearch.Found).matches).`as`("English subtitles of the movie").isNotEmpty()
            .allMatch { it.language == "en" && it.url!!.startsWith("https://dl.subdl.com/") }
    }
}

