package boat.torrent

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

class TorrentComparatorTest {

    private fun torrent(name: String, sizeInMB: Double, rating: Double = 5.0) =
        SearchHit("Test").apply {
            this.name = name
            this.sizeInMB = sizeInMB
            searchRating = rating
        }

    @Test
    fun shouldPutHugeTorrentsBehindOthersOfTheSameRating() {
        val torrents = listOf(
            torrent("huge", 60.0 * 1024),
            torrent("big", 20.0 * 1024),
            torrent("small", 4.0 * 1024),
            torrent("huger", 90.0 * 1024),
        )

        // below the limit the bigger one stays first, the huge ones follow, bigger first as well
        assertThat(torrents.sortedWith(TorrentComparator).map { it.name }).containsExactly("big", "small", "huger", "huge")
    }

    @Test
    fun shouldKeepTheLimitInclusive() {
        val atLimit = torrent("limit", TorrentComparator.HUGE_SIZE_IN_MB)
        val small = torrent("small", 1000.0)

        assertThat(listOf(small, atLimit).sortedWith(TorrentComparator).map { it.name }).containsExactly("limit", "small")
    }

    @Test
    fun shouldStillPreferTheBetterRatingOverTheSize() {
        val hugeButBetter = torrent("huge", 80.0 * 1024, rating = 9.0)
        val smallButWorse = torrent("small", 4.0 * 1024, rating = 5.0)

        assertThat(listOf(smallButWorse, hugeButBetter).sortedWith(TorrentComparator).map { it.name }).containsExactly("huge", "small")
    }
}
