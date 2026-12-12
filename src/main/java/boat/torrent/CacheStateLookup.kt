package boat.torrent

/**
 * Which hosters have a torrent cached, for the search: it rates and shows cached torrents. The hosters implement it,
 * so the search doesn't depend on them.
 */
interface CacheStateLookup {
    /** Sets [SearchHit.cached] of the [torrents] to the hosters which have them cached, and returns them. */
    fun getCachedStateOfTorrents(torrents: List<SearchHit>): List<SearchHit>

    /** Whether a hoster which has the torrent cached has the traffic for it. */
    fun canTakeCached(torrent: SearchHit): Boolean
}
