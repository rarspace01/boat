package boat.queue

import boat.media.MediaItem
import boat.media.MediaProxyService
import boat.media.MediaType
import boat.library.LibraryIndex
import boat.hoster.HosterGateway
import boat.download.QueuedTorrentResult
import boat.download.TransferCommands
import boat.releases.ReleaseNames
import boat.releases.ReleaseNames.removeSpecialCharacters
import boat.releases.ReleaseResolution
import boat.releases.SeasonRelease
import boat.releases.TorrentType
import boat.search.SearchHit
import boat.search.TorrentRating
import boat.search.TorrentSearchEngineService
import boat.core.LoggerDelegate
import org.springframework.stereotype.Component
import java.time.Duration
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import boat.transfer.QualityUpgrade
import boat.transfer.TransferService

/** Works through the queue of titles, one searched entry per pass ([processNext]); the job of `DownloadMonitor` runs it. */
@Component
class QueueProcessor(
    private val torrentSearchEngineService: TorrentSearchEngineService,
    private val libraryIndex: LibraryIndex,
    private val queueService: QueueService,
    private val transferService: TransferService,
    private val mediaProxyService: MediaProxyService,
    private val hosters: HosterGateway,
    private val commands: TransferCommands,
) {
    /**
     * Queue entries (by id) which wait until then: for the traffic of the hoster which has their torrent cached, or
     * because the search engines or TMDB/TVDB couldn't be asked. The others go first meanwhile.
     */
    private val deferredEntries = ConcurrentHashMap<String, Instant>()

    /** Called when an entry left the queue as a transfer, so it is sent to its hoster right away. */
    @Volatile
    var onTransferAdded: () -> Unit = {}

    private val seriesReleases = SeriesReleases(mediaProxyService)
    private val seriesRanking = SeriesRanking(mediaProxyService)
    private val movieYearSearch = MovieYearSearch(torrentSearchEngineService, mediaProxyService)

    private fun defer(mediaItem: MediaItem, until: Instant) {
        deferredEntries[QueueEntry.idOf(mediaItem)] = until
    }

    /** Why the queue waited the last time, so the reason is only logged when it changes and not every 30 s. */
    @Volatile
    private var lastQueueWaitReason: String? = null

    private fun logQueueWaitReason(reason: String?) {
        if (reason != lastQueueWaitReason) {
            if (reason != null) logger.info("queue waits: {}", reason) else if (lastQueueWaitReason != null) logger.info("queue continues")
            lastQueueWaitReason = reason
        }
    }

    /**
     * One pass over the queue, unless it has to wait: it fills the hosters up to all but [SLOTS_LEFT_FREE] of their
     * active slots, so a torrent the user picks can still start right away, and it needs [MIN_GB_FOR_QUEUE] of traffic.
     * Finished torrents which wait for their upload to the library don't take a slot and don't hold it up. The first entry
     * which isn't deferred is matched to its title, looked for in the library, searched and its best torrent added as a
     * transfer, then it leaves the queue. If the search or the lookup couldn't be done, or the only torrents are cached at
     * hosters without traffic, it waits a while instead. An entry which leaves the queue without a search (the library
     * has it, there is no such title) lets the next one go in the same pass.
     */
    fun processNext() {
        // the hoster is only asked for its transfers and the traffic if there is something to add
        val queue = queueService.getQueue()
        if (queue.isEmpty()) {
            logQueueWaitReason("the queue is empty")
            return
        }
        // unknown if the hosters can't be asked for their torrents, then adding one is tried and it waits for a slot at worst
        val freeSlots = hosters.freeActiveSlots(transferService.getAll())
        val waitReason = when {
            freeSlots != null && freeSlots <= SLOTS_LEFT_FREE ->
                "$freeSlots active slot(s) free at the hosters, $SLOTS_LEFT_FREE stay(s) free for the search"
            else -> hosters.getRemainingTrafficInMB().let { traffic ->
                if (traffic > MIN_GB_FOR_QUEUE * 1024) null
                else "%.1f GB traffic left at the hosters, %d GB are needed".format(traffic / 1024, MIN_GB_FOR_QUEUE)
            }
        }
        logQueueWaitReason(waitReason)
        if (waitReason == null) {
            // a deferred entry lets the others go first
            val now = Instant.now()
            deferredEntries.values.removeIf { it.isBefore(now) }
            // an entry which left without a search doesn't use up the pass
            for (mediaItem in queue.filter { !deferredEntries.containsKey(QueueEntry.idOf(it)) }) {
                if (!processEntry(mediaItem, queue.size, now)) break
            }
        }
    }

    /**
     * Matches [mediaItem] to its title, looks for it in the library, searches it and adds its best torrent as a
     * transfer, or defers it. True only if it left the queue without a search: the library already has it or there is
     * no such title. One wanted in a better quality ([MediaItem.minimumHeight]) isn't looked for in the library, it is
     * there in the lower one, and only releases which are good enough are taken ([goodEnough]).
     */
    private fun processEntry(mediaItem: MediaItem, queueSize: Int, now: Instant): Boolean {
        logger.info("picked {} ({} entries in the queue)", mediaItem, queueSize)
        // items of the search list are already matched, other entries are matched now
        val matchedMediaItem = if (isMatched(mediaItem)) {
            mediaItem
        } else {
            val match = mediaProxyService.lookUpExactMatch(mediaItem.title, mediaItem.year)
            // with an id the title was selected before
            match.item ?: mediaItem.takeIf { !it.id.isNullOrBlank() } ?: run {
                if (!match.complete) {
                    // not found because TMDB/TVDB didn't answer, the entry isn't lost for that
                    logger.warn("TMDB/TVDB couldn't be asked for {}, it stays in the queue and is tried again in {} min",
                        mediaItem, WAIT_AFTER_FAILED_SEARCH.toMinutes())
                    defer(mediaItem, now.plus(WAIT_AFTER_FAILED_SEARCH))
                    return false
                }
                null
            }
        }
        val cleanedTitle = removeSpecialCharacters(matchedMediaItem?.title.orEmpty())
        if (matchedMediaItem == null || cleanedTitle.isBlank()) {
            logger.warn("no movie or series is called like this, removed {} from the queue without searching torrents", mediaItem)
            removeFromQueue(mediaItem)
            return true
        }
        val selectedYear = matchedMediaItem.year?.takeIf { matchedMediaItem.type != MediaType.Series }
        val mediaType = matchedMediaItem.type?.takeIf { it != MediaType.Other }
        val remoteMediaId = (matchedMediaItem.id ?: mediaItem.id)?.ifBlank { null }

        val season = mediaItem.season
        val episode = mediaItem.episode?.takeIf { season != null }
        val torrentSearchString = cleanedTitle + (selectedYear?.let { " $it" } ?: "") +
                (season?.let { " S%02d".format(it) + (episode?.let { e -> "E%02d".format(e) } ?: "") } ?: "")
        // a file of another type or with another id is of another title of the same name
        val libraryType = when (mediaType) {
            MediaType.Movie -> TorrentType.MOVIES
            MediaType.Series -> TorrentType.SERIES_SHOWS
            else -> null
        }
        val minimumHeight = mediaItem.minimumHeight
        val existingFiles = if (minimumHeight != null) emptyList()
        else libraryIndex.findExistingFilesOf(cleanedTitle, remoteMediaId, season, episode, libraryType)
        if (existingFiles.isEmpty()) {
            val imdbId = mediaProxyService.seriesImdbIdOf(remoteMediaId, mediaType)
            val search = torrentSearchEngineService.search(torrentSearchString, imdbId)
            if (!search.couldSearch) {
                // no engine answered, that says nothing about the torrents of the entry
                logger.warn("[{}] couldn't be searched, {} stays in the queue and is tried again in {} min",
                    torrentSearchString, mediaItem, WAIT_AFTER_FAILED_SEARCH.toMinutes())
                defer(mediaItem, now.plus(WAIT_AFTER_FAILED_SEARCH))
                return false
            }
            val found = goodEnough(search.torrents, minimumHeight, torrentSearchString, selectedYear)
            val ofTheEntry = if (season == null) {
                // a series is named in many ways ("Title: Season 1" and "Title S01"), only the name of a movie is checked
                if (mediaType == MediaType.Movie) MovieReleases.ofTheTitle(found, cleanedTitle, matchedMediaItem.originalTitle) else found
            } else seriesReleases.ofTheEntry(found, cleanedTitle, remoteMediaId, season, episode).orNullIfUnknown()
            if (ofTheEntry == null) {
                logger.warn("TMDB/TVDB couldn't tell the names of the series, so not if the torrents of [{}] are of it, {} stays in the queue and is tried again in {} min",
                    torrentSearchString, mediaItem, WAIT_AFTER_FAILED_SEARCH.toMinutes())
                defer(mediaItem, now.plus(WAIT_AFTER_FAILED_SEARCH))
                return false
            }
            val torrents = if (ofTheEntry.isEmpty() && mediaType == MediaType.Movie && selectedYear != null && season == null) {
                // the releases may be named by another year than the one of TMDB
                val further = movieYearSearch.searchFurther(matchedMediaItem.copy(id = remoteMediaId), cleanedTitle, isUnattended = true)
                if (!further.couldSearch) {
                    logger.warn("[{}] couldn't be searched without its year, {} stays in the queue and is tried again in {} min",
                        torrentSearchString, mediaItem, WAIT_AFTER_FAILED_SEARCH.toMinutes())
                    defer(mediaItem, now.plus(WAIT_AFTER_FAILED_SEARCH))
                    return false
                }
                goodEnough(further.torrents, minimumHeight, further.searchString, further.year ?: selectedYear)
            } else ofTheEntry
            val complete = if (season != null && episode == null) completeSeasonPacks(torrents, remoteMediaId, season) else torrents
            val upgrade = minimumHeight?.let { QualityUpgrade(it, episode?.let(::listOf)) }
            // of a series the smallest good enough one, not the one with the highest bitrate
            val seriesYear = matchedMediaItem.year
            val ranked = if (season != null) seriesBestFirst(complete, remoteMediaId, season, episode, torrentSearchString, seriesYear, minimumHeight) else complete
            var result = commands.addQueuedTorrentToTransfer(ranked, remoteMediaId, mediaType, season, upgrade)
            if (result == QueuedTorrentResult.NothingDownloadable && season != null && episode != null) {
                // the season pack has the episode too, the upload leaves out the episodes the library has
                val packSearchString = cleanedTitle + " S%02d".format(season)
                val packs = seasonPacks(packSearchString, imdbId, season, cleanedTitle, remoteMediaId, minimumHeight)
                if (packs == null) {
                    logger.warn("no torrent found for [{}] and [{}] couldn't be searched, {} stays in the queue and is tried again in {} min",
                        torrentSearchString, packSearchString, mediaItem, WAIT_AFTER_FAILED_SEARCH.toMinutes())
                    defer(mediaItem, now.plus(WAIT_AFTER_FAILED_SEARCH))
                    return false
                }
                // the pack replaces the other episodes of the season which wait for a better quality as well
                val packUpgrade = minimumHeight?.let { height ->
                    QualityUpgrade(height, (otherEpisodesOfTheSeason(mediaItem, season).filter { it.minimumHeight != null }.mapNotNull { it.episode } + episode).sorted())
                }
                val rankedPacks = seriesBestFirst(packsWithEpisode(packs, season, episode), remoteMediaId, season, null, packSearchString, seriesYear, minimumHeight)
                result = commands.addQueuedTorrentToTransfer(rankedPacks, remoteMediaId, mediaType, season, packUpgrade)
                if (result is QueuedTorrentResult.Added) {
                    logger.info("no torrent found for [{}], took the season pack [{}] instead", torrentSearchString, result.torrent.name)
                    removeOtherEpisodesOfTheSeason(mediaItem, season, result.torrent)
                }
            }
            if (result == QueuedTorrentResult.NothingDownloadable && season != null && episode == null) {
                // no season pack: the aired episodes of the season one by one, each of them is searched on its own
                val episodes = airedEpisodesOf(remoteMediaId, season)
                if (!episodes.isNullOrEmpty()) {
                    queueService.addAll(episodes.map { mediaItem.copy(season = season, episode = it) })
                    logger.info("no season pack found for [{}], queued its {} aired episodes instead", torrentSearchString, episodes.size)
                    removeFromQueue(mediaItem)
                    return false
                }
            }
            if (result is QueuedTorrentResult.Added && season != null && episode == null) removeOtherEpisodesOfTheSeason(mediaItem, season, result.torrent)
            when (result) {
                is QueuedTorrentResult.Added -> {
                    logger.info("added [{}] for [{}] to {}", result.torrent.name, torrentSearchString, result.hoster)
                    onTransferAdded()
                }
                QueuedTorrentResult.WaitsForTrafficOfCachedHoster -> {
                    logger.info("[{}] is only cached without seeders, at hosters without enough traffic, it stays in the queue for {}h",
                            torrentSearchString, WAIT_FOR_CACHED_HOSTER.toHours())
                    defer(mediaItem, now.plus(WAIT_FOR_CACHED_HOSTER))
                    return false
                }
                QueuedTorrentResult.NothingDownloadable ->
                    logger.warn("no torrent found for [{}], removed {} from the queue", torrentSearchString, mediaItem)
            }
        } else {
            logger.warn("Looks like Torrent was already downloaded, skipped {} - matched files: {}", mediaItem, existingFiles)
            removeFromQueue(mediaItem)
            return true
        }
        removeFromQueue(mediaItem)
        return false
    }

    /**
     * The [torrents] whose name tells a height of at least [minimumHeight], all of them without one. A release which
     * tells none could be the quality the library has already, and an AI upscale of an old source is no better quality.
     * Below Full HD the lowest height comes first: who wants 720p only wants 1080p without it. The releases the rating
     * takes for a fake, a disc, a screener or another title (of another [year]) stay behind the others whatever their height is.
     */
    private fun goodEnough(torrents: List<SearchHit>, minimumHeight: Int?, searchString: String, year: Int?): List<SearchHit> {
        if (minimumHeight == null) return torrents
        val (good, others) = torrents.partition { torrent ->
            (ReleaseResolution.heightOf(torrent.releaseName) ?: 0) >= minimumHeight && !TorrentRating.isAiUpscale(torrent.releaseName, searchString)
        }
        if (others.isNotEmpty()) logger.info("left out {} releases for [{}] which aren't {}p or better: {}", others.size, searchString, minimumHeight, others.take(5).map { it.releaseName })
        if (minimumHeight >= ReleaseResolution.FULL_HD) return good
        // stable, the rating decides between releases of the same height
        return good.sortedWith(compareBy({ isDoubtful(it, searchString, year) }, { ReleaseResolution.heightOf(it.releaseName) }))
    }

    private fun isDoubtful(torrent: SearchHit, searchString: String, year: Int?): Boolean =
        TorrentRating.isTooSmall(torrent.releaseName, torrent.sizeInMB) || TorrentRating.isFullDisc(torrent.releaseName) ||
            TorrentRating.isEarlyRelease(torrent.releaseName, searchString) ||
            TorrentRating.yearMatchOf(torrent.releaseName, year) == TorrentRating.YearMatch.MISMATCH

    /** The [torrents] of a [season], or of its [episode], in the order of [SeriesRanking.bestFirst]. */
    private fun seriesBestFirst(
        torrents: List<SearchHit>, remoteMediaId: String?, season: Int, episode: Int?, searchString: String, year: Int?, minimumHeight: Int?,
    ): List<SearchHit> {
        if (torrents.size < 2) return torrents
        return SeriesRanking.bestFirst(torrents, seriesRanking.seasonOf(remoteMediaId, season), episode, searchString, year, minimumHeight)
    }

    /** The releases, null if none is left and some were left out because TMDB/TVDB couldn't tell the names of the series. */
    private fun SeriesReleases.Found.orNullIfUnknown(): List<SearchHit>? = releases.takeUnless { it.isEmpty() && namesUnknown }

    /**
     * The season packs [searchString] finds of the series [title], like the queue takes a season. Null if it couldn't
     * be searched, or TMDB/TVDB couldn't tell the names of the series ([SeriesReleases]).
     */
    private fun seasonPacks(
        searchString: String, imdbId: String?, season: Int, title: String, remoteMediaId: String?, minimumHeight: Int?,
    ): List<SearchHit>? {
        val search = torrentSearchEngineService.search(searchString, imdbId)
        if (!search.couldSearch) return null
        return seriesReleases.ofTheEntry(goodEnough(search.torrents, minimumHeight, searchString, year = null), title, remoteMediaId, season, null).orNullIfUnknown()
    }

    /** The aired episodes of [season] of the series [remoteMediaId], null if TMDB/TVDB don't know them or can't be asked. */
    private fun airedEpisodesOf(remoteMediaId: String?, season: Int): List<Int>? {
        if (remoteMediaId.isNullOrBlank()) return null
        return try {
            mediaProxyService.airedEpisodes(remoteMediaId)?.filter { it.first == season }?.map { it.second }?.sorted()
        } catch (e: Exception) {
            logger.warn("couldn't get the episodes of {}: {}", remoteMediaId, e.message)
            null
        }
    }

    /**
     * The season [packs] which have the [episode]: a pack whose files are known ([SeasonRelease.episodesInFiles]) and
     * don't have it is left out, it wouldn't bring the episode.
     */
    private fun packsWithEpisode(packs: List<SearchHit>, season: Int, episode: Int): List<SearchHit> {
        val (with, without) = packs.partition { SeasonRelease.episodesInFiles(it.fileNames, season)?.contains(episode) != false }
        if (without.isNotEmpty()) {
            logger.info("left out {} season packs whose files don't have S%02dE%02d: {}".format(season, episode), without.size, without.take(5).map { it.name })
        }
        return with
    }

    /**
     * The season [torrents] which have all aired episodes of the [season]: one whose files miss some
     * ([SeasonRelease.missingEpisodes]) is left out. Without a complete one the episodes are queued one by one, and an
     * episode takes such a pack again if it has it ([packsWithEpisode]).
     */
    private fun completeSeasonPacks(torrents: List<SearchHit>, remoteMediaId: String?, season: Int): List<SearchHit> {
        if (torrents.none { SeasonRelease.episodesInFiles(it.fileNames, season) != null }) return torrents
        val aired = airedEpisodesOf(remoteMediaId, season)?.takeIf { it.isNotEmpty() } ?: return torrents
        val (complete, incomplete) = torrents.partition { SeasonRelease.missingEpisodes(it.fileNames, season, aired).isNullOrEmpty() }
        incomplete.forEach { pack ->
            logger.info("left out the incomplete season pack [{}], its files miss {}", pack.name,
                SeasonRelease.episodeRangesText(SeasonRelease.missingEpisodes(pack.fileNames, season, aired).orEmpty()))
        }
        return complete
    }

    /**
     * The season [pack] added for one queued episode (or for the season) has the other episodes of the season too, those
     * its files are known not to have stay queued.
     */
    private fun removeOtherEpisodesOfTheSeason(mediaItem: MediaItem, season: Int, pack: SearchHit) {
        val inThePack = SeasonRelease.episodesInFiles(pack.fileNames, season)
        val others = otherEpisodesOfTheSeason(mediaItem, season).filter { inThePack == null || it.episode in inThePack }
        if (others.isEmpty()) return
        logger.info("the season pack has {} more queued episodes of season {}, removed them from the queue", others.size, season)
        others.forEach { removeFromQueue(it) }
    }

    /**
     * The other queued episodes of the [season] of [mediaItem] which a season pack for it brings too. The upload leaves
     * out the episodes the library has unless the pack replaces them, so an episode wanted in a better quality only
     * comes with a pack of that quality.
     */
    private fun otherEpisodesOfTheSeason(mediaItem: MediaItem, season: Int): List<MediaItem> = queueService.getQueue().filter { other ->
        other.season == season && other.episode != null && (other.episode != mediaItem.episode || other.minimumHeight != mediaItem.minimumHeight) &&
            (if (mediaItem.id.isNullOrBlank()) other.title == mediaItem.title else other.id == mediaItem.id) &&
            (other.minimumHeight == null || other.minimumHeight == mediaItem.minimumHeight)
    }

    /**
     * Queues [mediaItems] again, e.g. what a torrent which turned out to be a fake was meant for: the search leaves the
     * fake out now and finds another release. One which is queued already keeps its place.
     */
    fun queueAgain(mediaItems: List<MediaItem>) {
        logger.info("queued again: {}", mediaItems)
        queueService.addAll(mediaItems)
    }

    private fun removeFromQueue(mediaItem: MediaItem) {
        queueService.remove(mediaItem)
    }

    companion object {
        private val logger by LoggerDelegate()

        private fun isMatched(mediaItem: MediaItem) =
            !mediaItem.id.isNullOrBlank() && mediaItem.type != null && mediaItem.type != MediaType.Other

        const val MIN_GB_FOR_QUEUE = 150

        /** Active slots of the hosters the queue leaves free, for a torrent the user picks in the search. */
        const val SLOTS_LEFT_FREE = 1
        private val WAIT_FOR_CACHED_HOSTER: Duration = Duration.ofHours(1)

        /** An entry whose search or lookup failed (engines or TMDB/TVDB down) is tried again after this. */
        internal val WAIT_AFTER_FAILED_SEARCH: Duration = Duration.ofMinutes(15)
    }
}
