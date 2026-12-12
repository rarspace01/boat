package boat.multifileHoster

import boat.model.Transfer
import boat.model.TransferStatus
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

internal class HosterTransferTest {
    @Test
    fun shouldGetTorrentIdFromTheInfoHash() {
        val torrent = HosterTransfer("Test", magnetUri = "magnet:?xt=urn:btih:10e93389d579ba4538c68b8d297268a81620fae2&dn=Nametest", remoteId = "remote-1")
        assertThat(torrent.torrentId).isEqualTo("10e93389d579ba4538c68b8d297268a81620fae2")
    }

    @Test
    fun shouldNeverHaveAnEmptyTorrentId() {
        // an empty id is contained in every uri and would match any transfer
        val torrent = HosterTransfer("Test")
        assertThat(torrent.torrentId).isNotEmpty()
        assertThat(torrent.infoHash).isNull()
    }

    @Test
    fun shouldPreferRemoteIdOverUriWithoutInfoHash() {
        assertThat(HosterTransfer("Test", magnetUri = "https://example.com/movie.mkv").torrentId).isEqualTo("https://example.com/movie.mkv")
        assertThat(HosterTransfer("Test", magnetUri = "https://example.com/movie.mkv", remoteId = "remote-1").torrentId).isEqualTo("remote-1")
    }

    @Test
    fun shouldHaveSameHashCodeForEqualTransfers() {
        val torrent1 = HosterTransfer("S1", name = "one", magnetUri = "magnet:?xt=urn:btih:ABC")
        val torrent2 = HosterTransfer("S2", name = "two", magnetUri = "magnet:?xt=urn:btih:abc")
        assertThat(torrent1).isEqualTo(torrent2).hasSameHashCodeAs(torrent2)
    }

    @Test
    fun shouldAssumeATransferIsAtItsHoster() {
        // Given
        val transfer = Transfer(
            hosterName = "Ivakisaka.2010.1080p",
            mediaTitle = "Ivakisaka",
            remoteId = "remote-1",
            remoteMediaId = "{tmdb-27205}",
            source = "Premiumize",
            uri = "magnet:?xt=urn:btih:abc",
            transferStatus = TransferStatus.READY_TO_BE_DOWNLOADED,
            sizeInBytes = 2048,
            feedbackMessage = "done",
        )
        // When
        val torrent = HosterTransfer.assumedFor(transfer)
        // Then
        assertThat(torrent.name).isEqualTo("Ivakisaka.2010.1080p")
        assertThat(torrent.source).isEqualTo("Premiumize")
        assertThat(torrent.magnetUri).isEqualTo("magnet:?xt=urn:btih:abc")
        assertThat(torrent.remoteId).isEqualTo("remote-1")
        assertThat(torrent.remoteStatusText).isEqualTo("done")
        assertThat(torrent.size).isEqualTo("2.00 KiB")
        assertThat(torrent.remoteTransferStatus).isEqualTo(TransferStatus.READY_TO_BE_DOWNLOADED)
    }

    @Test
    fun shouldAssumeATransferWithoutRemoteIdAndMessage() {
        val torrent = HosterTransfer.assumedFor(Transfer(hosterName = "Name"))
        assertThat(torrent.remoteId).isEmpty()
        assertThat(torrent.remoteStatusText).isEmpty()
    }
}
