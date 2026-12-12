package boat.torrent

import org.junit.jupiter.api.Assertions
import org.junit.jupiter.api.Test

internal class TorrentTest {
    @Test
    fun shouldGetTorrentIdFromTheInfoHash() {
        val torrent = Torrent("Test", magnetUri = "magnet:?xt=urn:btih:10e93389d579ba4538c68b8d297268a81620fae2&dn=Nametest", remoteId = "remote-1")
        Assertions.assertEquals("10e93389d579ba4538c68b8d297268a81620fae2", torrent.torrentId)
    }

    @Test
    fun shouldNeverHaveAnEmptyTorrentId() {
        // an empty id is contained in every uri and would match any transfer
        val torrent = Torrent("Test")
        Assertions.assertTrue(torrent.torrentId.isNotEmpty())
        Assertions.assertNull(torrent.infoHash)
    }

    @Test
    fun shouldPreferRemoteIdOverUriWithoutInfoHash() {
        val torrent = Torrent.of("https://example.com/movie.mkv")
        Assertions.assertEquals("https://example.com/movie.mkv", torrent.torrentId)
        torrent.remoteId = "remote-1"
        Assertions.assertEquals("remote-1", torrent.torrentId)
    }

    @Test
    fun shouldHaveSameHashCodeForEqualTorrents() {
        val torrent1 = Torrent("S1", name = "one", magnetUri = "magnet:?xt=urn:btih:ABC")
        val torrent2 = Torrent("S2", name = "two", magnetUri = "magnet:?xt=urn:btih:abc")
        Assertions.assertEquals(torrent1, torrent2)
        Assertions.assertEquals(torrent1.hashCode(), torrent2.hashCode())
    }
}
