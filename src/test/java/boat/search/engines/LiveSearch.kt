package boat.search.engines

import boat.core.HttpHelper
import boat.search.SearchHit
import boat.search.TorrentSearchEngine
import org.junit.jupiter.api.Assumptions.assumeTrue
import java.time.Duration

/** For live tests of an engine whose site is sometimes down for a while. */
internal object LiveSearch {

    /** Pauses before the second and third try. */
    private val PAUSES = listOf(Duration.ofSeconds(5), Duration.ofSeconds(20))

    /**
     * The hits of [engine] for [query], tried again after a pause while there are none. If there are still none and the
     * site itself doesn't answer, the test is skipped: an outage isn't what it checks. A site which answers but finds
     * nothing is returned as such, so the test fails on a changed page.
     */
    fun searchOrSkipWhileDown(
        engine: TorrentSearchEngine,
        query: String,
        httpHelper: HttpHelper = HttpHelper(),
        pauses: List<Duration> = PAUSES,
    ): List<SearchHit> {
        var hits = engine.searchTorrents(query)
        for (pause in pauses) {
            if (hits.isNotEmpty()) return hits
            Thread.sleep(pause.toMillis())
            hits = engine.searchTorrents(query)
        }
        if (hits.isEmpty()) {
            val status = httpHelper.getPageResponse(engine.getBaseUrl() + "/").status
            assumeTrue(status in 200..299, "$engine found nothing and ${engine.getBaseUrl()} answers HTTP $status: the site is down")
        }
        return hits
    }
}
