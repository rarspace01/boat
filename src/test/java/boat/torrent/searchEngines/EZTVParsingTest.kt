package boat.torrent.searchEngines

import boat.utilities.HttpHelper
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

internal class EZTVParsingTest {

    private val hash = "dbf3cfa1d2faf83e136d2364718ffb9713731581"

    private fun hit(name: String, season: Int, episode: Int, imdbId: String = "0123456") =
        """{"title":"$name [eztvx.to]","hash":"$hash","magnet_url":"magnet:?xt=urn:btih:$hash","imdb_id":"$imdbId",
            "season":"$season","episode":"$episode","size_bytes":"1610612736","seeds":7,"peers":2}"""

    private val httpHelper: HttpHelper = mockk()

    private fun answer(vararg hits: String) {
        every { httpHelper.getPage(any()) } returns """{"torrents":[${hits.joinToString(",")}]}"""
    }

    @Test
    fun shouldReadTheTorrentsOfTheImdbId() {
        answer(hit("The Osugol S02E05", 2, 5), hit("Another One S01E01", 1, 1, "999"))

        val torrents = EZTV(httpHelper).searchTorrents("The Osugol", "tt0123456")

        assertThat(torrents.map { it.name }).containsExactly("The Osugol S02E05")
        assertThat(torrents.single().torrentId).isEqualTo(hash)
        assertThat(torrents.single().sizeInMB).isEqualTo(1536.0)
        assertThat(torrents.single().seeder).isEqualTo(7)
        verify(exactly = 1) { httpHelper.getPage("https://eztvx.to/api/get-torrents?imdb_id=0123456&limit=100&page=1") }
    }

    @Test
    fun shouldKeepTheWantedSeasonAndEpisode() {
        answer(hit("The Osugol S01E05", 1, 5), hit("The Osugol S02E05", 2, 5), hit("The Osugol S02E06", 2, 6))
        val engine = EZTV(httpHelper)

        assertThat(engine.searchTorrents("The Osugol S02", "tt0123456")).hasSize(2)
        assertThat(engine.searchTorrents("The Osugol S02E06", "tt0123456").map { it.name }).containsExactly("The Osugol S02E06")
    }

    @Test
    fun shouldNotSearchWithoutImdbId() {
        assertThat(EZTV(httpHelper).searchTorrents("The Osugol")).isEmpty()
        assertThat(EZTV(httpHelper).searchTorrents("The Osugol", null)).isEmpty()
        verify(exactly = 0) { httpHelper.getPage(any()) }
    }
}
