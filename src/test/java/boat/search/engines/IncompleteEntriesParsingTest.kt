package boat.search.engines

import boat.core.HttpHelper
import io.mockk.every
import io.mockk.mockk
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

/** What the engines make of entries which lack something: skipped if they can't be downloaded, else without numbers. */
internal class IncompleteEntriesParsingTest {

    private val hash = "dbf3cfa1d2faf83e136d2364718ffb9713731581"

    private fun answering(page: String): HttpHelper = mockk {
        every { getPage(any()) } returns page
        every { getPage(any(), null, any()) } returns page
    }

    @Test
    fun fileMoodSkipsRowsWithoutLinkOrHashAndReadsNoNumbersWhichArentThere() {
        val page = """<table><tbody>
            <tr><td><span class="btn-success">no link</span></td></tr>
            <tr><td><a class="btn-success" title="No hash" href="/download-xyz.html">get</a></td></tr>
            <tr><td><a class="btn-success" title="Only the link" href="/download-$hash.html">get</a></td></tr>
            <tr><td><a class="btn-success" title="Odd numbers" href="/download-${hash.uppercase()}.html">get</a></td>
                <td class="dn-size">1.5 GB</td><td class="dn-status">many</td></tr></tbody></table>"""

        val torrents = FileMood(answering(page)).searchTorrents("osugol")

        assertThat(torrents.map { it.name }).containsExactly("Only the link", "Odd numbers")
        assertThat(torrents.map { it.torrentId }).containsOnly(hash)
        assertThat(torrents.map { it.size }).containsExactly("", "1.5 GB")
        assertThat(torrents.map { it.seeder to it.leecher }).containsOnly(0 to 0)
    }

    @Test
    fun nekoBTSkipsItemsWithoutTitleOrMagnetAndReadsNoNumbersWhichArentThere() {
        val page = """<?xml version="1.0"?><rss xmlns:torznab="t"><channel>
            <item><enclosure url="magnet:?xt=urn:btih:$hash"/></item>
            <item><title>No enclosure</title></item>
            <item><title>Torrent file</title><enclosure url="https://nekobt.example/file.torrent"/></item>
            <item><title>Only the magnet</title><enclosure url="magnet:?xt=urn:btih:$hash"/></item>
            <item><title>Odd numbers</title><size>big</size><enclosure url="magnet:?xt=urn:btih:$hash"/>
                <torznab:attr name="seeders" value="many"/><torznab:attr name="leechers" value=""/></item>
            </channel></rss>"""

        val torrents = NekoBT(answering(page)).searchTorrents("osugol")

        assertThat(torrents.map { it.name }).containsExactly("Only the magnet", "Odd numbers")
        assertThat(torrents.map { Triple(it.sizeInMB, it.seeder, it.leecher) }).containsOnly(Triple(0.0, 0, 0))
    }

    @Test
    fun eztvReadsEntriesWithoutOptionalFields() {
        val page = """{"torrents":[{"title":"The Osugol S01E01 EZTV","hash":"$hash","imdb_id":"0123456","season":"1","episode":"1",
            "magnet_url":null,"size_bytes":null,"seeds":"many"},
            {"title":"The Osugol S01E02","hash":"$hash","imdb_id":"0123456","season":null,"episode":"2","size_bytes":"1024","seeds":3,"peers":1}]}"""

        val torrents = EZTV(answering(page)).searchTorrents("The Osugol", "tt0123456")

        assertThat(torrents.map { it.name }).containsExactly("The Osugol S01E01", "The Osugol S01E02")
        assertThat(torrents.first().magnetUri).startsWith("magnet:?xt=urn:btih:$hash")
        assertThat(torrents.map { Triple(it.sizeInMB, it.seeder, it.leecher) })
            .containsExactly(Triple(0.0, 0, 0), Triple(1024 / 1024.0 / 1024.0, 3, 1))
        // a season which isn't listed doesn't match the wanted one
        assertThat(EZTV(answering(page)).searchTorrents("The Osugol S01", "tt0123456").map { it.name }).containsExactly("The Osugol S01E01")
        assertThat(EZTV(answering(page)).searchTorrents("The Osugol S01E02", "tt0123456")).isEmpty()
    }

    @Test
    fun eztvNeedsAnImdbIdAndAnAnswer() {
        val eztv = EZTV(answering(""" {"torrents":[]} """))
        listOf(null, "", "tt", "tt000", "nm0123456", "ttabc").forEach { assertThat(eztv.searchTorrents("The Osugol", it)).describedAs("$it").isEmpty() }
        assertThat(eztv.searchTorrents("The Osugol")).isEmpty()
        assertThat(eztv.isAvailable()).isFalse()
        assertThat(EZTV(answering("")).isAvailable()).isFalse()
        assertThat(EZTV(answering("""{"status":"error"}""")).isAvailable()).isFalse()
        assertThat(EZTV(answering("""{"torrents":[{"title":"x"}]}""")).isAvailable()).isTrue()
    }

    @Test
    fun torrentsCsvReadsTorrentsWithoutPeersAndNeedsThreeCharacters() {
        val page = """{"torrents":[{"name":"The Osugol","infohash":"$hash","size_bytes":1024,"created_unix":0,"seeders":null},
            {"name":"The Osugol 2","infohash":"${"1".repeat(40)}","size_bytes":1024,"created_unix":0,"seeders":4,"leechers":null}]}"""

        val torrents = TorrentsCSV(answering(page)).searchTorrents("osugol")

        assertThat(torrents.map { it.seeder to it.leecher }).containsExactly(0 to 0, 4 to 0)
        assertThat(TorrentsCSV(answering(page)).searchTorrents(" ab ")).isEmpty()
        assertThat(TorrentsCSV(answering("""{"other":[]}""")).searchTorrents("osugol")).isEmpty()
        assertThat(TorrentsCSV(answering("[]")).searchTorrents("osugol")).isEmpty()
    }
}
