package boat.utilities

import java.util.concurrent.ExecutorService
import java.util.concurrent.ForkJoinPool

/**
 * The executors for the fan-out inside a step, one per resource, with their limits in one place (rule 4 of
 * `docs/adr/0001-concurrency.md`). The services get them passed in instead of creating pools of their own. Spring has
 * one instance (`AppConfiguration`), tests can pass one with other limits.
 */
class Workers(
    libraryListings: Int = LIBRARY_LISTINGS,
    mediaLookups: Int = MEDIA_LOOKUPS,
    trackerRequests: Int = TRACKER_REQUESTS,
    searches: Int = SEARCHES,
) : AutoCloseable {

    /** rclone listings of the folders of the library, more at a time mostly wait for the remote. */
    val libraryListings: ExecutorService = BoundedExecutor(libraryListings)

    /** Requests to TMDB and TVDB: the refresh of the media cache, the lookups of a search list, the season counts. */
    val mediaLookups: ExecutorService = BoundedExecutor(mediaLookups)

    /** Scrape requests to the tracker, shared by all searches. */
    val trackerRequests: ExecutorService = BoundedExecutor(trackerRequests)

    /**
     * The search engines. A ForkJoinPool, so the parallel streams of the engines run in it too instead of in the small
     * common pool.
     */
    val searches: ForkJoinPool = ForkJoinPool(searches)

    override fun close() {
        listOf(libraryListings, mediaLookups, trackerRequests, searches).forEach { it.shutdownNow() }
    }

    companion object {
        const val LIBRARY_LISTINGS = 4
        const val MEDIA_LOOKUPS = 8
        const val TRACKER_REQUESTS = 8
        const val SEARCHES = 32

        /** For the services constructed outside of Spring, e.g. in tests. Never closed. */
        val SHARED = Workers()
    }
}
