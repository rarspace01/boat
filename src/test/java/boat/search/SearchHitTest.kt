package boat.search

import boat.web.html.html
import boat.web.searchHitEntry
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

internal class SearchHitTest {
    private val magnet = "magnet:?xt=urn:btih:10e93389d579ba4538c68b8d297268a81620fae2&dn=Nametest&tr=udp%3A%2F%2Ftracker.org%3A6969"

    @Test
    fun shouldAddRemoteMediaIdAndMediaTypeToDownloadForm() {
        val hit = SearchHit("Test", magnetUri = magnet)

        assertThat(html { searchHitEntry(hit, "{tmdb-1396}", boat.media.MediaType.Series) })
            .contains("<input type=\"hidden\" name=\"mid\" value=\"{tmdb-1396}\"><input type=\"hidden\" name=\"mt\" value=\"Series\">")
        assertThat(html { searchHitEntry(hit) }).doesNotContain("name=\"mt\"")
    }

    @Test
    fun shouldHaveNoDownloadFormWithoutAUri() {
        assertThat(html { searchHitEntry(SearchHit("Test", name = "Some.Movie")) }).contains("Some.Movie").doesNotContain("<form")
    }

    @Test
    fun shouldGetTheTorrentIdFromTheInfoHash() {
        assertThat(SearchHit("Test", magnetUri = magnet).torrentId).isEqualTo("10e93389d579ba4538c68b8d297268a81620fae2")
    }

    @Test
    fun shouldUseTheUriAsTorrentIdWithoutInfoHash() {
        val hit = SearchHit.of("https://example.com/movie.mkv")
        assertThat(hit.torrentId).isEqualTo("https://example.com/movie.mkv")
        assertThat(hit.infoHash).isNull()
    }

    @Test
    fun shouldNeverHaveAnEmptyTorrentId() {
        // an empty id is contained in every uri and would match any transfer
        assertThat(SearchHit("Test").torrentId).isNotEmpty()
    }

    @Test
    fun shouldBeTheSameHitWhicheverEngineFoundIt() {
        val hit1 = SearchHit("S1", name = "one", magnetUri = "magnet:?xt=urn:btih:ABC")
        val hit2 = SearchHit("S2", name = "two", magnetUri = "magnet:?xt=urn:btih:abc")
        assertThat(hit1).isEqualTo(hit2).hasSameHashCodeAs(hit2)
    }

    @Test
    fun shouldHaveItsSizeInBytes() {
        assertThat(SearchHit(sizeInMB = 2.0).sizeInBytes).isEqualTo(2L * 1024 * 1024)
    }

    @Test
    fun shouldWarnOfAnIncompleteSeasonPack() {
        val pack = SearchHit("Kn", name = "Dobi Fana S04 720p", magnetUri = "magnet:?xt=urn:btih:" + "c".repeat(40))

        assertThat(html { searchHitEntry(pack, missingEpisodes = listOf(6, 7, 8, 9)) })
            .contains("<div class=\"warn\">⚠ Incomplete season, its files miss E06-E09</div>")
        assertThat(html { searchHitEntry(pack) }).doesNotContain("Incomplete")
    }
}
