package boat.torrent.searchEngines

import boat.utilities.HttpHelper
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

internal class KatParsingTest {

    private val hash = "dbf3cfa1d2faf83e136d2364718ffb9713731581"

    @Test
    fun shouldReadTheTorrentsOfTheResultRows() {
        val page = """<html><body><table class="data"><tbody>
            <tr><th>name</th><th>size</th><th>uploader</th><th>age</th><th>seed</th><th>leech</th></tr>
            <tr class="even"><td><a href="magnet:?xt=urn:btih:$hash&dn=x"></a><a class="cellMainLink" href="/x.html">The Osugol S09E08</a></td>
            <td>1.5 GB</td><td>someone</td><td>1 year</td><td>1,234</td><td>2</td></tr>
            </tbody></table></body></html>"""
        val httpHelper: HttpHelper = mockk()
        every { httpHelper.getPage(any()) } returns page

        val torrents = Kat(httpHelper).searchTorrents("the osugol")

        assertThat(torrents).hasSize(1)
        val torrent = torrents.single()
        assertThat(torrent.name).isEqualTo("The Osugol S09E08")
        assertThat(torrent.torrentId).isEqualTo(hash)
        assertThat(torrent.sizeInMB).isEqualTo(1536.0)
        assertThat(torrent.seeder).isEqualTo(1234)
        assertThat(torrent.leecher).isEqualTo(2)
        verify(exactly = 1) { httpHelper.getPage("https://kickass.torrentbay.st/search/?q=the+osugol") }
    }
}
