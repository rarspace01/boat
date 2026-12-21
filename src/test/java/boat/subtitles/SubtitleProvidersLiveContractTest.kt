package boat.subtitles

import boat.core.BoatSettings
import boat.core.HttpHelper
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test

/**
 * The real answers of the subtitle providers without an api key. BSPlayer: it hands out a session and answers a
 * search by hash (the example video of the OpenSubtitles documentation has no subtitles there, so it only checks that
 * the answer is read). Subvault: a long running series of TheTVDB has English subtitles, and one of them can be
 * fetched. Nothing of the library is touched.
 */
@Tag("live")
internal class SubtitleProvidersLiveContractTest {

    private val httpHelper = HttpHelper(BoatSettings())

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
}
