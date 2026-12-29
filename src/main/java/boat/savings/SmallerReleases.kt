package boat.savings

import boat.download.QueuedTorrentResult
import boat.download.TransferCommands
import boat.media.MediaItem
import boat.media.MediaProxyService
import boat.media.MediaType
import boat.queue.MovieReleases
import boat.queue.SeriesReleases
import boat.releases.ReleaseNames.removeSpecialCharacters
import boat.releases.SeasonRelease
import boat.search.SearchHit
import boat.search.TorrentSearchEngineService
import boat.transfer.QualityUpgrade
import org.springframework.stereotype.Component

/** Searches the releases which could replace the files of an entry of the library, and downloads one. */
@Component
class SmallerReleases(
    private val torrentSearch: TorrentSearchEngineService,
    private val media: MediaProxyService,
    private val commands: TransferCommands,
) {
    private val seriesReleases = SeriesReleases(media)

    /** The suggestions, null if the search engines or TMDB/TVDB couldn't be asked: that says nothing about the entry. */
    fun of(entry: LibraryEntry, videos: List<ExaminedVideo>, options: SavingsOptions, beforeSearch: () -> Unit): List<Suggestion>? {
        val type = if (entry.isSeries) MediaType.Series else MediaType.Movie
        val item = runCatching { media.findByRemoteMediaId(entry.mediaId, entry.title, type) }.getOrNull()
        val title = removeSpecialCharacters(item?.title ?: entry.title).ifBlank { return emptyList() }
        val year = item?.year ?: entry.year
        val season = entry.season ?: return ofMovie(title, item, year, videos.single(), options, beforeSearch)
        val imdbId = runCatching { media.seriesImdbIdOf(entry.mediaId, type) }.getOrNull()

        val packs = ofSeries(title, entry.mediaId, imdbId, season, null, options, beforeSearch) ?: return null
        val aired = if (packs.isEmpty()) null else runCatching { media.airedEpisodes(entry.mediaId) }.getOrNull()?.count { it.first == season }
        val episodesInLibrary = entry.videos.sumOf { it.episodes.size }
        val suggestedPacks = Suggestions.forSeason(packs, videos, season, maxOf(aired ?: 0, episodesInLibrary), searchString(title, season, null), year, options)
        if (suggestedPacks.any { Suggestions.isPackEnough(it, videos, year) }) return suggestedPacks

        // no pack for most of them: one by one, those which are searched as a single release
        val single = videos.filter { it.video.episodes.size == 1 }.flatMap { video ->
            val episode = video.video.episodes.single()
            val hits = ofSeries(title, entry.mediaId, imdbId, season, episode, options, beforeSearch) ?: return null
            Suggestions.forVideo(hits, video, searchString(title, season, episode), year, options).take(MAX_PER_EPISODE)
        }
        return single.ifEmpty { suggestedPacks }
    }

    private fun searchString(title: String, season: Int, episode: Int?) = title + " S%02d".format(season) + (episode?.let { "E%02d".format(it) } ?: "")

    private fun ofMovie(title: String, item: MediaItem?, year: Int?, video: ExaminedVideo, options: SavingsOptions, beforeSearch: () -> Unit): List<Suggestion>? {
        val searchString = title + (year?.let { " $it" } ?: "")
        beforeSearch()
        val search = torrentSearch.searchOnly(searchString, null, year) { options.isAcceptable(it, searchString) && options.isWorthIt(video.video.sizeBytes, it.sizeInBytes) }
        if (!search.couldSearch) return null
        return Suggestions.forVideo(MovieReleases.ofTheTitle(search.torrents, title, item?.originalTitle), video, searchString, year, options)
    }

    private fun ofSeries(
        title: String, mediaId: String, imdbId: String?, season: Int, episode: Int?, options: SavingsOptions, beforeSearch: () -> Unit,
    ): List<SearchHit>? {
        val searchString = searchString(title, season, episode)
        beforeSearch()
        val search = torrentSearch.searchOnly(searchString, imdbId, null) { hit ->
            options.isAcceptable(hit, searchString) &&
                if (episode != null) SeasonRelease.isEpisode(hit.releaseName, season, episode) else SeasonRelease.isSeason(hit.releaseName, season)
        }
        if (!search.couldSearch) return null
        val found = seriesReleases.ofTheEntry(search.torrents, title, mediaId, season, episode)
        return found.releases.takeUnless { it.isEmpty() && found.namesUnknown }
    }

    /** Adds the [suggestion] as a transfer which keeps the old files. False if no hoster can take it now. */
    fun download(record: SavingsRecord, suggestion: Suggestion): Boolean {
        val found = SearchHit.of(suggestion.uri, suggestion.sizeBytes).copy(name = suggestion.name)
        val hits = torrentSearch.refreshCacheStateAndStats(listOf(found))
        val type = if (record.season != null) MediaType.Series else MediaType.Movie
        val upgrade = QualityUpgrade(record.minimumHeight, suggestion.episodes.ifEmpty { null }, isSmaller = true)
        return commands.addQueuedTorrentToTransfer(hits, record.mediaId, type, record.season, upgrade) is QueuedTorrentResult.Added
    }

    private companion object {
        const val MAX_PER_EPISODE = 3
    }
}
