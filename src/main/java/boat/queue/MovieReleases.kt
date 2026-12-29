package boat.queue

import boat.core.LoggerDelegate
import boat.releases.ReleaseNames.removeSpecialCharacters
import boat.releases.SeasonRelease
import boat.search.SearchHit

/** Which releases a search found are of a movie, like [SeriesReleases] for a series. */
object MovieReleases {
    private val logger by LoggerDelegate()

    /**
     * The [torrents] whose name names the [title] or the [originalTitle] ([SeasonRelease.namesTitle]): the search also
     * finds names which only have the words of the title inside other words or apart, and rates them as well.
     */
    fun ofTheTitle(torrents: List<SearchHit>, title: String, originalTitle: String?): List<SearchHit> {
        val titles = listOfNotNull(title, originalTitle?.let { removeSpecialCharacters(it) }?.takeIf { it.isNotBlank() })
        // a release without a name can't tell
        val (named, others) = torrents.partition { torrent ->
            torrent.releaseName.isBlank() || titles.any { SeasonRelease.namesTitle(torrent.releaseName, it) }
        }
        if (others.isNotEmpty()) logger.info("left out {} releases which don't name [{}]: {}", others.size, titles.joinToString("] or ["), others.take(5).map { it.releaseName })
        return named
    }
}
