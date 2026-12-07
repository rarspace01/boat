package boat.torrent.searchEngines

import boat.utilities.HttpHelper
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

internal class NyaaSiParsingTest {

    private val hash = "dbf3cfa1d2faf83e136d2364718ffb9713731581"

    @Test
    fun shouldReadOnlyTheFirstPage() {
        val page = """<table class="torrent-list"><tbody><tr class="success">
            <td><a href="/?c=1_2">c</a></td><td><a href="/view/1">The Osugol</a></td>
            <td><a href="magnet:?xt=urn:btih:$hash">m</a></td><td>1.5 GiB</td><td>2026-01-01</td>
            <td>7</td><td>2</td><td>9</td></tr></tbody></table>"""
        val httpHelper: HttpHelper = mockk()
        every { httpHelper.getPage(any()) } returns page

        val torrents = NyaaSi(httpHelper).searchTorrents("the osugol")

        assertThat(torrents.single().name).isEqualTo("The Osugol")
        assertThat(torrents.single().torrentId).isEqualTo(hash)
        assertThat(torrents.single().seeder).isEqualTo(7)
        verify(exactly = 1) { httpHelper.getPage(any()) }
    }
}
