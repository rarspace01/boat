package boat.torrent.searchEngines

import boat.torrent.SearchHit
import boat.utilities.HttpHelper
import io.mockk.every
import io.mockk.mockk
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

internal class AddedEnginesParsingTest {

    private val hash = "dbf3cfa1d2faf83e136d2364718ffb9713731581"

    private fun answering(page: String): HttpHelper {
        val httpHelper: HttpHelper = mockk()
        every { httpHelper.getPage(any()) } returns page
        every { httpHelper.getPage(any(), null, any()) } returns page
        return httpHelper
    }

    private fun assertTorrent(torrents: List<SearchHit>, seeders: Int) {
        assertThat(torrents).hasSize(1)
        assertThat(torrents.single().name).isEqualTo("The Osugol")
        assertThat(torrents.single().torrentId).isEqualTo(hash)
        assertThat(torrents.single().sizeInMB).isEqualTo(1536.0)
        assertThat(torrents.single().seeder).isEqualTo(seeders)
    }

    @Test
    fun fileMood() {
        val page = """<table><tbody><tr><td><a class="btn-success" title="The Osugol" href="/download-$hash.html">get</a></td>
            <td class="dn-size">1.5 GB</td><td class="dn-status">7/2</td></tr></tbody></table>"""
        assertTorrent(FileMood(answering(page)).searchTorrents("osugol"), 7)
    }

    private fun feed(item: String) = """<?xml version="1.0"?><rss xmlns:torznab="t"><channel><item>
        <title>The Osugol</title>$item<torznab:attr name="seeders" value="7"/></item></channel></rss>"""

    @Test
    fun nekoBT() {
        val page = feed("""<size>1610612736</size><enclosure url="magnet:?xt=urn:btih:$hash"/>""")
        assertTorrent(NekoBT(answering(page)).searchTorrents("osugol"), 7)
    }
}
