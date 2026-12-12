package boat.torrent.searchEngines

import boat.torrent.SearchHit

/**
 * Search engines list more results on further pages. They are fetched until `SEARCH_MAX_RESULTS_PER_ENGINE` torrents are
 * there, the engine has no more or only repeats itself, or the results got to torrents without seeders (the engines
 * sort by seeders, nothing alive follows).
 */
internal object SearchPaging {
    private const val MAX_PAGES = 20

    /**
     * @param fetchPage the torrents of a page, the first page is 1. An empty list ends the search.
     */
    fun collect(maxResults: Int, fetchPage: (page: Int) -> List<SearchHit>): List<SearchHit> {
        val collected = LinkedHashMap<String, SearchHit>()
        for (page in 1..MAX_PAGES) {
            val torrents = fetchPage(page)
            val before = collected.size
            torrents.forEach { collected.putIfAbsent(it.torrentId.ifBlank { it.magnetUri.ifBlank { it.name } }, it) }
            val isNothingNew = collected.size == before
            val reachedDeadTorrents = torrents.lastOrNull()?.let { it.seeder <= 0 } ?: true
            if (isNothingNew || reachedDeadTorrents || collected.size >= maxResults) break
        }
        return collected.values.take(maxResults)
    }
}
