package boat.hoster

import boat.core.HttpHelper
import boat.releases.MediathekLinks
import boat.search.SearchHit
import boat.transfer.Transfer
import boat.transfer.TransferStatus
import io.mockk.every
import io.mockk.mockk
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

internal class MediathekTest {

    private val uri = "https://nrodlzdf-a.akamaihd.net/a_p37v17.mp4"
    private val torrentHoster: MultifileHoster = mockk(relaxed = true) {
        every { getName() } returns "First"
        every { getRemainingTrafficInMB() } returns 500.0
    }

    @Test
    fun shouldOnlyTakeFilesOfTheBroadcasters() {
        listOf(uri, "https://pd-videos.daserste.de/a/1920x1080.mp4", "https://sportschau-progressive.ard-mcdn.de/a.mp4", "https://cdn-storage.br.de/a.mp4?x=1")
            .forEach { assertThat(MediathekLinks.isVideoFile(it)).describedAs(it).isTrue() }
        listOf(
            "http://nrodlzdf-a.akamaihd.net/a.mp4", "https://evil.example/a.mp4", "https://zdf.de.evil.example/a.mp4", "https://evilzdf.de/a.mp4",
            "https://nrodlzdf-a.akamaihd.net@evil.example/a.mp4", "https://nrodlzdf-a.akamaihd.net/a.m3u8", "https://zdf.de:8080/a.mp4",
            "https://zdf.de/a?x=.mp4", "magnet:?xt=urn:btih:abc", "",
        ).forEach { assertThat(MediathekLinks.isVideoFile(it)).describedAs(it).isFalse() }
    }

    @Test
    fun shouldGetTheLinksAndNoTorrentsAndNotCountForTheTraffic() {
        val mediathek = Mediathek(mockk()) { emptyList() }
        val gateway = HosterGateway(listOf(mediathek, torrentHoster))

        assertThat(gateway.selectHoster(SearchHit("M", name = "a", magnetUri = uri), emptyList())).isSameAs(mediathek)
        assertThat(gateway.selectHoster(SearchHit("E", name = "a", magnetUri = "magnet:?xt=urn:btih:abc", seeder = 5), emptyList())).isSameAs(torrentHoster)
        assertThat(gateway.getRemainingTrafficInMB()).isEqualTo(500.0)
        assertThat(mediathek.addToDownloadQueue("https://evil.example/a.mp4").message).contains("error")
    }

    @Test
    fun shouldHaveTheVideoAndItsSubtitles() {
        val http: HttpHelper = mockk()
        val transfer = Transfer(hosterName = "Kolu.S01E02.German.WEB", source = Mediathek.NAME, uri = uri, transferStatus = TransferStatus.ADDED_TO_MULTIHOSTER,
            subtitleUri = "https://utstreaming.zdf.de/a.xml")
        val mediathek = Mediathek(http) { listOf(transfer) }
        val listed = mediathek.getTransfers().single()
        assertThat(listed.remoteTransferStatus).isEqualTo(TransferStatus.READY_TO_BE_DOWNLOADED)

        every { http.getPage(any(), any<Int>()) } returns """<tt xmlns="http://www.w3.org/ns/ttml"><body><p begin="00:00:01.000" end="00:00:02.000">Ja</p></body></tt>"""
        val files = mediathek.getFiles(listed)
        assertThat(files.map { it.name }).containsExactly("Kolu.S01E02.German.WEB.mp4", "Kolu.S01E02.German.WEB.de.srt")
        assertThat(files[1].content).isEqualTo("1\n00:00:01,000 --> 00:00:02,000\nJa\n")

        every { http.getPage(any(), any<Int>()) } returns ""
        assertThat(mediathek.getFiles(listed)).hasSize(1)
    }

    @Test
    fun shouldKeepTheColoursOfTheSpeakers() {
        val xml = """<tt:tt xmlns:tt="http://www.w3.org/ns/ttml" xmlns:tts="http://www.w3.org/ns/ttml#styling"><tt:head><tt:styling>
              <tt:style xml:id="center" tts:textAlign="center" /><tt:style xml:id="white" tts:color="#ffffff" />
              <tt:style xml:id="yellow" tts:color="#FFFF00" /><tt:style xml:id="cyan" tts:color="#00ffffff" />
            </tt:styling></tt:head><tt:body>
              <tt:p style="center" begin="1s" end="2s">
                <tt:span style="yellow">Ja,</tt:span>
                <tt:br />
                <tt:span style="yellow">gut.</tt:span>
                <tt:br />
                <tt:span style="cyan">Nein!</tt:span>
                <tt:span style="white">Doch.</tt:span>
              </tt:p>
              <tt:p style="yellow" begin="3s" end="4s">Oh <tt:span style="center">je</tt:span></tt:p>
            </tt:body></tt:tt>"""

        assertThat(EbuTtSubtitles.toSrt(xml)).isEqualTo(
            "1\n00:00:01,000 --> 00:00:02,000\n<font color=\"#FFFF00\">Ja,\ngut.</font>\n<font color=\"#00FFFF\">Nein!</font> Doch.\n\n" +
                "2\n00:00:03,000 --> 00:00:04,000\n<font color=\"#FFFF00\">Oh je</font>\n"
        )
    }

    @Test
    fun shouldConvertTheSubtitles() {
        val xml = """<?xml version="1.0" encoding="UTF-8"?>
            <tt:tt xmlns:tt="http://www.w3.org/ns/ttml"><tt:body><tt:div>
              <tt:p begin="00:00:00.000" end="00:00:01.000" />
              <tt:p begin="01:02:03.5" end="01:02:04.120">
                <tt:span>Schöne &amp; gute</tt:span>
                <tt:br />
                <tt:span>Anna,</tt:span>
                <tt:span>Bert</tt:span>
              </tt:p>
              <tt:p begin="00:00:05.000" end="00:00:04.000"><tt:span>ends before it starts</tt:span></tt:p>
            </tt:div></tt:body></tt:tt>"""

        assertThat(EbuTtSubtitles.toSrt(xml)).isEqualTo("1\n01:02:03,500 --> 01:02:04,120\nSchöne & gute\nAnna, Bert\n")
        assertThat(EbuTtSubtitles.toSrt("<html><p>no")).isNull()
        assertThat(EbuTtSubtitles.toSrt("""<!DOCTYPE a [<!ENTITY x SYSTEM "file:///etc/hostname">]><tt><p begin="1s" end="2s">&x;</p></tt>""")).isNull()
    }
}
