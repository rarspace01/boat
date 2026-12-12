package boat.web

import boat.html.html
import boat.torrent.Torrent

import boat.model.Transfer
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

internal class TorrentHtmlEscapeTest {

    private val evil = "<script>alert(1)</script>--><img src=x onerror=alert(2)>"

    @Test
    fun shouldEscapeTorrentNameInHtml() {
        val html = html { torrentEntry(Torrent(evil).apply { magnetUri = "magnet:?xt=urn:btih:" + "a".repeat(40) }) }

        assertThat(html).doesNotContain("<script>", "<img")
        assertThat(html).contains("&lt;script&gt;", "--&gt;")
        assertThat(html).contains("<form action=\"./download\" method=\"post\"")
    }

    @Test
    fun shouldDownloadWithAPostFormCarryingTheMagnetAndTheMedia() {
        val magnetUri = "magnet:?xt=urn:btih:" + "a".repeat(40)
        val html = html { torrentEntry(Torrent("name").apply { this.magnetUri = magnetUri }, "{tmdb-1\"><b>}", boat.info.MediaType.Movie) }

        val base64 = java.util.Base64.getUrlEncoder().encodeToString(magnetUri.toByteArray())
        assertThat(html).contains("<input type=\"hidden\" name=\"d\" value=\"$base64\">")
        assertThat(html).contains("<input type=\"hidden\" name=\"mid\" value=\"{tmdb-1&quot;&gt;&lt;b&gt;}\">")
        assertThat(html).contains("<input type=\"hidden\" name=\"mt\" value=\"Movie\">")
        assertThat(html).doesNotContain("href=\"./download")
    }

    @Test
    fun shouldEscapeTheSizeFromTheSearchSites() {
        val html = html { torrentEntry(Torrent("name").apply { size = evil }) }

        assertThat(html).doesNotContain("<script>", "<img")
    }

    @Test
    fun shouldEscapeRemoteTorrentFields() {
        val torrent = Torrent("name").apply {
            remoteId = "<b>id</b>"
            remoteStatusText = "<i>status</i>"
            remoteProgress = "1"
        }

        assertThat(html { torrentEntry(torrent) }).doesNotContain("<b>id", "<i>status")
    }

    @Test
    fun shouldEscapeTheProgressOfTheHoster() {
        // the progress of Premiumize is the json value as it is, the info page shows it inside an html comment
        val torrent = Torrent("name").apply {
            remoteId = "1"
            remoteStatusText = "running"
            remoteProgress = evil
        }

        assertThat(html { torrentEntry(torrent) }).doesNotContain("-->", "<img", "<script>")
    }

    @Test
    fun shouldEscapeTransferFieldsInHtml() {
        val html = html { transferEntry(Transfer(hosterName = evil, feedbackMessage = evil, source = "<s>")) }

        assertThat(html).doesNotContain("<script>", "<img", "<s>", "--><img")
        assertThat(html.substringAfter("-->").substringBefore("<!--")).contains("&lt;script&gt;")
    }

    @Test
    fun shouldLogTorrentsAsPlainText() {
        val torrent = Torrent(name = evil, source = "Engine", size = "1 GB", seeder = 5, leecher = 2).apply {
            magnetUri = "magnet:?xt=urn:btih:" + "a".repeat(40)
        }

        assertThat(torrent.toString()).isEqualTo("Torrent[$evil, Engine, 1 GB, S/L 5/2]")
        assertThat(torrent.toString()).doesNotContain("<form", "<!--", "</br>")
    }

    @Test
    fun shouldLogTransfersAsPlainText() {
        val text = Transfer(id = "t-1", hosterName = "Some Title", remoteId = "r-1", remoteMediaId = "tmdb-27205", feedbackMessage = "ok").toString()

        assertThat(text).isEqualTo("Transfer[t-1, Some Title, NONE, 0.00%, ☕, remote r-1, tmdb-27205, \"ok\"]")
    }

    @Test
    fun shouldShowRemoteMediaIdVisiblyOnTransfer() {
        val withId = html { transferEntry(Transfer(hosterName = "Some Title", remoteMediaId = "tmdb-27205")) }
        val escaped = html { transferEntry(Transfer(hosterName = "x", remoteMediaId = "<script>")) }

        assertThat(withId.replace(Regex("<!--.*?-->"), "")).contains("(tmdb-27205)")
        assertThat(escaped).doesNotContain("<script>")
        assertThat(html { transferEntry(Transfer(hosterName = "x")) }.replace(Regex("<!--.*?-->"), "")).doesNotContain("<small>")
    }

    @Test
    fun shouldAskBeforeDownloadingAReleaseOfAnotherYearThanTheSelectedTitle() {
        val magnet = "magnet:?xt=urn:btih:" + "a".repeat(40)
        val other = html { torrentEntry(Torrent(name = "Dobi.x.Dobi.1999.S01").apply { magnetUri = magnet }, "{tvdb-1}", boat.info.MediaType.Series, 2011) }
        val same = html { torrentEntry(Torrent(name = "Dobi.x.Dobi.2011.S01").apply { magnetUri = magnet }, "{tvdb-1}", boat.info.MediaType.Series, 2011) }
        val unknown = html { torrentEntry(Torrent(name = "Dobi.x.Dobi.1999.S01").apply { magnetUri = magnet }, "{tvdb-1}", boat.info.MediaType.Series) }

        assertThat(other).contains("⚠ 1999 is not 2011", "onsubmit=\"${WebPages.CONFIRM_OTHER_YEAR_SCRIPT}\"")
        assertThat(same).doesNotContain("⚠", "onsubmit")
        assertThat(unknown).doesNotContain("⚠", "onsubmit")
    }
}
