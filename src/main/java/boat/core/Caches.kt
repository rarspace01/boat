package boat.core

import java.time.Duration

/**
 * Every cache of boat with how long it keeps what it got, in one place so they can be found. The admin page lists
 * them. The media lookups are kept for days, see [BoatSettings.mediaCacheTtlDays].
 */
object Caches {
    /** The listings of the letter folders of the library (`LibraryIndex`), refreshed by a job every 6 hours. */
    val LIBRARY_LISTINGS: Duration = Duration.ofHours(12)

    /** The torrents at the hosters (`HosterGateway`), asked again earlier after boat added or deleted one. */
    val HOSTER_TRANSFERS: Duration = Duration.ofSeconds(10)

    /** The traffic left at the hosters (`HosterGateway`), asked again earlier after an upload used some. */
    val HOSTER_TRAFFIC: Duration = Duration.ofSeconds(30)

    /** That the target folder can be listed (`CloudService`): long enough that an expired token is noticed in a day. */
    val TARGET_FOLDER_READY: Duration = Duration.ofDays(1)

    /** That the target folder can't be listed, checked again soon so a late remote doesn't need a restart. */
    val TARGET_FOLDER_NOT_READY: Duration = Duration.ofMinutes(1)

    /** The free space of the remote of the target folder (`CloudService`), asked again earlier after a download. */
    val FREE_SPACE: Duration = Duration.ofMinutes(10)

    /** Accepted logins (`CachedAuthenticationProvider`): a removed user or changed password still works this long. */
    val LOGINS: Duration = Duration.ofMinutes(10)

    /**
     * The details of a title which are asked for one by one (`MediaProxyService`): the season count and the season
     * names of a series, the names of its episodes, the German titles, the IMDb id of a series, the theatrical years of a movie.
     */
    val MEDIA_DETAILS: Duration = Duration.ofDays(1)

    class Entry(val name: String, val ttl: Duration)

    val ALL: List<Entry> = listOf(
        Entry("library listings", LIBRARY_LISTINGS),
        Entry("torrents at the hosters", HOSTER_TRANSFERS),
        Entry("traffic of the hosters", HOSTER_TRAFFIC),
        Entry("target folder ready", TARGET_FOLDER_READY),
        Entry("target folder not ready", TARGET_FOLDER_NOT_READY),
        Entry("free space", FREE_SPACE),
        Entry("logins", LOGINS),
        Entry("media details", MEDIA_DETAILS),
    )
}
