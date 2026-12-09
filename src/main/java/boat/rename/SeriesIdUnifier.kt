package boat.rename

/**
 * Tells which TMDB series is the same series as a TVDB one, so a show which exists under both ids ("Show {tmdb-1}" and
 * "Show {tvdb-2}") has its episodes found as duplicates. Same as the [SeriesIdMigrator] only a series is mapped if its
 * seasons are the same in both: TMDB tells the TVDB id, both count the same number of seasons, and no other TMDB series of
 * the library points to the same TVDB one (TMDB splits some series into several with their own seasons).
 */
class SeriesIdUnifier(private val lookup: SeriesIdLookup) {

    /** The TVDB id (`tvdb-2`) for every TMDB id (`tmdb-1`) of [tmdbIds] which is surely the same series, the others are not in it. */
    fun tvdbIdsOf(tmdbIds: Collection<String>): Map<String, String> {
        val tvdbIds = tmdbIds.distinct().mapNotNull { tmdbId ->
            val number = tmdbId.removePrefix("tmdb-")
            lookup.tvdbIdOf(number)?.let { tmdbId to it }
        }
        val splitTvdbIds = tvdbIds.groupBy({ it.second }, { it.first }).filterValues { it.size > 1 }.keys
        return tvdbIds.filter { (_, tvdbId) -> tvdbId !in splitTvdbIds }.mapNotNull { (tmdbId, tvdbId) ->
            val tmdbSeasons = lookup.tmdbSeries(tmdbId.removePrefix("tmdb-"))?.seasonCount ?: return@mapNotNull null
            val tvdbSeasons = lookup.tvdbSeries(tvdbId)?.seasonCount ?: return@mapNotNull null
            if (tmdbSeasons == tvdbSeasons) tmdbId to "tvdb-$tvdbId" else null
        }.toMap()
    }
}
