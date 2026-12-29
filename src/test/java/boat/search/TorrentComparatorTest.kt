package boat.search

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

class TorrentComparatorTest {

    private fun torrent(name: String, sizeInMB: Double, rating: Double = 5.0) =
        SearchHit("Test", name = name, sizeInMB = sizeInMB, searchRating = rating)

    @Test
    fun shouldPutTheBiggerOneFirstWithTheSameRating() {
        val torrents = listOf(torrent("small", 4.0 * 1024), torrent("big", 60.0 * 1024))

        assertThat(torrents.sortedWith(TorrentComparator).map { it.name }).containsExactly("big", "small")
    }

    @Test
    fun shouldStillPreferTheBetterRatingOverTheSize() {
        val hugeButBetter = torrent("huge", 80.0 * 1024, rating = 9.0)
        val smallButWorse = torrent("small", 4.0 * 1024, rating = 5.0)

        assertThat(listOf(smallButWorse, hugeButBetter).sortedWith(TorrentComparator).map { it.name }).containsExactly("huge", "small")
    }
}
