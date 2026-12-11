package boat.torrent.searchEngines

import boat.utilities.HttpHelper
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

internal class PirateBayParsingTest {

    private val httpHelper: HttpHelper = mockk()

    private fun hit(name: String, hash: String, status: String, size: Long = 1_610_612_736) =
        """{"name":"$name","info_hash":"$hash","seeders":"12","leechers":"4","status":"$status","size":"$size"}"""

    private fun answer(page: String) {
        every { httpHelper.getPageWithCookies(any(), any(), any()) } returns page
    }

    @Test
    fun shouldReadTheTorrents() {
        answer("[${hit("The Osugol S01E01", "AAAA", "vip")},${hit("The Osugol S01E02", "BBBB", "member", 512)}]")

        val torrents = PirateBay(httpHelper).searchTorrents("The Osugol")

        assertThat(torrents).hasSize(2)
        val first = torrents[0]
        assertThat(first.name).isEqualTo("The Osugol S01E01")
        assertThat(first.magnetUri).startsWith("magnet:?xt=urn:btih:AAAA&dn=")
        assertThat(first.seeder).isEqualTo(12)
        assertThat(first.leecher).isEqualTo(4)
        assertThat(first.isVerified).isTrue
        assertThat(first.sizeInMB).isEqualTo(1536.0)
        assertThat(first.size).isEqualTo("1.50 GiB")
        assertThat(first.source).isEqualTo("P")
        assertThat(torrents[1].isVerified).isFalse
        assertThat(torrents[1].size).isEqualTo("512 B")
    }

    @Test
    fun shouldAskForTheEncodedSearchWithTheListCookie() {
        answer("[]")

        PirateBay(httpHelper).searchTorrents("The Osugol")

        verify { httpHelper.getPageWithCookies("https://apibay.org/q.php?q=The+Osugol&cat=", "lw=s", HttpHelper.SHORT_TIMEOUT) }
    }

    @Test
    fun shouldFindNothingOnUnreadablePages() {
        val engine = PirateBay(httpHelper)

        for (page in listOf("{}", "not json {", "[1]")) {
            answer(page)
            assertThat(engine.searchTorrents("Osugol")).describedAs(page).isEmpty()
        }
    }
}
