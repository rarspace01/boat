package boat.search

import boat.core.HttpHelper
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test

internal class TorrentInfoServiceTest {

    @Tag("live")
    @Test
    fun resfreshSeederAndLeechersFromTracker() {
        // Given
        val torrentInfoService = TorrentInfoService(HttpHelper())
        val torrent = SearchHit("test", magnetUri = "btih:4a3f5e08bcef825718eda30637230585e3330599&")
        val torrent2 = SearchHit("test2", magnetUri = "btih:41e6cd50ccec55cd5704c5e3d176e7b59317a3fb&")
        val torrentList = mutableListOf(
            torrent, torrent2
        )
        // When
        val refreshed = torrentInfoService.refreshTorrentStats(torrentList)
        // Then
        assertThat(refreshed[1].leecher).isGreaterThan(-1)
        assertThat(refreshed[1].seeder).isGreaterThan(-1)
    }

    @Tag("live")
    @Test
    fun resfreshAlotOfSeederAndLeechersFromTracker() {
        // Given
        val torrentInfoService = TorrentInfoService(HttpHelper())
        val torrent = SearchHit("test", magnetUri = "btih:4a3f5e08bcef825718eda30637230585e3330599&")
        val torrent2 = SearchHit("test2", magnetUri = "btih:41e6cd50ccec55cd5704c5e3d176e7b59317a3fb&")
        val torrent3 = SearchHit("test3", magnetUri = "btih:2e8e44068b254814ea1a7d4969a9af1d78e0f51f&")
        val torrentList = mutableListOf(
            torrent, torrent2
        )
        for (i in 0 until 50) {
            torrentList.add(torrent)
            torrentList.add(torrent2)
            torrentList.add(torrent3)
        }
        // When
        val refreshed = torrentInfoService.refreshTorrentStats(torrentList)
        // Then
        assertThat(refreshed[99].leecher).isGreaterThan(-1)
        assertThat(refreshed[99].seeder).isGreaterThan(-1)
    }

}