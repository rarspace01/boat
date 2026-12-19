package boat.queue

import boat.media.MediaProxyService
import boat.releases.SeasonRelease
import boat.search.SearchHit

/**
 * Which releases a search found are of a season (or an episode) of a series: what the queue takes from, and what the
 * search page of a selected season shows.
 *
 * A release whose title goes on after the series title ([SeasonRelease.longerTitleOf]) is a tagline or another series
 * which shares its first words, a spin-off with the same seasons and episodes. Nothing in the name tells them apart, and
 * a spin-off isn't always listed as a series at TMDB/TVDB. Such a release is only taken if its title is one of the
 * names the databases know the series under ([MediaProxyService.seriesNames]): an unknown tagline is left out rather
 * than risk a spin-off.
 */
class SeriesReleases(private val mediaProxyService: MediaProxyService) {

    /**
     * The [releases] of the series and [namesUnknown]: some had a longer title, and the names of the series couldn't be
     * asked for, so they were left out without a check.
     */
    data class Found(val releases: List<SearchHit>, val namesUnknown: Boolean = false)

    /**
     * The [torrents] of [season] ([episode] if not null, else the whole season, a pack of it) of the series [title]
     * ([remoteMediaId]), in their order.
     */
    fun ofTheEntry(torrents: List<SearchHit>, title: String, remoteMediaId: String?, season: Int, episode: Int?): Found {
        val ofTheSeason = torrents.filter {
            if (episode != null) SeasonRelease.isEpisode(it.releaseName, season, episode) else SeasonRelease.isSeason(it.releaseName, season)
        }
        return ofTheSeries(ofTheSeason, title, remoteMediaId)
    }

    /**
     * The [torrents] of the series [title], in their order: those named like the series ([SeasonRelease.isOfSeries]),
     * and those with a longer title which is one of the names of the series [remoteMediaId].
     */
    fun ofTheSeries(torrents: List<SearchHit>, title: String, remoteMediaId: String?): Found {
        val longer = torrents.filter { !SeasonRelease.isOfSeries(it.releaseName, title) && SeasonRelease.longerTitleOf(it.releaseName, title) != null }
        val names = if (longer.isEmpty() || remoteMediaId.isNullOrBlank()) emptyList() else mediaProxyService.seriesNames(remoteMediaId)
        val ofTheSeries = torrents.filter { torrent ->
            SeasonRelease.isOfSeries(torrent.releaseName, title) ||
                (torrent in longer && names.any { SeasonRelease.isOfSeries(torrent.releaseName, it) })
        }
        return Found(ofTheSeries, namesUnknown = longer.isNotEmpty() && !remoteMediaId.isNullOrBlank() && names.isEmpty())
    }
}
