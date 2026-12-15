package boat.download

import boat.hoster.HosterTransfer
import boat.transfer.Transfer
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

/** Which torrent at a hoster a transfer of boat is: by its uri, by its name, or by nearly its name. */
internal class TransferMatchingTest {

    private val magnet = "magnet:?xt=urn:btih:dbf3cfa1d2faf83e136d2364718ffb9713731581"

    private fun transfer(hosterName: String, uri: String = "") = Transfer(hosterName = hosterName, source = "Premiumize", uri = uri)

    private fun atHoster(name: String, magnetUri: String = "", source: String = "Premiumize") = HosterTransfer(source = source, name = name, magnetUri = magnetUri)

    @Test
    fun shouldMatchByTheUriOnlyIfTheTransferHasOne() {
        assertThat(TransferMatching.transferMatchedTorrentBySource(transfer("x", magnet), atHoster("y", magnet))).isTrue()
        assertThat(TransferMatching.transferMatchedTorrentBySource(transfer("x", magnet), atHoster("y", "$magnet&dn=other"))).isFalse()
        assertThat(TransferMatching.transferMatchedTorrentBySource(transfer("x"), atHoster("y"))).isFalse()
    }

    @Test
    fun shouldMatchOnlyAtItsOwnHoster() {
        assertThat(TransferMatching.isAtTheHosterOf(transfer("x"), atHoster("x"))).isTrue()
        assertThat(TransferMatching.isAtTheHosterOf(transfer("x"), atHoster("x", source = "Alldebrid"))).isFalse()
    }

    @Test
    fun shouldNotMatchByTheNameATorrentWithAnotherHash() {
        val other = "magnet:?xt=urn:btih:0123456789abcdef0123456789abcdef01234567"
        // another release of the same title the user added at the hoster
        assertThat(TransferMatching.transferMatchedTorrentByName(transfer("Dobi.2011.1080p.WEB", magnet), atHoster("Dobi 2011 1080p WEB", other))).isFalse()
        assertThat(TransferMatching.transferMatchedTorrentByName(transfer("Dobi.2011.1080p.WEB", magnet), atHoster("Dobi 2011 1080p WEB", other), maxDiff = 2)).isFalse()
        // without a hash on one side the name is all there is
        assertThat(TransferMatching.transferMatchedTorrentByName(transfer("Dobi.2011.1080p.WEB", magnet), atHoster("Dobi 2011 1080p WEB"))).isTrue()
        assertThat(TransferMatching.transferMatchedTorrentByName(transfer("Dobi.2011.1080p.WEB", "https://example.test/dobi.mkv"), atHoster("Dobi 2011 1080p WEB", other))).isTrue()
    }

    @Test
    fun shouldMatchByTheNameWhateverItsSeparators() {
        assertThat(TransferMatching.transferMatchedTorrentByName(transfer("Dobi.2011.1080p.WEB"), atHoster("dobi 2011 1080p web"))).isTrue()
    }

    @Test
    fun shouldNotMatchAnEmptyName() {
        assertThat(TransferMatching.transferMatchedTorrentByName(transfer(""), atHoster(""))).isFalse()
        assertThat(TransferMatching.transferMatchedTorrentByName(transfer(""), atHoster(""), maxDiff = 3)).isFalse()
        assertThat(TransferMatching.transferMatchedTorrentByName(transfer("Dobi"), atHoster(""), maxDiff = 3)).isFalse()
        assertThat(TransferMatching.transferMatchedTorrentByName(transfer(""), atHoster("Dobi"), maxDiff = 3)).isFalse()
    }

    @Test
    fun shouldMatchANameWhichDiffersByAsManyWordsAsAllowed() {
        val transfer = transfer("Dobi.x.Dobi.Fana.2011.1080p")
        val cutShort = atHoster("Dobi x Dobi 2011 1080p")

        assertThat(TransferMatching.transferMatchedTorrentByName(transfer, cutShort)).isFalse()
        assertThat(TransferMatching.transferMatchedTorrentByName(transfer, cutShort, maxDiff = 1)).isTrue()
        // the other way round too
        assertThat(TransferMatching.transferMatchedTorrentByName(transfer("Dobi x Dobi 2011 1080p"), atHoster("Dobi.x.Dobi.Fana.2011.1080p"), 1)).isTrue()
        // too few words in common
        assertThat(TransferMatching.transferMatchedTorrentByName(transfer("Dobi.x.Dobi.2011"), atHoster("Opave 2011 720p HDTV"), 3)).isFalse()
    }

    @Test
    fun shouldNotTakeAnotherSeasonEpisodeOrYearForTheSameRelease() {
        assertThat(TransferMatching.transferMatchedTorrentByName(transfer("Dobi.S01.1080p.WEB.x264"), atHoster("Dobi S02 1080p WEB x264"), 1)).isFalse()
        assertThat(TransferMatching.transferMatchedTorrentByName(transfer("Dobi.2011.1080p.WEB.x264"), atHoster("Dobi 2012 1080p WEB x264"), 1)).isFalse()
        // a name cut short before the season or the year still matches
        assertThat(TransferMatching.namesOtherRelease("Dobi.S01.1080p", "Dobi 1080p")).isFalse()
        assertThat(TransferMatching.namesOtherRelease("Dobi.2011.1080p", "Dobi 1080p")).isFalse()
        assertThat(TransferMatching.namesOtherRelease("Dobi.S01.2011", "Dobi S01 2011")).isFalse()
    }

    @Test
    fun shouldReadTheSeasonsAndEpisodesOfAName() {
        assertThat(TransferMatching.seasonsAndEpisodes("Dobi.S01E02.1080p")).containsExactly("s1e2")
        assertThat(TransferMatching.seasonsAndEpisodes("Dobi S01 E05")).containsExactly("s1e5")
        assertThat(TransferMatching.seasonsAndEpisodes("Dobi.S03.Complete")).containsExactly("s3")
        assertThat(TransferMatching.seasonsAndEpisodes("Dobi E105 1080p")).containsExactly("e105")
        assertThat(TransferMatching.seasonsAndEpisodes("Dobi Season 2 und Staffel_04")).containsExactly("s2", "s4")
        assertThat(TransferMatching.seasonsAndEpisodes("Dobi 2011 x264")).isEmpty()
    }

    @Test
    fun shouldMatchAMagnetByItsHashNotByAnIdOfDigitsInIt() {
        val hash = "c12fe1c06bba254a9dc9f519b335aa7c1367a88a"
        val transfer = Transfer(source = "Alldebrid", uri = "magnet:?xt=urn:btih:$hash&dn=Kapodo")

        // AllDebrid lists a magnet without its hash by its id, "254" is part of the hash
        assertThat(TransferMatching.uriIsTheTorrent(transfer, HosterTransfer("Alldebrid", remoteId = "254"))).isFalse()
        assertThat(TransferMatching.uriIsTheTorrent(transfer, HosterTransfer("Alldebrid", remoteId = "9", magnetUri = "magnet:?xt=urn:btih:$hash"))).isTrue()
        // the same torrent with its hash in base32
        assertThat(TransferMatching.uriIsTheTorrent(transfer, HosterTransfer("Alldebrid", remoteId = "9", magnetUri = "magnet:?xt=urn:btih:YEX6DQDLXISUVHOJ6UM3GNNKPQJWPKEK"))).isTrue()
        assertThat(TransferMatching.uriIsTheTorrent(transfer, HosterTransfer("Alldebrid", remoteId = "9", magnetUri = "magnet:?xt=urn:btih:${"0".repeat(40)}"))).isFalse()
    }

    @Test
    fun shouldMatchADirectLinkWhichContainsTheIdOfTheTorrent() {
        val transfer = Transfer(source = "Premiumize", uri = "https://example.com/files/abc123/Kapodo.mkv")

        assertThat(TransferMatching.uriIsTheTorrent(transfer, HosterTransfer("Premiumize", remoteId = "abc123"))).isTrue()
        assertThat(TransferMatching.uriIsTheTorrent(transfer, HosterTransfer("Premiumize", remoteId = "xyz"))).isFalse()
        assertThat(TransferMatching.uriIsTheTorrent(Transfer(source = "Premiumize", uri = ""), HosterTransfer("Premiumize", remoteId = "xyz"))).isFalse()
    }
}
