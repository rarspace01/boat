package boat.download

import boat.hoster.HosterTransfer
import boat.transfer.Transfer
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

/** Which torrent at a hoster a transfer of boat is: by its uri, never by its name. */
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
