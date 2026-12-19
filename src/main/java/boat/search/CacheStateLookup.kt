package boat.search

/**
 * Which hosters have a torrent cached, for the search: it rates and shows cached torrents. The hosters implement it,
 * so the search doesn't depend on them.
 */
interface CacheStateLookup {
    /**
     * The [torrents] in the same order, as copies whose [SearchHit.cached] names the hosters which have them cached,
     * with the [SearchHit.fileNames] if one of them listed the files.
     */
    fun getCachedStateOfTorrents(torrents: List<SearchHit>): List<SearchHit>

    /** Whether a hoster which has the torrent cached has the traffic for it. */
    fun canTakeCached(torrent: SearchHit): Boolean
}
