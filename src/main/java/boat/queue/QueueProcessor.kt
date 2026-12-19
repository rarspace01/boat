package boat.queue

import boat.media.MediaItem
import boat.media.MediaProxyService
import boat.media.MediaType
import boat.library.LibraryIndex
import boat.transfer.Transfer
import boat.transfer.TransferStatus
import boat.hoster.HosterGateway
import boat.download.QueuedTorrentResult
import boat.download.TransferCommands
import boat.download.TransferMatching
import boat.releases.SeasonRelease
import boat.hoster.HosterTransfer
import boat.releases.ReleaseNames
import boat.releases.ReleaseNames.removeSpecialCharacters
import boat.search.SearchHit
import boat.search.TorrentSearchEngineService
import boat.core.LoggerDelegate
import org.springframework.stereotype.Component
import java.time.Duration
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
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
     * One pass over the queue, unless it has to wait (torrents at the hoster wait for their upload, too many are
     * active, too little traffic): the first entry which isn't deferred is matched to its title, looked for in the
     * library, searched and its best torrent added as a transfer, then it leaves the queue. If the search or the lookup
     * couldn't be done, or the only torrents are cached at hosters without traffic, it waits a while instead. An entry
     * which leaves the queue without a search (the library has it, there is no such title) lets the next one go in the
     * same pass.
     */
    fun processNext() {
        // the hoster is only asked for its transfers and the traffic if there is something to add
        val queue = queueService.getQueue()
        if (queue.isEmpty()) {
            logQueueWaitReason("the queue is empty")
            return
        }
        val hosterTransfers = hosters.hosterTransfers
        val numberOfActiveRemoteTorrents = hosterTransfers.count { torrent: HosterTransfer -> torrent.remoteTransferStatus != TransferStatus.READY_TO_BE_DOWNLOADED }
        val readyTorrents = hosterTransfers.filter { torrent: HosterTransfer -> torrent.remoteTransferStatus == TransferStatus.READY_TO_BE_DOWNLOADED }
        // finished torrents nobody downloads (the upload to the drive failed for good, or there is no transfer) don't block the queue
        val transfers = transferService.getAll()
        val torrentsWaitingForDownload = readyTorrents.filter { torrent -> isWaitingForDownload(torrent, transfers) }
        val waitReason = when {
            torrentsWaitingForDownload.isNotEmpty() ->
                "${torrentsWaitingForDownload.size} torrent(s) at the hoster wait for their download: ${torrentsWaitingForDownload.map { it.name }}"
            numberOfActiveRemoteTorrents >= MAX_QUEUE_DOWNLOADS_LIMIT ->
                "$numberOfActiveRemoteTorrents torrents are active at the hoster (limit $MAX_QUEUE_DOWNLOADS_LIMIT)"
            else -> hosters.getRemainingTrafficInMB().let { traffic ->
                if (traffic > MIN_GB_FOR_QUEUE * 1024) null
                else "%.1f GB traffic left at the hosters, %d GB are needed".format(traffic / 1024, MIN_GB_FOR_QUEUE)
            }
        }
        logQueueWaitReason(waitReason)
        if (waitReason == null) {
            if (readyTorrents.size > torrentsWaitingForDownload.size) {
                logger.debug("finished torrents at the hoster which aren't downloaded: {}", (readyTorrents - torrentsWaitingForDownload.toSet()).map { it.name })
            }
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
     * no such title.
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
        val existingFiles = libraryIndex.findExistingFilesOf(cleanedTitle, remoteMediaId, season, episode)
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
            val found = search.torrents
            val ofTheEntry = when {
                season == null -> found
                episode != null -> found.filter { SeasonRelease.isEpisode(it.releaseName, season, episode) }
                else -> found.filter { SeasonRelease.isSeason(it.releaseName, season) }
            }
            val torrents = if (season == null) ofTheEntry else ofTheSeries(ofTheEntry, cleanedTitle, remoteMediaId)
            if (torrents == null) {
                logger.warn("TMDB/TVDB couldn't tell if the torrents of [{}] are of another series, {} stays in the queue and is tried again in {} min",
                    torrentSearchString, mediaItem, WAIT_AFTER_FAILED_SEARCH.toMinutes())
                defer(mediaItem, now.plus(WAIT_AFTER_FAILED_SEARCH))
                return false
            }
            var result = commands.addQueuedTorrentToTransfer(torrents, remoteMediaId, mediaType, season)
            if (result == QueuedTorrentResult.NothingDownloadable && season != null && episode != null) {
                // the season pack has the episode too, the upload leaves out the episodes the library has
                val packSearchString = cleanedTitle + " S%02d".format(season)
                val packs = seasonPacks(packSearchString, imdbId, season, cleanedTitle, remoteMediaId)
                if (packs == null) {
                    logger.warn("no torrent found for [{}] and [{}] couldn't be searched, {} stays in the queue and is tried again in {} min",
                        torrentSearchString, packSearchString, mediaItem, WAIT_AFTER_FAILED_SEARCH.toMinutes())
                    defer(mediaItem, now.plus(WAIT_AFTER_FAILED_SEARCH))
                    return false
                }
                result = commands.addQueuedTorrentToTransfer(packs, remoteMediaId, mediaType, season)
                if (result is QueuedTorrentResult.Added) {
                    logger.info("no torrent found for [{}], took the season pack [{}] instead", torrentSearchString, result.torrent.name)
                    removeOtherEpisodesOfTheSeason(mediaItem, season)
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
            if (result is QueuedTorrentResult.Added && season != null && episode == null) removeOtherEpisodesOfTheSeason(mediaItem, season)
            when (result) {
                is QueuedTorrentResult.Added -> logger.info("added [{}] for [{}] to {}", result.torrent.name, torrentSearchString, result.hoster)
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
     * The [torrents] of the series [title] ([SeasonRelease.isOfSeries]), in their order. One whose title goes on after
     * the series title ([SeasonRelease.longerTitleOf]) is a tagline, unless TMDB/TVDB has a series of that title with
     * another id than [remoteMediaId]: a sister series has the same seasons and episodes. Null if none is left and
     * the databases couldn't be asked about some of them.
     */
    private fun ofTheSeries(torrents: List<SearchHit>, title: String, remoteMediaId: String?): List<SearchHit>? {
        val lookups = HashMap<String, MediaProxyService.ExactMatch>()
        var unknown = false
        val ofTheSeries = torrents.filter { torrent ->
            if (SeasonRelease.isOfSeries(torrent.releaseName, title)) return@filter true
            val longerTitle = SeasonRelease.longerTitleOf(torrent.releaseName, title) ?: return@filter false
            val match = lookups.getOrPut(longerTitle) { mediaProxyService.lookUpExactMatch(longerTitle, null) }
            val otherSeries = match.item?.takeIf { it.type == MediaType.Series && it.id != remoteMediaId }
            when {
                otherSeries != null -> {
                    logger.info("[{}] is of the series {}, not of [{}]", torrent.name, otherSeries, title)
                    false
                }
                !match.complete -> {
                    unknown = true
                    false
                }
                else -> true
            }
        }
        return if (ofTheSeries.isEmpty() && unknown) null else ofTheSeries
    }

    /**
     * The season packs [searchString] finds of the series [title], like the queue takes a season. Null if it couldn't
     * be searched, or TMDB/TVDB couldn't tell if the packs are of another series ([ofTheSeries]).
     */
    private fun seasonPacks(searchString: String, imdbId: String?, season: Int, title: String, remoteMediaId: String?): List<SearchHit>? {
        val search = torrentSearchEngineService.search(searchString, imdbId)
        if (!search.couldSearch) return null
        return ofTheSeries(search.torrents.filter { SeasonRelease.isSeason(it.releaseName, season) }, title, remoteMediaId)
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

    /** The season pack added for one queued episode (or for the season) has the other episodes of the season too. */
    private fun removeOtherEpisodesOfTheSeason(mediaItem: MediaItem, season: Int) {
        val others = queueService.getQueue().filter { other ->
            other.season == season && other.episode != null && other.episode != mediaItem.episode &&
                (if (mediaItem.id.isNullOrBlank()) other.title == mediaItem.title else other.id == mediaItem.id)
        }
        if (others.isEmpty()) return
        logger.info("the season pack has {} more queued episodes of season {}, removed them from the queue", others.size, season)
        others.forEach { removeFromQueue(it) }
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

        /**
         * True if a transfer will download the finished [torrent]: one in [TransferStatus.READY_TO_BE_DOWNLOADED] or
         * already uploading. Its files stay at the hoster if the upload failed for good, and without a transfer nothing
         * downloads it at all.
         */
        internal fun isWaitingForDownload(torrent: HosterTransfer, transfers: List<Transfer>): Boolean =
            transfers.any { transfer ->
                transfer.transferStatus in listOf(TransferStatus.READY_TO_BE_DOWNLOADED, TransferStatus.UPLOADING_TO_DRIVE) &&
                        ((transfer.remoteId != null && transfer.remoteId == torrent.remoteId) ||
                                TransferMatching.uriIsTheTorrent(transfer, torrent))
            }

        private fun isMatched(mediaItem: MediaItem) =
            !mediaItem.id.isNullOrBlank() && mediaItem.type != null && mediaItem.type != MediaType.Other

        const val MIN_GB_FOR_QUEUE = 150
        private val WAIT_FOR_CACHED_HOSTER: Duration = Duration.ofHours(1)

        /** An entry whose search or lookup failed (engines or TMDB/TVDB down) is tried again after this. */
        internal val WAIT_AFTER_FAILED_SEARCH: Duration = Duration.ofMinutes(15)
        const val MAX_QUEUE_DOWNLOADS_LIMIT = 20
    }
}
