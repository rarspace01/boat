package boat.search

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

/** A season pack which misses aired episodes is rated down on the search of a whole season. */
internal class TorrentRatingIncompleteSeasonTest {

    private val incomplete = SearchHit("Kn", name = "Dobi S04 720p", searchRating = 3.5, debugRating = "🔍1.00")
    private val complete = SearchHit("Kn", name = "Dobi S04 1080p", searchRating = 2.0)
    private val episode = SearchHit("Kn", name = "Dobi S04E07 2160p", searchRating = 1.5)

    @Test
    fun shouldRateAnIncompleteSeasonPackDown() {
        val rated = TorrentRating.withIncompleteSeasonPenalty(listOf(incomplete, complete, episode)) { if (it === incomplete) listOf(6, 7) else null }

        assertThat(rated.map { it.name }).containsExactly("Dobi S04 1080p", "Dobi S04E07 2160p", "Dobi S04 720p")
        assertThat(rated.last().searchRating).isEqualTo(3.5 * TorrentRating.INCOMPLETE_SEASON_RATING_FACTOR)
        assertThat(rated.last().debugRating).isEqualTo("🔍1.00 * 🧩0.30")
    }

    @Test
    fun shouldKeepTheOrderIfNoPackIsIncomplete() {
        val unsorted = listOf(episode, incomplete, complete)

        assertThat(TorrentRating.withIncompleteSeasonPenalty(unsorted) { emptyList() }).isEqualTo(unsorted)
        assertThat(TorrentRating.withIncompleteSeasonPenalty(unsorted) { null }).isEqualTo(unsorted)
    }
}
