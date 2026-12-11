package boat

import boat.info.CloudFileService
import boat.info.CloudService
import boat.info.MediaItem
import boat.info.MediaProxyService
import boat.info.MediaType
import boat.info.QueueService
import boat.model.QueueEntry
import boat.model.Transfer
import boat.model.TransferStatus
import boat.multifileHoster.MultifileHosterService
import boat.multifileHoster.MultifileHosterService.QueuedTorrentResult
import boat.services.ConfigurationService
import boat.services.TransferService
import boat.torrent.SeasonRelease
import boat.torrent.Torrent
import boat.torrent.TorrentHelper
import boat.torrent.TorrentHelper.removeSpecialCharacters
import boat.torrent.TorrentSearchEngineService
import boat.torrent.TorrentType
import boat.utilities.HttpHelper
import boat.utilities.LoggerDelegate
import boat.utilities.Parallel
import boat.utilities.PropertiesHelper
import com.google.gson.JsonParser
import org.apache.logging.log4j.util.Strings
import org.springframework.cache.CacheManager
import org.springframework.scheduling.annotation.Async
import org.springframework.scheduling.annotation.EnableAsync
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import java.time.Duration
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.concurrent.ConcurrentHashMap
import kotlin.system.exitProcess

@EnableAsync
@Component
class DownloadMonitor(
    private val torrentSearchEngineService: TorrentSearchEngineService,
    private val cloudService: CloudService,
    private val multifileHosterService: MultifileHosterService,
    private val cloudFileService: CloudFileService,
    private val cacheManager: CacheManager,
    private val queueService: QueueService,
    private val transferService: TransferService,
    private val configurationService: ConfigurationService,
    private val httpHelper: HttpHelper,
    private val mediaProxyService: MediaProxyService
) {
    /**
     * The `@Async` jobs which are running. A job is skipped while its last run is still going (each runs on a thread of
     * its own), e.g. a queue entry is only removed after its torrent search, which can take longer than the 30 s between two runs.
     */
    private val runningJobs: MutableSet<String> = ConcurrentHashMap.newKeySet()

    private inline fun runExclusively(job: String, block: () -> Unit) {
        if (!runningJobs.add(job)) {
            logger.debug("{} is still running, skipped", job)
            return
        }
        try {
            block()
        } finally {
            runningJobs.remove(job)
        }
    }

    init {
        // on a thread of its own: an upload takes hours and must not hold up the status updates
        multifileHosterService.onTransferReady = {
            Parallel.async {
                runCatching { checkForDownloadableTorrents() }
                    .onFailure { logger.error("download of a ready transfer failed", it) }
            }
        }
    }

    @Async
    @Scheduled(fixedRate = (SECONDS_BETWEEN_SEARCH_ENGINE_POLLING * 1000).toLong())
    fun refreshTorrentSearchEngines() {
        if (configurationService.isSearchMode()) runExclusively("refreshTorrentSearchEngines") {
            logger.debug("refreshTorrentSearchEngines()")
            torrentSearchEngineService.refreshTorrentSearchEngines()
        }
    }

    @Async
    @Scheduled(fixedRate = (SECONDS_BETWEEN_FILE_CACHE_REFRESH * 1000).toLong())
    fun refreshCloudFileServiceCache() {
        if (configurationService.isSearchMode()) runExclusively("refreshCloudFileServiceCache") {
            logger.info("refreshCloudFileServiceCache()")
            val startOfCache = System.currentTimeMillis()
            if (multifileHosterService.isRcloneInstalled()) {
                val filesCache = cacheManager.getCache("filesCache")
                val started = java.time.Instant.now()
                cloudFileService.cacheBuildStartedAt = started
                var folders = 0
                try {
                    "abcdefghijklmnopqrstuvwxyz+0".split(Regex("")).filter { it.isNotBlank() }.forEach { searchName: String ->
                        TorrentType.entries
                            .forEach { torrentType: TorrentType ->
                                val destinationPath = cloudService
                                    .buildDestinationPathWithTypeOfMediaWithoutSubFolders(searchName, torrentType)
                                filesCache?.evictIfPresent(destinationPath)
                                cloudFileService.getFilesInPath(destinationPath)
                                folders++
                            }
                        logger.info("Cache refresh done for: {}", searchName)
                    }
                    logger.info("Cache refresh done in: {}ms", System.currentTimeMillis() - startOfCache)
                    val finished = java.time.Instant.now()
                    cloudFileService.lastCacheBuild = CloudFileService.CacheBuild(finished, java.time.Duration.between(started, finished), folders)
                    cloudFileService.isCacheFilled = true
                } finally {
                    cloudFileService.cacheBuildStartedAt = null
                }
            } else {
                logger.error("rclone not installed")
            }
        }
    }

    @Async
    @Scheduled(fixedRate = (SECONDS_BETWEEN_TRANSFER_POLLING * 1000).toLong())
    fun addTransfersToDownloadQueueAndUpdateTransferStatus() {
        if (configurationService.isDownloadMode()) runExclusively("addTransfersToDownloadQueueAndUpdateTransferStatus") {
            multifileHosterService.addTransfersToDownloadQueue()
            multifileHosterService.updateTransferStatus()
        }
    }

    @Async
    @Scheduled(fixedRate = (SECONDS_BETWEEN_DOWNLOAD_POLLING * 1000).toLong())
    fun checkForDownloadableTorrents() {
        if (configurationService.isDownloadMode()) {
            multifileHosterService.checkForDownloadableTorrentsAndDownload()
        }
    }

    @Async
    @Scheduled(fixedRate = (SECONDS_BETWEEN_VERSION_CHECK * 1000).toLong(), initialDelay = 60 * 5 * 1000)
    fun checkForUpdatedVersionAndShutdownIfUpdateAvailable() {
        runExclusively("checkForUpdatedVersion") { checkForUpdatedVersionAndShutdown() }
    }

    private fun checkForUpdatedVersionAndShutdown() {
        logger.info("checkForUpdatedVersionAndShutdown()")
        val githubVersion = runCatching {
            val pageContent = httpHelper.getPage("https://api.github.com/repos/rarspace01/boat/releases/latest")
            if (Strings.isEmpty(pageContent)) null else JsonParser.parseString(pageContent).asJsonObject["name"]?.asString
        }.onFailure { logger.warn("version check failed: {}", it.message) }.getOrNull()
        if (githubVersion.isNullOrBlank()) return
        if (!isVersionUpToDate(PropertiesHelper.version, githubVersion)) {
            logger.info("Local [{}] != Github [{}]", PropertiesHelper.version, githubVersion)
            if (transferService.getAll().any { it.transferStatus == TransferStatus.UPLOADING_TO_DRIVE }) {
                logger.info("update available, but an upload is running, retrying later")
                return
            }
            logger.warn("version out of date, shutting down")
            exitProcess(0)
        }
    }

    @Async
    @Scheduled(fixedRate = (SECONDS_BETWEEN_QUEUE_POLLING * 1000).toLong())
    fun checkForQueueEntries() {
        if (cloudService.isTargetFolderReady && configurationService.isSearchMode()) runExclusively("checkForQueueEntries") {
            logger.info("checkForQueueEntryAndAddToTransfers")
            checkForQueueEntryAndAddToTransfers()
        }
    }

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

    private fun checkForQueueEntryAndAddToTransfers() {
        // the hoster is only asked for its transfers and the traffic if there is something to add
        val queue = queueService.getQueue()
        if (queue.isEmpty()) {
            logQueueWaitReason("the queue is empty")
            return
        }
        val remoteTorrents = multifileHosterService.remoteTorrents
        val numberOfActiveRemoteTorrents = remoteTorrents.count { torrent: Torrent -> torrent.remoteTransferStatus != TransferStatus.READY_TO_BE_DOWNLOADED }
        val readyTorrents = remoteTorrents.filter { torrent: Torrent -> torrent.remoteTransferStatus == TransferStatus.READY_TO_BE_DOWNLOADED }
        // finished torrents nobody downloads (the upload to the drive failed for good, or there is no transfer) don't block the queue
        val transfers = transferService.getAll()
        val torrentsWaitingForDownload = readyTorrents.filter { torrent -> isWaitingForDownload(torrent, transfers) }
        val waitReason = when {
            torrentsWaitingForDownload.isNotEmpty() ->
                "${torrentsWaitingForDownload.size} torrent(s) at the hoster wait for their download: ${torrentsWaitingForDownload.map { it.name }}"
            numberOfActiveRemoteTorrents >= MAX_QUEUE_DOWNLOADS_LIMIT ->
                "$numberOfActiveRemoteTorrents torrents are active at the hoster (limit $MAX_QUEUE_DOWNLOADS_LIMIT)"
            else -> multifileHosterService.getRemainingTrafficInMB().let { traffic ->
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
            queue.firstOrNull { !deferredEntries.containsKey(QueueEntry.idOf(it)) }?.let { mediaItem: MediaItem ->
                logger.info("picked {} ({} entries in the queue)", mediaItem, queue.size)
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
                            return
                        }
                        null
                    }
                }
                val cleanedTitle = removeSpecialCharacters(matchedMediaItem?.title.orEmpty())
                if (matchedMediaItem == null || cleanedTitle.isBlank()) {
                    logger.warn("no movie or series is called like this, removed {} from the queue without searching torrents", mediaItem)
                    removeFromQueue(mediaItem)
                    return
                }
                val selectedYear = matchedMediaItem.year?.takeIf { matchedMediaItem.type != MediaType.Series }
                val mediaType = matchedMediaItem.type?.takeIf { it != MediaType.Other }
                val remoteMediaId = (matchedMediaItem.id ?: mediaItem.id)?.ifBlank { null }

                val season = mediaItem.season
                val episode = mediaItem.episode?.takeIf { season != null }
                val torrentSearchString = cleanedTitle + (selectedYear?.let { " $it" } ?: "") +
                        (season?.let { " S%02d".format(it) + (episode?.let { e -> "E%02d".format(e) } ?: "") } ?: "")
                val existingFiles = if (season == null) {
                    cloudService.findExistingFiles(listOfNotNull(cleanedTitle, remoteMediaId))
                } else {
                    // other seasons of the show don't count, only the folder of this one
                    cloudService.findExistingFiles(listOf(remoteMediaId ?: cleanedTitle))
                        .filter { it.contains("/Season $season/") }
                        .filter { episode == null || SeasonRelease.isEpisode(it.substringAfterLast('/'), season, episode) }
                }
                if (existingFiles.isEmpty()) {
                    val imdbId = mediaProxyService.seriesImdbIdOf(remoteMediaId, mediaType)
                    val search = torrentSearchEngineService.search(torrentSearchString, imdbId)
                    if (!search.couldSearch) {
                        // no engine answered, that says nothing about the torrents of the entry
                        logger.warn("[{}] couldn't be searched, {} stays in the queue and is tried again in {} min",
                            torrentSearchString, mediaItem, WAIT_AFTER_FAILED_SEARCH.toMinutes())
                        defer(mediaItem, now.plus(WAIT_AFTER_FAILED_SEARCH))
                        return
                    }
                    val found = search.torrents
                    val torrents = when {
                        season == null -> found
                        episode != null -> found.filter { SeasonRelease.isEpisode(TorrentHelper.extractTorrentName(it), season, episode) }
                        else -> found.filter { SeasonRelease.isSeason(TorrentHelper.extractTorrentName(it), season) }
                    }
                    when (val result = multifileHosterService.addQueuedTorrentToTransfer(torrents, remoteMediaId, mediaType, season)) {
                        is QueuedTorrentResult.Added -> logger.info("added [{}] for [{}] to {}", result.torrent.name, torrentSearchString, result.hoster)
                        QueuedTorrentResult.WaitsForTrafficOfCachedHoster -> {
                            logger.info("[{}] is only cached without seeders, at hosters without enough traffic, it stays in the queue for {}h",
                                    torrentSearchString, WAIT_FOR_CACHED_HOSTER.toHours())
                            defer(mediaItem, now.plus(WAIT_FOR_CACHED_HOSTER))
                            return
                        }
                        QueuedTorrentResult.NothingDownloadable ->
                            logger.warn("no torrent found for [{}], removed {} from the queue", torrentSearchString, mediaItem)
                    }
                } else {
                    logger.warn("Looks like Torrent was already downloaded, skipped {} - matched files: {}", mediaItem, existingFiles)
                }
                removeFromQueue(mediaItem)
            }
        }
    }

    private fun removeFromQueue(mediaItem: MediaItem) {
        queueService.remove(mediaItem)
    }

    @Scheduled(fixedRate = (SECONDS_BETWEEN_CLEAR_TRANSFER_POLLING * 1000).toLong())
    fun clearTransferAndTorrentsWithErrors() {
        if (configurationService.isDownloadMode()) {
            logger.info("clearTransferTorrents()")
            val transfers = transferService.getAll()
            val remoteTorrents = multifileHosterService.remoteTorrents
            remoteTorrents
                .filter { torrent: Torrent -> isTorrentStuckOnError(torrent) }
                // the error stays visible at the hoster as long as it does at the transfer
                .filter { torrent: Torrent -> transfers.none { it.remoteId == torrent.remoteId && it.transferStatus.isError() && !isTransferObsolete(it) } }
                .forEach { torrent: Torrent -> multifileHosterService.delete(torrent) }
            transfers.forEach { transfer ->
                val torrent = remoteTorrents.firstOrNull { belongsTo(transfer, it) }
                // no torrent of a hoster at all might be a failure of that hoster, then it isn't known what is still there
                val atHoster = when {
                    torrent != null -> true
                    remoteTorrents.any { it.source == transfer.source } -> false
                    else -> null
                }
                if (isTransferObsolete(transfer, atHoster)) {
                    // the files of a failed upload or a stalled download go with it, torrents in error are deleted above
                    if (torrent != null && !isTorrentStuckOnError(torrent)) multifileHosterService.delete(torrent)
                    transferService.delete(transfer)
                }
            }
        }
    }

    private fun isTorrentStuckOnError(torrent: Torrent): Boolean {
        return torrent.remoteTransferStatus == TransferStatus.ERROR
    }

    companion object {
        /** How long a transfer in error (and its torrent at the hoster) is kept before the cleanup removes it. */
        internal const val ERROR_VISIBLE_HOURS = 24L

        /** True if [githubVersion] is the local version, ignoring that `1.2.1` is a prefix of `1.2.10`. */
        internal fun isVersionUpToDate(localVersion: String?, githubVersion: String): Boolean =
            localVersion != null && Regex("(?<![0-9.])" + Regex.escape(githubVersion) + "(?![0-9.])").containsMatchIn(localVersion)

        /** How long a transfer whose upload to the drive failed for good is kept (with its files at the hoster) for a restart. */
        internal val FAILED_UPLOAD_KEPT: Duration = Duration.ofDays(7)

        /** A download at the hoster which didn't change for this long is stalled (e.g. no seeders), it is removed. */
        internal val STALLED_AT_HOSTER: Duration = Duration.ofDays(3)

        /**
         * Whether the cleanup removes the transfer. [atHoster] tells if its hoster still has its torrent, null if that
         * isn't known. A transfer is only saved when something changed, so [Transfer.updated] is its last change:
         * - errors are kept visible for [ERROR_VISIBLE_HOURS],
         * - a failed upload for [FAILED_UPLOAD_KEPT], so it can be restarted (its files at the hoster go with it),
         * - a transfer waiting in [TransferStatus.ADDED] for traffic for 7 days,
         * - a finished one at the hoster waits for traffic or space as long as it takes, a download at the hoster which
         *   didn't change for [STALLED_AT_HOSTER] is stalled,
         * - one whose torrent is gone from the hoster for a day.
         */
        internal fun isTransferObsolete(transfer: Transfer, atHoster: Boolean? = null, now: Instant = Instant.now()): Boolean {
            // e.g. no seeders found, the error stays visible for a while before it is cleaned up
            if (transfer.transferStatus.isError()) return (transfer.errorSince ?: transfer.updated).isBefore(now.minus(ERROR_VISIBLE_HOURS, ChronoUnit.HOURS))
            fun unchangedFor(duration: Duration) = transfer.updated.isBefore(now.minus(duration))
            return when (transfer.transferStatus) {
                TransferStatus.UPLOAD_TO_DRIVE_FAILED -> unchangedFor(FAILED_UPLOAD_KEPT)
                TransferStatus.ADDED -> unchangedFor(Duration.ofDays(7))
                // saved every few seconds while the upload runs, the hoster isn't asked for these
                TransferStatus.SERVER_ERROR, TransferStatus.UPLOADING_TO_DRIVE -> unchangedFor(Duration.ofDays(1))
                else -> when (atHoster) {
                    true -> transfer.transferStatus != TransferStatus.READY_TO_BE_DOWNLOADED && unchangedFor(STALLED_AT_HOSTER)
                    false -> unchangedFor(Duration.ofDays(1))
                    null -> false
                }
            }
        }

        /** Whether the [torrent] at a hoster is the one of the [transfer]: at its hoster, by the remote id or the info hash. */
        internal fun belongsTo(transfer: Transfer, torrent: Torrent): Boolean =
            transfer.source == torrent.source &&
                    ((transfer.remoteId != null && transfer.remoteId == torrent.remoteId) ||
                            (torrent.torrentId.isNotEmpty() && transfer.uri.lowercase().contains(torrent.torrentId.lowercase())))

        /**
         * True if a transfer will download the finished [torrent]: one in [TransferStatus.READY_TO_BE_DOWNLOADED] or
         * already uploading. Its files stay at the hoster if the upload failed for good, and without a transfer nothing
         * downloads it at all.
         */
        internal fun isWaitingForDownload(torrent: Torrent, transfers: List<Transfer>): Boolean =
            transfers.any { transfer ->
                transfer.transferStatus in listOf(TransferStatus.READY_TO_BE_DOWNLOADED, TransferStatus.UPLOADING_TO_DRIVE) &&
                        ((transfer.remoteId != null && transfer.remoteId == torrent.remoteId) ||
                                (torrent.torrentId.isNotEmpty() && transfer.uri.lowercase().contains(torrent.torrentId.lowercase())))
            }

        private fun isMatched(mediaItem: MediaItem) =
            !mediaItem.id.isNullOrBlank() && mediaItem.type != null && mediaItem.type != MediaType.Other

        const val MIN_GB_FOR_QUEUE = 150
        private val WAIT_FOR_CACHED_HOSTER: Duration = Duration.ofHours(1)

        /** An entry whose search or lookup failed (engines or TMDB/TVDB down) is tried again after this. */
        internal val WAIT_AFTER_FAILED_SEARCH: Duration = Duration.ofMinutes(15)
        const val MAX_QUEUE_DOWNLOADS_LIMIT = 20
        private const val SECONDS_BETWEEN_DOWNLOAD_POLLING = 30
        private const val SECONDS_BETWEEN_TRANSFER_POLLING = 30
        private const val SECONDS_BETWEEN_VERSION_CHECK = 60 * 60
        private const val SECONDS_BETWEEN_QUEUE_POLLING = 30
        private const val SECONDS_BETWEEN_SEARCH_ENGINE_POLLING = 240
        private const val SECONDS_BETWEEN_CLEAR_TRANSFER_POLLING = 3600
        private const val SECONDS_BETWEEN_FILE_CACHE_REFRESH = 60 * 60 * 6
        private val logger by LoggerDelegate()
    }
}