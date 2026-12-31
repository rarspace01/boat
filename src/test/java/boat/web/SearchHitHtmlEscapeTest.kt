package boat.web

import boat.web.html.html
import boat.search.SearchHit
import boat.hoster.HosterTransfer

import boat.transfer.Transfer
import boat.web.TransferHtml.transferEntry
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

internal class SearchHitHtmlEscapeTest {

    private val evil = "<script>alert(1)</script>--><img src=x onerror=alert(2)>"

    @Test
    fun shouldEscapeTorrentNameInHtml() {
        val html = html { searchHitEntry(SearchHit(evil, magnetUri = "magnet:?xt=urn:btih:" + "a".repeat(40))) }

        assertThat(html).doesNotContain("<script>", "<img")
        assertThat(html).contains("&lt;script&gt;", "--&gt;")
        assertThat(html).contains("<form action=\"./download\" method=\"post\"")
    }

    @Test
    fun shouldDownloadWithAPostFormCarryingTheMagnetAndTheMedia() {
        val magnetUri = "magnet:?xt=urn:btih:" + "a".repeat(40)
        val html = html { searchHitEntry(SearchHit("name", magnetUri = magnetUri), "{tmdb-1\"><b>}", boat.media.MediaType.Movie) }

        val base64 = java.util.Base64.getUrlEncoder().encodeToString(magnetUri.toByteArray())
        assertThat(html).contains("<input type=\"hidden\" name=\"d\" value=\"$base64\">")
        assertThat(html).contains("<input type=\"hidden\" name=\"mid\" value=\"{tmdb-1&quot;&gt;&lt;b&gt;}\">")
        assertThat(html).contains("<input type=\"hidden\" name=\"mt\" value=\"Movie\">")
        assertThat(html).doesNotContain("href=\"./download")
    }

    @Test
    fun shouldSendTheSizeWithTheDownloadIfItIsKnown() {
        val magnetUri = "magnet:?xt=urn:btih:" + "a".repeat(40)

        assertThat(html { searchHitEntry(SearchHit("name", magnetUri = magnetUri, sizeInMB = 2.0)) })
            .contains("<input type=\"hidden\" name=\"size\" value=\"2097152\">")
        assertThat(html { searchHitEntry(SearchHit("name", magnetUri = magnetUri)) }).doesNotContain("name=\"size\"")
    }

    @Test
    fun shouldShowThatTheTorrentIsCachedAndTheHostersUnderMore() {
        val html = html { searchHitEntry(SearchHit("name", cached = listOf("Premiumize", "Alldebrid"))) }

        assertThat(html).contains("<span class=\"chip ok\">⚡ cached</span>", "<div class=\"meta\">Cached at Premiumize, Alldebrid</div>")
        assertThat(html.substringBefore("<details>")).doesNotContain("Premiumize")
    }

    @Test
    fun shouldShowTheSearchEngineUnderMoreOnly() {
        val html = html { searchHitEntry(SearchHit("Engine", name = "name", size = "1 GB")) }

        assertThat(html).contains("<div class=\"meta\">1 GB</div>", "<div class=\"meta\">Found at Engine</div>")
        assertThat(html.substringBefore("<details>")).doesNotContain("Engine")
        assertThat(html { searchHitEntry(SearchHit("name")) }).doesNotContain("⚡")
    }

    @Test
    fun shouldEscapeTheSizeFromTheSearchSites() {
        val html = html { searchHitEntry(SearchHit("name", size = evil)) }

        assertThat(html).doesNotContain("<script>", "<img")
    }

    @Test
    fun shouldEscapeTheTorrentsOfTheHostersOnTheStatusPage() {
        // the progress of Premiumize is the json value as it is
        val torrent = HosterTransfer("name", remoteId = "<b>id</b>", remoteStatusText = "<i>status</i>", remoteProgress = evil)

        assertThat(html { +torrent.toString() }).doesNotContain("<img", "<script>", "<b>id", "<i>status")
    }

    @Test
    fun shouldEscapeTransferFieldsInHtml() {
        val html = html { transferEntry(Transfer(hosterName = evil, feedbackMessage = evil, source = "<s>"), forAdmin = true) }

        assertThat(html).doesNotContain("<script>", "<img", "<s>", "<!--").contains("&lt;script&gt;", "message: ")
    }

    @Test
    fun shouldLogTorrentsAsPlainText() {
        val hit = SearchHit(name = evil, source = "Engine", size = "1 GB", seeder = 5, leecher = 2, magnetUri = "magnet:?xt=urn:btih:" + "a".repeat(40))
        val torrent = HosterTransfer(name = "Some.Title", source = "Premiumize", remoteId = "r-1", remoteStatusText = "running", remoteProgress = "0.5")

        assertThat(hit.toString()).isEqualTo("SearchHit[$evil, Engine, 1 GB, S/L 5/2]")
        assertThat(hit.toString()).doesNotContain("<form", "<!--", "</br>")
        assertThat(torrent.toString()).isEqualTo("HosterTransfer[Some.Title, Premiumize, remote r-1, \"running\" 0.5]")
    }

    @Test
    fun shouldLogTransfersAsPlainText() {
        val text = Transfer(id = "t-1", hosterName = "Some Title", remoteId = "r-1", remoteMediaId = "tmdb-27205", feedbackMessage = "ok").toString()

        assertThat(text).isEqualTo("Transfer[t-1, Some Title, NONE, 0.00%, ☕, remote r-1, tmdb-27205, \"ok\"]")
    }

    @Test
    fun shouldShowTheIdsOfATransferToTheAdminsOnly() {
        val transfer = Transfer(id = "t-1", hosterName = "Some Title", remoteId = "r-1", remoteMediaId = "tmdb-1", mediaType = boat.media.MediaType.Movie,
            updated = java.time.Instant.parse("2026-01-02T03:04:05Z"), feedbackMessage = "running")
        val escaped = html { transferEntry(Transfer(hosterName = "x", remoteMediaId = "<script>"), forAdmin = true) }

        assertThat(html { transferEntry(transfer, forAdmin = true) })
            .contains("<details class=\"meta\" data-debug=\"t-1\"><summary>debug</summary>id t-1 · remote r-1 · media tmdb-1 (Movie) · updated 2026-01-02 03:04 UTC · message: running<form action=\"./admin/transferPriority\"")
        // the id is in the forms of the buttons, not in the text
        assertThat(html { transferEntry(transfer) }.substringBefore("<div class=\"actions\">")).doesNotContain("t-1", "r-1", "tmdb-1", "running", "<!--")
        assertThat(escaped).doesNotContain("<script>")
    }

    @Test
    fun shouldShowWhyATransferFailedEscaped() {
        val page = html { transferEntry(Transfer(hosterName = "x", transferStatus = boat.transfer.TransferStatus.ERROR, feedbackMessage = evil)) }

        assertThat(page).contains("&lt;script&gt;").doesNotContain("<script>", "<img")
    }

    @Test
    fun shouldAskBeforeDownloadingAReleaseOfAnotherYearThanTheSelectedTitle() {
        val magnet = "magnet:?xt=urn:btih:" + "a".repeat(40)
        val other = html { searchHitEntry(SearchHit(name = "Dobi.x.Dobi.1999.S01", magnetUri = magnet), "{tvdb-1}", boat.media.MediaType.Series, 2011) }
        val same = html { searchHitEntry(SearchHit(name = "Dobi.x.Dobi.2011.S01", magnetUri = magnet), "{tvdb-1}", boat.media.MediaType.Series, 2011) }
        val unknown = html { searchHitEntry(SearchHit(name = "Dobi.x.Dobi.1999.S01", magnetUri = magnet), "{tvdb-1}", boat.media.MediaType.Series) }

        assertThat(other).contains("⚠ 1999 is not 2011, probably another title", "onsubmit=\"${WebPages.CONFIRM_OTHER_YEAR_SCRIPT}\"")
        assertThat(same).doesNotContain("⚠", "onsubmit")
        assertThat(unknown).doesNotContain("⚠", "onsubmit")
    }
}
