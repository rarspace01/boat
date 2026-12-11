package boat.multifileHoster

import boat.ContentRenamer
import boat.info.CloudFileService
import boat.info.CloudService
import boat.info.MediaItem
import boat.info.MediaProxyService
import boat.info.MediaType
import boat.mapper.TorrentMapper
import boat.model.Transfer
import boat.model.TransferStatus
import boat.model.TransferType
import boat.rename.LibraryPaths
import boat.rename.ReleaseMatcher
import boat.services.TransferService
import boat.torrent.HttpUser
import boat.torrent.Torrent
import boat.torrent.TorrentFile
import boat.torrent.TorrentHelper
import boat.torrent.TorrentType
import boat.utilities.HttpHelper
import boat.utilities.LoggerDelegate
import boat.utilities.Parallel
import boat.utilities.RcloneUploader
import boat.utilities.PropertiesHelper
import boat.utilities.StringUtil
import jakarta.annotation.PostConstruct
import org.apache.logging.log4j.util.Strings
import org.springframework.cache.CacheManager
import org.springframework.dao.OptimisticLockingFailureException
import org.springframework.stereotype.Service
import java.io.File
import java.time.Duration
import java.time.Instant
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.function.Consumer
import java.util.regex.Pattern

@Service
class MultifileHosterService(
        httpHelper: HttpHelper,
        private val transferService: TransferService,
        private val cloudService: CloudService,
        private val cacheManager: CacheManager,
        private val cloudFileService: CloudFileService,
        private val mediaProxyService: MediaProxyService,
        private val contentRenamer: ContentRenamer = ContentRenamer(mediaProxyService),
        private val rcloneUploader: RcloneUploader = RcloneUploader(),
) : HttpUser(httpHelper) {
    private val isDownloadInProgress = AtomicBoolean(false)

    /** Transfers already logged as too big for the free space, so the poll doesn't log them every time. */
    private val transfersWaitingForSpace = ConcurrentHashMap.newKeySet<String>()
    private val releaseMatcher = ReleaseMatcher(mediaProxyService)
    @Volatile
    private var isRcloneInstalled: Boolean? = null
    private var rcloneCheckedAtNanos = 0L
    private val multifileHosterList: List<MultifileHoster> = createMultifileHosters(httpHelper, PropertiesHelper::getProperty)
    private val multifileHosterListForDownloads: List<MultifileHoster> = multifileHosterList

    /** How long [remoteTorrents] reuses the list of the hosters, shorter in tests. */
    internal var remoteTorrentsCacheNanos: Long = TimeUnit.SECONDS.toNanos(REMOTE_TORRENTS_CACHE_SECONDS)

    /** How often live rclone progress callbacks are saved to the transfer repository. */
    internal var progressUpdateIntervalNanos: Long = TimeUnit.SECONDS.toNanos(5)

    private val localStatusStorage = ConcurrentHashMap<String, String>()

    /** Called when [updateTransferStatus] finds a transfer which just became ready, so its upload can start right away. */
    var onTransferReady: () -> Unit = {}

    @Volatile
    var activeTorrents: List<Torrent> = emptyList()

    fun getCachedStateOfTorrents(returnResults: List<Torrent>): List<Torrent> {
        multifileHosterList.forEach(
                Consumer { multifileHoster: MultifileHoster ->
                    multifileHoster.enrichCacheStateOfTorrents(
                            returnResults
                    )
                }
        )
        return returnResults
    }

    /**
     * A torrent the user picked: to the hoster with the lowest prio among those with enough traffic left. A cached one
     * without seeders can only come from a hoster which has it cached: it goes there if that one has the traffic for
     * it, otherwise it isn't added (false), the caller can queue its title instead.
     */
    fun addTorrentToTransfer(torrent: Torrent, remoteMediaId: String? = null, mediaType: MediaType? = null): Boolean {
        val hoster = if (torrent.cached.isNotEmpty() && torrent.seeder <= 0) {
            cachedHosterWithTrafficFor(torrent, minimumTrafficInMB = 0.0) ?: run {
                log.info("[{}] is cached at {} without seeders, but there is not enough traffic left there: {}",
                        torrent.name, torrent.cached, getRemainingTrafficInMBByHoster())
                return false
            }
        } else {
            selectHosterByPrio(torrent)
        }
        saveTransfer(torrent, hoster, remoteMediaId, mediaType)
        return true
    }

    /** What [addQueuedTorrentToTransfer] did with the torrents found for an entry of the queue. */
    sealed interface QueuedTorrentResult {
        data class Added(val torrent: Torrent, val hoster: String) : QueuedTorrentResult

        /** Only cached torrents without seeders, at hosters without enough traffic: the entry should wait. */
        data object WaitsForTrafficOfCachedHoster : QueuedTorrentResult
        data object NothingDownloadable : QueuedTorrentResult
    }

    /**
     * The best of the [torrents] (sorted, best first) for an entry of the queue, and its hoster:
     * - cached at a hoster with [MIN_TRAFFIC_FOR_CACHED_MB] left (and enough for it): there,
     * - otherwise with seeders: the hoster with the most traffic left, so the queue doesn't use up the traffic of one.
     * A cached torrent without seeders can only come from a hoster which has it cached, so without one that has
     * enough traffic it is skipped for the next.
     */
    fun addQueuedTorrentToTransfer(
        torrents: List<Torrent>, remoteMediaId: String? = null, mediaType: MediaType? = null, season: Int? = null,
    ): QueuedTorrentResult {
        var waitsForCachedHoster = false
        for (torrent in torrents) {
            val cachedHoster = cachedHosterWithTrafficFor(torrent, MIN_TRAFFIC_FOR_CACHED_MB)
            val hoster = cachedHoster ?: if (torrent.seeder > 0) hosterWithTheMostTraffic() else null
            if (hoster == null) {
                if (torrent.cached.isNotEmpty()) waitsForCachedHoster = true
                log.info("skipped [{}] for the queue: no seeders, and no hoster with it cached has enough traffic (cached at {})", torrent.name, torrent.cached)
                continue
            }
            log.info("queued torrent [{}] goes to {}{} (traffic left: {})", torrent.name, hoster.getName(),
                    if (cachedHoster != null) ", cached there" else "", getRemainingTrafficInMBByHoster())
            saveTransfer(torrent, hoster, remoteMediaId, mediaType, season)
            return QueuedTorrentResult.Added(torrent, hoster.getName())
        }
        return if (waitsForCachedHoster) QueuedTorrentResult.WaitsForTrafficOfCachedHoster else QueuedTorrentResult.NothingDownloadable
    }

    /** Whether a hoster which has the torrent cached has the traffic for it. */
    fun canTakeCached(torrent: Torrent): Boolean = cachedHosterWithTrafficFor(torrent, minimumTrafficInMB = 0.0) != null

    /** The hoster with the most traffic left among those which have the torrent cached and more than it needs. */
    private fun cachedHosterWithTrafficFor(torrent: Torrent, minimumTrafficInMB: Double): MultifileHoster? {
        if (torrent.cached.isEmpty()) return null
        val trafficByHoster = getRemainingTrafficInMBByHoster()
        val sizeInMB = torrent.getByteSize() / 1024.0 / 1024.0
        return multifileHosterList
                .filter { torrent.cached.contains(it.getName()) }
                .map { it to (trafficByHoster[it.getName()] ?: 0.0) }
                .filter { (_, traffic) -> traffic >= minimumTrafficInMB && traffic > sizeInMB }
                .maxByOrNull { (_, traffic) -> traffic }
                ?.first
    }

    private fun hosterWithTheMostTraffic(): MultifileHoster {
        val trafficByHoster = getRemainingTrafficInMBByHoster()
        return multifileHosterList.maxBy { trafficByHoster[it.getName()] ?: 0.0 }
    }

    private fun selectHosterByPrio(torrent: Torrent): MultifileHoster {
        val trafficByHoster = getRemainingTrafficInMBByHoster()
        val sizeInMB = torrent.getByteSize() / 1024.0 / 1024.0
        // enough for this torrent and some more
        val listOfMultiHostersWithTrafficLeft = multifileHosterList.filter { multifileHoster ->
            val traffic = trafficByHoster[multifileHoster.getName()] ?: 0.0
            traffic > MIN_TRAFFIC_FOR_NEW_TRANSFER_MB && traffic > sizeInMB
        }
        val potentialMultiHosters = listOfMultiHostersWithTrafficLeft.ifEmpty { multifileHosterList }
        return potentialMultiHosters.minByOrNull { it.getPrio() } ?: potentialMultiHosters.first()
    }

    private fun saveTransfer(torrent: Torrent, selectedMultiFileHosterSource: MultifileHoster, remoteMediaId: String?, mediaType: MediaType?, season: Int? = null) {
        val hosterName = TorrentHelper.extractTorrentName(torrent)
        val mediaItem = remoteMediaId?.let { mediaProxyService.findByRemoteMediaId(it, hosterName, mediaType) }
        val transfer = Transfer(
                name = Transfer.buildName(mediaItem?.title, hosterName),
                transferType = extractType(torrent.magnetUri),
                transferStatus = TransferStatus.ADDED,
                source = selectedMultiFileHosterSource.getName(),
                uri = torrent.magnetUri,
                remoteMediaId = remoteMediaId,
                mediaType = mediaItem?.type ?: mediaType,
                sizeInBytes = torrent.getByteSize(),
                season = season,
        )
        transferService.save(transfer)
    }

    private fun extractType(magnetUri: String?): TransferType {
        if (magnetUri?.contains("btih:") == true) {
            return TransferType.TORRENT
        }
        return TransferType.URL
    }

    /**
     * A new process uploads nothing: a transfer still marked as uploading was interrupted by a restart (e.g. the
     * deployment calls `/boat/shutdown`). Without this it would never be uploaded nor matched again.
     */
    @PostConstruct
    fun resumeInterruptedUploads() {
        runCatching {
            transferService.getAll().filter { it.transferStatus == TransferStatus.UPLOADING_TO_DRIVE }.forEach { transfer ->
                log.warn("upload interrupted by a restart, uploading again: {}", transfer)
                transfer.transferStatus = TransferStatus.READY_TO_BE_DOWNLOADED
                transfer.progressInPercentage = 0.0
                transfer.eta = Duration.ZERO
                transfer.speedBytesPerSecond = 0
                transfer.feedbackMessage = "upload interrupted by a restart"
                transferService.save(transfer)
            }
        }.onFailure { log.error("could not check for interrupted uploads: {}", it.message) }
    }

    @Synchronized
    fun addTransfersToDownloadQueue() {
        // filter for traffic left
        val transfersToBeDownloaded = transferService.getAll()
                .filter { transfer -> TransferStatus.ADDED == transfer.transferStatus || isServerErrorRetryDue(transfer) }
                .filter { transfer -> multifileHosterListForDownloads.any { multifileHoster -> multifileHoster.getName() == transfer.source } }
        multifileHosterListForDownloads.forEach { multifileHoster ->
            val transfersForHoster = transfersToBeDownloaded.filter { transfer -> transfer.source == multifileHoster.getName() }
            transfersForHoster.forEach { transfer ->
                val addTransferResult = multifileHoster.addTorrentToDownloadQueue(TorrentMapper.mapTransferToTorrent(transfer))
                forgetRemoteTorrents()
                val addTorrentToQueueMessage = addTransferResult.message
                if (addTorrentToQueueMessage.contains("error")) {
                    log.error("addTorrentToQueueMessage error: {} for transfer {}", addTorrentToQueueMessage, transfer)
                }
                // the hoster has it now, this must not get lost if the transfer changed meanwhile
                saveWith(transfer) { current ->
                    current.feedbackMessage = addTorrentToQueueMessage
                    if (addTorrentToQueueMessage.contains("error")) {
                        if (addTorrentToQueueMessage.contains("You already added this job")) {
                            current.transferStatus = TransferStatus.ERROR
                        } else {
                            handleRejectedByHoster(current)
                        }
                    } else {
                        current.failedAddsToHoster = 0
                        current.remoteId = addTransferResult.remoteId ?: extractRemoteIdFromMessage(current)
                        current.transferStatus = TransferStatus.ADDED_TO_MULTIHOSTER
                    }
                }
            }
        }
        // once for all added transfers, it asks the hoster for its whole list
        if (transfersToBeDownloaded.isNotEmpty()) updateTransferStatus()
    }

    fun extractRemoteIdFromMessage(transfer: Transfer): String? {
        if (Strings.isNotEmpty(transfer.feedbackMessage)) {
            val pattern = Pattern.compile("\"id\":\"([^\"]+)\"")
            transfer.feedbackMessage?.let {
                val matcher = pattern.matcher(it)
                if (matcher.find()) {
                    return matcher.group(1)
                }
            }

        }
        return null
    }

    /**
     * The torrents at the multifilehosters. The status, the queue, the uploads and the cleanup all ask for them, each is
     * an API call per hoster: the list is reused for [REMOTE_TORRENTS_CACHE_SECONDS] and asked for again after boat added
     * or deleted a torrent. Every caller gets copies, some change the torrents they get.
     */
    val remoteTorrents: List<Torrent>
        get() {
            val cached = cachedRemoteTorrents
            val now = System.nanoTime()
            val torrents = if (cached != null && now - cached.first < remoteTorrentsCacheNanos) {
                cached.second
            } else {
                Parallel.all(multifileHosterListForDownloads.map { multifileHoster -> { multifileHoster.getRemoteTorrents() } })
                    .flatten().also { cachedRemoteTorrents = now to it }
            }
            return torrents.map { it.copy(cached = it.cached.toMutableList(), fileList = it.fileList.toList()) }
        }

    @Volatile
    private var cachedRemoteTorrents: Pair<Long, List<Torrent>>? = null

    /** The torrents at the hosters changed, the next [remoteTorrents] asks them again. */
    private fun forgetRemoteTorrents() {
        cachedRemoteTorrents = null
    }

    private fun isSingleFileDownload(torrentFiles: List<TorrentFile>): Boolean {
        var sumFileSize = 0L
        var biggestFileYet = 0L
        for (torrentFile in torrentFiles) {
            if (torrentFile.filesize > biggestFileYet) {
                biggestFileYet = torrentFile.filesize
            }
            sumFileSize += torrentFile.filesize
        }
        // if maxfilesize >90% sumSize --> Singlefile
        return biggestFileYet > 0.9 * sumFileSize
    }

    /**
     * Asking the multifilehosters costs HTTP calls and this is needed very often, so the sum is reused for
     * [TRAFFIC_CACHE_SECONDS].
     */
    fun getRemainingTrafficInMB(): Double = getRemainingTrafficInMBByHoster().values.sum()

    /** The traffic left at each multifilehoster by its name, reused for [TRAFFIC_CACHE_SECONDS]. */
    fun getRemainingTrafficInMBByHoster(): Map<String, Double> {
        val cached = cachedRemainingTraffic
        val now = System.nanoTime()
        if (cached != null && now - cached.first < TimeUnit.SECONDS.toNanos(TRAFFIC_CACHE_SECONDS)) {
            return cached.second
        }
        val remainingTraffic = Parallel.all(multifileHosterList.map { multifileHoster ->
            { multifileHoster.getName() to multifileHoster.getRemainingTrafficInMB() }
        }).toMap()
        cachedRemainingTraffic = now to remainingTraffic
        return remainingTraffic
    }

    @Volatile
    private var cachedRemainingTraffic: Pair<Long, Map<String, Double>>? = null

    private fun getFilesFromTorrent(torrentToBeDownloaded: Torrent): List<TorrentFile> {
        val hoster = multifileHosterList.firstOrNull { multifileHoster: MultifileHoster -> multifileHoster.getName() == torrentToBeDownloaded.source }
        return if (hoster != null) {
            hoster.getFilesFromTorrent(torrentToBeDownloaded)
        } else {
            log.error("no MFH Files present to be downloaded")
            ArrayList()
        }
    }

    private fun getMainFileURLFromTorrent(torrentFiles: List<TorrentFile>): TorrentFile {
        // iterate over and check for One File Torrent
        var biggestFileYet: TorrentFile = torrentFiles[0]
        for (torrentFile in torrentFiles) {
            if (torrentFile.filesize > biggestFileYet.filesize) {
                biggestFileYet = torrentFile
            }
        }
        return biggestFileYet
    }

    fun delete(torrent: Torrent) {
        val hoster = multifileHosterList.firstOrNull { multifileHoster: MultifileHoster -> multifileHoster.getName() == torrent.source }
        if (hoster != null) {
            log.info("Deleting torrent: {}", torrent)
            hoster.delete(torrent)
            forgetRemoteTorrents()
        } else {
            log.error("Deletion of Torrent not possible: {}", torrent.toString())
        }
    }

    /**
     * Deletes a transfer and its torrent at the multifilehoster. Returns a message for the user.
     */
    fun deleteTransfer(transferId: String): String {
        val transfer = transferService.getById(transferId) ?: return "transfer not found"
        if (transfer.transferStatus == TransferStatus.UPLOADING_TO_DRIVE) {
            return "${transfer.name} is uploading to the drive, try again when it's done"
        }
        findRemoteTorrent(transfer)?.let { delete(it) }
        transferService.delete(transfer)
        return "deleted ${transfer.name}"
    }

    /**
     * Restarts a transfer: if the multifilehoster still has the files ready, they are uploaded to the drive again
     * (they only exist there), otherwise the torrent is removed at the multifilehoster and added again, to the hoster
     * [selectHosterForRestart] picks now. Returns a message for the user.
     */
    fun restartTransfer(transferId: String): String {
        val transfer = transferService.getById(transferId) ?: return "transfer not found"
        if (transfer.transferStatus == TransferStatus.UPLOADING_TO_DRIVE) {
            return "${transfer.name} is uploading to the drive, try again when it's done"
        }
        val remoteTorrent = findRemoteTorrent(transfer)
        transfer.failedUploadsToDrive = 0
        transfer.failedAddsToHoster = 0
        transfer.progressInPercentage = 0.0
        transfer.eta = Duration.ZERO
        transfer.speedBytesPerSecond = 0
        val message = if (remoteTorrent?.remoteTransferStatus == TransferStatus.READY_TO_BE_DOWNLOADED) {
            transfer.transferStatus = TransferStatus.READY_TO_BE_DOWNLOADED
            "restarted ${transfer.name}, uploading to the drive again"
        } else {
            remoteTorrent?.let { delete(it) }
            transfer.remoteId = null
            transfer.transferStatus = TransferStatus.ADDED
            val previousSource = transfer.source
            transfer.source = selectHosterForRestart(transfer).getName()
            if (transfer.source == previousSource) {
                "restarted ${transfer.name}, adding to ${transfer.source} again"
            } else {
                "restarted ${transfer.name}, adding to ${transfer.source} instead of $previousSource"
            }
        }
        transfer.feedbackMessage = message
        return try {
            transferService.save(transfer)
            message
        } catch (e: OptimisticLockingFailureException) {
            "${transfer.name} changed meanwhile, try again"
        }
    }

    /**
     * Nothing is left at the old hoster, so the transfer may go elsewhere: to the hoster which has the torrent cached
     * and enough traffic for it, otherwise by prio among those with enough traffic left ([selectHosterByPrio]).
     * The cache check is a request to the hosters, if it fails the torrent counts as not cached.
     */
    private fun selectHosterForRestart(transfer: Transfer): MultifileHoster {
        val torrent = TorrentMapper.mapTransferToTorrent(transfer).apply { sizeInMB = transfer.sizeInBytes / 1024.0 / 1024.0 }
        runCatching { getCachedStateOfTorrents(listOf(torrent)) }
                .onFailure { log.warn("could not check the cache state of {}: {}", transfer.name, it.message) }
        return cachedHosterWithTrafficFor(torrent, minimumTrafficInMB = 0.0)
                ?: selectHosterByPrio(torrent)
    }

    private fun findRemoteTorrent(transfer: Transfer): Torrent? {
        val hoster = multifileHosterList.firstOrNull { it.getName() == transfer.source } ?: return null
        val infoHash = Torrent.of(transfer.uri).infoHash
        return hoster.getRemoteTorrents().firstOrNull { remoteTorrent ->
            (!transfer.remoteId.isNullOrEmpty() && remoteTorrent.remoteId == transfer.remoteId) ||
                    (infoHash != null && remoteTorrent.infoHash == infoHash)
        }
    }

    fun getActiveMultifileHosters(): List<MultifileHoster> {
        return multifileHosterList
    }

    fun getActiveMultifileHosterForDownloads(): List<MultifileHoster> {
        return multifileHosterListForDownloads
    }

    fun updateTransferStatus() {
        // read once per check, also for the log of the torrents without a transfer
        val allTransfers = transferService.getAll()
        val transfers = allTransfers
                .filter { transfer -> multifileHosterListForDownloads.any { multifileHoster -> multifileHoster.getName() == transfer.source } }
                // the multifilehoster still reports these as ready, which would start the download again
                .filter { transfer -> transfer.transferStatus !in listOf(TransferStatus.UPLOADING_TO_DRIVE, TransferStatus.UPLOADED, TransferStatus.UPLOAD_TO_DRIVE_FAILED) }
        val readyBefore = transfers.filter { it.transferStatus == TransferStatus.READY_TO_BE_DOWNLOADED }.map { it.id }.toSet()
        val matchedTransfers = mutableListOf<Transfer>()
        val matchedTorrents = mutableListOf<Torrent>()
        val torrentsForDownload = remoteTorrents
        matchTransfersAndTorrentsByIdAndUpdateStatus(torrentsForDownload, transfers, matchedTransfers, matchedTorrents)

        fun unmatchedTransfers(): List<Transfer> {
            val matchedIds = matchedTransfers.mapTo(HashSet()) { it.id }
            return transfers.filter { it.id !in matchedIds }
        }
        fun unmatchedTorrents(): List<Torrent> {
            val matchedIds = matchedTorrents.mapTo(HashSet()) { it.torrentId }
            return torrentsForDownload.filter { it.torrentId !in matchedIds }
        }

        // the names must be the same first, then up to two words may differ
        for (maxDiff in listOf(0, 2)) {
            if (unmatchedTorrents().isEmpty() || unmatchedTransfers().isEmpty()) break
            unmatchedTorrents().forEach { torrent ->
                transfers.find { transfer ->
                    matchedTransfers.none { it.id == transfer.id } && TransferMatching.isAtTheHosterOf(transfer, torrent) &&
                            TransferMatching.transferMatchedTorrentByName(transfer, torrent, maxDiff)
                }?.also { transfer ->
                    updateTransferFromTorrent(transfer, torrent)
                    matchedTransfers.add(transfer)
                    matchedTorrents.add(torrent)
                } ?: also {
                    log.warn("no transfer for torrent found after name match: {}", torrent)
                }
            }
        }
        unmatchedTorrents().forEach { torrent ->
            // the transfers which are left out on purpose, so the log tells why a torrent has none
            allTransfers.filter { it !in transfers && it.remoteId != null && it.remoteId == torrent.remoteId && TransferMatching.isAtTheHosterOf(it, torrent) }.forEach {
                log.warn("torrent {} belongs to transfer {} in status {}", torrent.name, it.name, it.transferStatus)
            }
        }
        if (unmatchedTransfers().isNotEmpty() || unmatchedTorrents().isNotEmpty()) {
            log.warn("listOfUnmatchedTransfers: [{}]", unmatchedTransfers())
            log.warn("listOfUnmatchedTorrents: [{}]", unmatchedTorrents())
        }
        if (matchedTransfers.any { it.transferStatus == TransferStatus.READY_TO_BE_DOWNLOADED && it.id !in readyBefore }) {
            onTransferReady()
        }
    }

    /**
     * Only saved if something changed: [Transfer.updated] then tells the last change, which orders the waiting uploads
     * (a failed one goes after the others) and tells a stalled download at the hoster ([boat.DownloadMonitor.isTransferObsolete]).
     */
    private fun updateTransferFromTorrent(transfer: Transfer, torrent: Torrent) {
        val before = transfer.copy()
        transfer.transferStatus = torrent.remoteTransferStatus
        transfer.progressInPercentage = torrent.remoteProgressInPercent
        transfer.updateHosterName(TorrentHelper.resolveDownloadName(torrent, transfer.hosterName()))
        transfer.eta = torrent.eta
        transfer.speedBytesPerSecond = torrent.speedBytesPerSecond
        transfer.remoteId = torrent.remoteId
        if (transfer == before) return
        try {
            transferService.save(transfer)
        } catch (e: OptimisticLockingFailureException) {
            // e.g. its upload started or ended meanwhile, the next status update looks at it again
            log.debug("transfer {} changed meanwhile, its status is updated the next time", transfer.id)
        }
    }

    /**
     * Applies [change] to the [transfer] and saves it. If the transfer was changed by someone else since it was read,
     * the change is applied to the current one ([updateTransfer]). Null if it was deleted meanwhile.
     */
    private fun saveWith(transfer: Transfer, change: (Transfer) -> Unit): Transfer? {
        change(transfer)
        return try {
            transferService.save(transfer)
            transfer
        } catch (e: OptimisticLockingFailureException) {
            updateTransfer(transfer.id, change)
        }
    }

    /**
     * Reads the transfer, applies [change] and saves it, read and changed again if someone else saved it in between.
     * Null if it doesn't exist (anymore) or kept changing.
     */
    private fun updateTransfer(id: String, change: (Transfer) -> Unit): Transfer? {
        repeat(MAX_UPDATE_ATTEMPTS) {
            val transfer = transferService.getById(id) ?: return null
            change(transfer)
            try {
                transferService.save(transfer)
                return transfer
            } catch (e: OptimisticLockingFailureException) {
                log.debug("transfer {} changed meanwhile, reading it again", id)
            }
        }
        log.warn("transfer {} kept changing, gave up updating it", id)
        return null
    }

    private fun matchTransfersAndTorrentsByIdAndUpdateStatus(
            torrentsForDownload: List<Torrent>,
            transfers: List<Transfer>,
            matchedTransfers: MutableList<Transfer>,
            matchedTorrents: MutableList<Torrent>
    ) {
        torrentsForDownload.forEach { torrent ->
            transfers.find { transfer ->
                TransferMatching.isAtTheHosterOf(transfer, torrent) && (
                        transfer.uri.lowercase().contains(torrent.torrentId.lowercase()) ||
                        transfer.remoteId != null && transfer.remoteId == torrent.remoteId ||
                        TransferMatching.transferMatchedTorrentBySource(transfer, torrent))
            }
                    ?.also { transfer ->
                        updateTransferFromTorrent(transfer, torrent)
                        matchedTransfers.add(transfer)
                        matchedTorrents.add(torrent)
                    } ?: also {
                log.warn("no transfer for torrent found: {}", torrent)
            }
        }
    }

    /**
     * Uploads the waiting transfers one after another. It stops after a failed one, which is retried at the next check
     * and not right away.
     */
    fun checkForDownloadableTorrentsAndDownload() {
        if (isRcloneInstalled() && cloudService.isTargetFolderReady && isDownloadInProgress.compareAndSet(false, true)) {
            try {
                val uploaded = mutableSetOf<String>()
                do {
                    val transferId = checkForDownloadableTorrentsAndDownloadTheFirst()
                    // a transfer which is still there after its upload is not uploaded again in this run
                } while (transferId != null && uploaded.add(transferId) && cloudService.isTargetFolderReady)
            } finally {
                isDownloadInProgress.set(false)
            }
        }
    }

    /** The id of the transfer which was uploaded, null if there was none or it failed. */
    internal fun checkForDownloadableTorrentsAndDownloadTheFirst(): String? {
        val transferToBeDownloaded = getTransferToBeDownloaded()
        if (transferToBeDownloaded != null) {
            val remoteTorrentsList = remoteTorrents
            val remoteTorrent = remoteTorrentsList.firstOrNull {
                TransferMatching.isAtTheHosterOf(transferToBeDownloaded, it) && (it.remoteId == transferToBeDownloaded.remoteId ||
                        (transferToBeDownloaded.uri.isNotEmpty() && transferToBeDownloaded.uri.lowercase(Locale.ROOT).contains(it.torrentId.lowercase(Locale.ROOT))))
            } ?: TorrentMapper.mapTransferToTorrent(transferToBeDownloaded)

            if (remoteTorrent.source.isEmpty()) {
                remoteTorrent.source = transferToBeDownloaded.source
            }
            if (remoteTorrent.remoteId.isEmpty()) {
                remoteTorrent.remoteId = transferToBeDownloaded.remoteId ?: ""
            }

            var wasDownloadSuccessful = false
            try {
                val mediaItem = (transferToBeDownloaded.remoteMediaId?.let {
                    mediaProxyService.findByRemoteMediaId(it, transferToBeDownloaded.hosterName(), transferToBeDownloaded.mediaType)
                }
                    ?: transferToBeDownloaded.remoteMediaId?.let { mediaProxyService.search(it, transferToBeDownloaded.mediaType).firstOrNull() }
                    // without an id only a confident match of name and year, otherwise the download keeps its own name
                    ?: releaseMatcher.match(transferToBeDownloaded.hosterName(), transferToBeDownloaded.mediaType))

                val filesFromTorrent = getFilesFromTorrent(remoteTorrent)
                if (filesFromTorrent.isEmpty()) {
                    // might be a temporary hoster failure, so it is retried like a failed upload, but not forever
                    log.warn("No files found to download for transfer: {}", transferToBeDownloaded)
                    handleFailedUploadToDrive(transferToBeDownloaded, "no files found at the multifilehoster")
                    return null
                }

                val basePath = PropertiesHelper.requireProperty(CloudService.RCLONE_DIR)
                val listOfCharactersToIndexUpdate = mutableSetOf<String>()

                if (isSingleFileDownload(filesFromTorrent)) {
                    log.info("SFD - {}", transferToBeDownloaded)
                    val fileToDownload: TorrentFile = getMainFileURLFromTorrent(filesFromTorrent)
                    val file = File(if (!fileToDownload.name.isNullOrBlank()) fileToDownload.name!! else DownloadFileNames.extractFileNameFromUrl(fileToDownload.url))
                    val targetFilePath: String
                    val indexLetter: String

                    if (mediaItem != null) {
                        val mediaTarget = buildMediaTargetFile(file, mediaItem, basePath, transferToBeDownloaded.season)
                        targetFilePath = mediaTarget.first
                        indexLetter = mediaTarget.second
                    } else {
                        val destination = cloudService.buildDestinationPath(remoteTorrent.name, listOf(fileToDownload))
                        targetFilePath = destination.second + LibraryPaths.getSafeName(DownloadFileNames.buildFilename(remoteTorrent.name, fileToDownload.url))
                        indexLetter = destination.first
                    }

                    wasDownloadSuccessful = uploadFiles(
                        transferToBeDownloaded,
                        remoteTorrent,
                        listOf(fileToDownload),
                        listOf(targetFilePath),
                        listOf(indexLetter),
                        listOfCharactersToIndexUpdate,
                    )
                } else {
                    log.info("MFD - {}", transferToBeDownloaded)
                    val filesToDownload = when (mediaItem?.type) {
                        MediaType.Movie -> withoutMovieExtras(filesFromTorrent)
                        MediaType.Series -> withoutNonMediaFiles(filesFromTorrent)
                        else -> filesFromTorrent
                    }
                    val targets = filesToDownload.map { torrentFile ->
                        val file = File(if (!torrentFile.name.isNullOrBlank()) torrentFile.name!! else DownloadFileNames.extractFileNameFromUrl(torrentFile.url))
                        if (mediaItem != null) {
                            buildMediaTargetFile(file, mediaItem, basePath, transferToBeDownloaded.season)
                        } else {
                            val destination = cloudService.buildDestinationPath(remoteTorrent.name, filesFromTorrent)
                            val destinationPath: String = destination.second
                            // the names come from the torrent, a "../" in them must not write elsewhere in the remote
                            val safeFileName = LibraryPaths.getSafeRelativePath(torrentFile.name ?: "", LibraryPaths.getSafeName(DownloadFileNames.extractFileNameFromUrl(torrentFile.url)))
                            val targetFilePath = if (destinationPath.contains(TorrentType.SERIES_SHOWS.type)) {
                                destinationPath + safeFileName
                            } else {
                                destinationPath + LibraryPaths.getSafeName(remoteTorrent.name) + "/" + safeFileName
                            }
                            Pair(targetFilePath, destination.first)
                        }
                    }
                    val targetFilePaths = uniqueTargetFilePaths(filesToDownload, targets.map { it.first }, mediaItem, basePath)
                    wasDownloadSuccessful = uploadFiles(
                        transferToBeDownloaded,
                        remoteTorrent,
                        filesToDownload,
                        targetFilePaths,
                        targets.map { it.second },
                        listOfCharactersToIndexUpdate,
                    )
                }

                // the files are only removed from the hoster once all of them are in the drive
                if (wasDownloadSuccessful) {
                    delete(remoteTorrent)
                    transferService.delete(transferToBeDownloaded)
                }
                updateIndexInBackground(listOfCharactersToIndexUpdate.toSet())
            } catch (exception: Exception) {
                log.error(String.format("Couldn't download Transfer: %s", transferToBeDownloaded), exception)
            } finally {
                // the download used some of both, the next one is checked against what is left now
                cloudService.forgetFreeSpace()
                cachedRemainingTraffic = null
            }
            if (!wasDownloadSuccessful) {
                log.error("Couldn't download Transfer: {}", transferToBeDownloaded)
                localStatusStorage.remove(remoteTorrent.torrentId)
                handleFailedUploadToDrive(transferToBeDownloaded)
            }
            return transferToBeDownloaded.id.takeIf { wasDownloadSuccessful }
        } else {
            val optionalTransfer = transferService.getAll().stream()
                    .filter { transfer: Transfer -> TransferStatus.READY_TO_BE_DOWNLOADED == transfer.transferStatus }
                    // those already told they wait for space
                    .filter { transfer: Transfer -> transfer.id !in transfersWaitingForSpace }.findFirst()
            optionalTransfer.ifPresent { transfer: Transfer? ->
                log.error(
                        "According to State we could download but doesn't exist: {}",
                        transfer
                )
            }
            return null
        }
    }

    private fun withoutMovieExtras(files: List<TorrentFile>): List<TorrentFile> {
        val extras = MovieExtras.find(files)
        if (extras.isNotEmpty()) log.info("not downloading {} extras: {}", extras.size, extras.map { it.name })
        return files.filterNot { it in extras }
    }

    private fun withoutNonMediaFiles(files: List<TorrentFile>): List<TorrentFile> {
        val skipped = NonMediaFiles.find(files)
        if (skipped.isNotEmpty()) log.info("not downloading {} files which are no video or subtitle: {}", skipped.size, skipped.map { it.name })
        return files.filterNot { it in skipped }
    }

    /** Listing the folders takes a while, the next upload doesn't wait for it. */
    private fun updateIndexInBackground(indexLetters: Set<String>) {
        Parallel.async {
            runCatching { updateIndexForLetters(indexLetters) }
                .onFailure { log.warn("could not refresh the cache for letters {}: {}", indexLetters, it.message) }
        }
    }

    /**
     * A transfer the hoster rejects is sent again later, with a growing pause ([isServerErrorRetryDue]). After
     * [MAX_ADD_TO_HOSTER_RETRIES] tries it is an error, the cleanup removes it.
     */
    private fun handleRejectedByHoster(transfer: Transfer) {
        transfer.failedAddsToHoster++
        if (transfer.failedAddsToHoster > MAX_ADD_TO_HOSTER_RETRIES) {
            transfer.transferStatus = TransferStatus.ERROR
            transfer.feedbackMessage = "${transfer.feedbackMessage}, rejected by the hoster ${transfer.failedAddsToHoster} times, gave up"
            log.error("giving up on transfer after {} rejections by the hoster: {}", transfer.failedAddsToHoster, transfer)
        } else {
            transfer.transferStatus = TransferStatus.SERVER_ERROR
        }
    }

    /**
     * Every download from the multifilehoster costs traffic, so a transfer whose upload to the drive failed is only
     * retried [MAX_UPLOAD_TO_DRIVE_RETRIES] times, after the other waiting transfers (they are picked by their last
     * update). After that it is marked as failed and its files stay on the multifilehoster.
     */
    private fun handleFailedUploadToDrive(transfer: Transfer, reason: String = "upload to drive failed") {
        // a transfer deleted meanwhile (e.g. on the info page) stays deleted
        updateTransfer(transfer.id) { currentTransfer ->
            currentTransfer.failedUploadsToDrive++
            currentTransfer.progressInPercentage = 0.0
            currentTransfer.eta = Duration.ZERO
            currentTransfer.speedBytesPerSecond = 0
            if (currentTransfer.failedUploadsToDrive > MAX_UPLOAD_TO_DRIVE_RETRIES) {
                currentTransfer.transferStatus = TransferStatus.UPLOAD_TO_DRIVE_FAILED
                currentTransfer.feedbackMessage = "$reason ${currentTransfer.failedUploadsToDrive} times, files kept on the multifilehoster"
            } else {
                currentTransfer.transferStatus = TransferStatus.READY_TO_BE_DOWNLOADED
                currentTransfer.feedbackMessage = "$reason, retry ${currentTransfer.failedUploadsToDrive}/$MAX_UPLOAD_TO_DRIVE_RETRIES"
            }
        }?.takeIf { it.transferStatus == TransferStatus.UPLOAD_TO_DRIVE_FAILED }?.let {
            log.error("giving up on transfer after {} failed uploads to drive: {}", it.failedUploadsToDrive, it)
        }
    }

    /**
     * Several files of a torrent can be named for the same target, e.g. a numbered preview or trailer ("PV1") is
     * detected as episode 1. Uploaded one after another, the last would overwrite the others. The largest file keeps
     * the target, the others keep their own name next to it. Null for a file which has no free target at all.
     */
    internal fun uniqueTargetFilePaths(torrentFiles: List<TorrentFile>, targets: List<String>, mediaItem: MediaItem?, basePath: String): List<String?> {
        // the largest of the files sharing a target keeps it, so the episode itself keeps its name
        val winners = targets.indices.groupBy { targets[it] }.values.map { indices -> indices.maxBy { torrentFiles[it].filesize } }.toSet()
        val assigned = winners.map { targets[it] }.toMutableSet()
        return targets.indices.map { index ->
            if (index in winners) return@map targets[index]
            val torrentFile = torrentFiles[index]
            val file = File(torrentFile.name?.takeIf { it.isNotBlank() } ?: DownloadFileNames.extractFileNameFromUrl(torrentFile.url))
            val alternatives = listOfNotNull(
                mediaItem?.let { contentRenamer.getTargetFile(file, it, contentRenamer.getSafeTitle(it), null, null, basePath) },
                targets[index].substringBeforeLast('/', "") + "/" + LibraryPaths.getSafeName(file.name)
            )
            val alternative = alternatives.firstOrNull { it.isNotBlank() && assigned.add(it) }
            if (alternative != null) {
                log.warn("[{}] would overwrite [{}], uploaded as [{}]", torrentFile.name, targets[index], alternative)
            } else {
                log.warn("[{}] would overwrite [{}], not uploaded", torrentFile.name, targets[index])
            }
            alternative
        }
    }

    /**
     * Builds the target path and index letter for a file of a known media item. Releases of a later season often count
     * from season 1 or name none, their episodes go to the [queuedSeason].
     */
    private fun buildMediaTargetFile(file: File, mediaItem: MediaItem, basePath: String, queuedSeason: Int?): Pair<String, String> {
        val safeTitle = contentRenamer.getSafeTitle(mediaItem)
        val (namedSeason, episode) = contentRenamer.extractSeasonAndEpisode(file, mediaItem)
        val isNumberedFromTheStart = episode != null && (namedSeason == null || namedSeason == 1)
        val season = if (queuedSeason != null && isNumberedFromTheStart) queuedSeason else namedSeason
        val targetFilePath = contentRenamer.getTargetFile(file, mediaItem, safeTitle, season, episode, basePath)
        return Pair(targetFilePath, StringUtil.deductFirstTorrentLetter(safeTitle))
    }

    fun getTransferToBeDownloaded(): Transfer? {
        val readyTransfers = transferService.getAll()
                .filter { transfer -> TransferStatus.READY_TO_BE_DOWNLOADED == transfer.transferStatus }
        // the traffic of the hoster which has the transfer, the others' doesn't help
        val trafficByHoster = if (readyTransfers.any { it.sizeInBytes != 0L }) getRemainingTrafficInMBByHoster() else emptyMap()
        val transfersWithTrafficLeft = readyTransfers
                .filter { transfer -> transfer.sizeInBytes == 0L || (transfer.sizeInBytes.toDouble() / 1024.0 / 1024.0) < (trafficByHoster[transfer.source] ?: 0.0) }
        // only if the remote tells its free space, otherwise the download is tried like before
        val freeSpaceInBytes = if (transfersWithTrafficLeft.isEmpty()) null else cloudService.freeSpaceInBytes
        return transfersWithTrafficLeft
                .filter { transfer -> fitsIntoFreeSpace(transfer, freeSpaceInBytes) }
                .minByOrNull { it.updated }
    }

    private fun fitsIntoFreeSpace(transfer: Transfer, freeSpaceInBytes: Long?): Boolean {
        val fits = freeSpaceInBytes == null || transfer.sizeInBytes == 0L || transfer.sizeInBytes < freeSpaceInBytes
        if (fits) {
            transfersWaitingForSpace.remove(transfer.id)
        } else if (transfersWaitingForSpace.add(transfer.id)) {
            log.warn(
                "transfer needs {}, only {} left in the target folder, waits for space: {}",
                TorrentHelper.humanReadableByteCountBinary(transfer.sizeInBytes),
                TorrentHelper.humanReadableByteCountBinary(freeSpaceInBytes),
                transfer.hosterName()
            )
        }
        return fits
    }

    private fun uploadFiles(
        transferToBeDownloaded: Transfer,
        remoteTorrent: Torrent,
        files: List<TorrentFile>,
        targetFilePaths: List<String?>,
        indexLetters: List<String>,
        listOfCharactersToIndexUpdate: MutableSet<String>,
    ): Boolean {
        val plannedUploads = files.indices.mapNotNull { index ->
            listOfCharactersToIndexUpdate.add(indexLetters[index])
            targetFilePaths[index]?.let { path -> files[index] to path }
        }
        val tracker = UploadProgress.Tracker(plannedUploads.map { it.first })
        var failedUploads = 0
        var lastSaveNanos = 0L

        for ((index, upload) in plannedUploads.withIndex()) {
            val (torrentFile, targetFilePath) = upload
            tracker.startFile(index)
            updateUploadStatus(transferToBeDownloaded, remoteTorrent, tracker)
            lastSaveNanos = System.nanoTime()

            // the name at the hoster, the target alone doesn't tell which file of the torrent it was
            log.info("[{}] -> [{}]", torrentFile.name, targetFilePath)
            var skipped = false
            val succeeded = rcloneUploader.copyUrl(torrentFile.url, targetFilePath, torrentFile.filesize) { progress ->
                if (progress.skipped) {
                    skipped = true
                    return@copyUrl
                }
                tracker.onFileProgress(index, progress)
                val now = System.nanoTime()
                if (now - lastSaveNanos >= progressUpdateIntervalNanos) {
                    lastSaveNanos = now
                    updateUploadStatus(transferToBeDownloaded, remoteTorrent, tracker)
                }
            }
            if (!succeeded) {
                failedUploads++
            }
            tracker.finishFile(index, skipped = skipped || !succeeded)
        }
        updateUploadStatus(transferToBeDownloaded, remoteTorrent, tracker)
        return failedUploads == 0
    }

    private fun updateUploadStatus(
        transferToBeDownloaded: Transfer,
        torrentToBeDownloaded: Torrent,
        tracker: UploadProgress.Tracker,
    ) {
        val transfer = updateTransfer(transferToBeDownloaded.id) { transfer ->
            transfer.transferStatus = TransferStatus.UPLOADING_TO_DRIVE
            transfer.progressInPercentage = tracker.progressInPercentage()
            transfer.eta = tracker.remainingDuration()
            transfer.speedBytesPerSecond = tracker.speedBytesPerSecond()
        }
        if (transfer == null) log.warn("couldn't update transfer: $transferToBeDownloaded")
        torrentToBeDownloaded.remoteStatusText = tracker.statusString()
        updateTorrent(torrentToBeDownloaded)
    }

    /** Found once is enough, a missing rclone is looked for again every few minutes (it might be installed later). */
    fun isRcloneInstalled(): Boolean {
        if (isRcloneInstalled == true) return true
        val now = System.nanoTime()
        if (isRcloneInstalled == false && now - rcloneCheckedAtNanos < TimeUnit.MINUTES.toNanos(RCLONE_CHECK_MINUTES)) return false
        rcloneCheckedAtNanos = now
        isRcloneInstalled = rcloneUploader.isInstalled()
        if (isRcloneInstalled == false) {
            log.error("no rclone found. Downloads not possible")
        }
        return isRcloneInstalled == true
    }

    fun refreshTorrents() {
        val remoteTorrents = remoteTorrents
        remoteTorrents.forEach { torrent: Torrent ->
            if (isReadyForDownloadStatus(torrent.remoteStatusText)) {
                val localStatus = localStatusStorage[torrent.torrentId]
                torrent.remoteStatusText = localStatus ?: torrent.remoteStatusText
            } else {
                localStatusStorage.remove(torrent.torrentId)
            }
        }
        // the torrents which are gone from the hoster (uploaded and deleted); an empty list might be a failure of the hoster
        if (remoteTorrents.isNotEmpty()) localStatusStorage.keys.retainAll(remoteTorrents.map { it.torrentId }.toSet())
        activeTorrents = remoteTorrents
    }

    private fun isReadyForDownloadStatus(status: String?): Boolean {
        return status != null && status.lowercase(Locale.getDefault()).matches(Regex("finished|seeding|ready"))
    }

    /** The upload progress, shown instead of the status of the hoster, by the info hash. */
    private fun updateTorrent(torrentUpdate: Torrent) {
        localStatusStorage[torrentUpdate.torrentId] = torrentUpdate.remoteStatusText
    }

    /**
     * Refreshes the files cache of the given index letters, e.g. "A" or "0-9" as given by [StringUtil.deductFirstTorrentLetter].
     */
    fun updateIndexForLetters(indexLetters: Collection<String>) {
        log.info("refreshCloudFileServiceCache for letters: $indexLetters")
        val folders = indexLetters.filter { it.isNotBlank() }.distinct().flatMap { letter ->
            TorrentType.entries.map { torrentType -> cloudService.buildDestinationPathWithTypeOfMediaWithoutSubFolders(letter, torrentType) }
        }
        cloudService.refreshListings(folders, cacheManager.getCache("filesCache"))
        log.info("Cache refresh done for: $indexLetters")
    }


    companion object {
        private val log by LoggerDelegate()
        const val MAX_UPLOAD_TO_DRIVE_RETRIES = 2
        const val MAX_ADD_TO_HOSTER_RETRIES = 5

        /** How often a transfer which someone else saves meanwhile is read and changed again. */
        private const val MAX_UPDATE_ATTEMPTS = 3
        private const val RCLONE_CHECK_MINUTES = 5L
        private val FIRST_ADD_TO_HOSTER_RETRY_PAUSE: Duration = Duration.ofMinutes(5)

        /** A rejected transfer is sent again after 5, 10, 20, 40 and 80 minutes. */
        internal fun isServerErrorRetryDue(transfer: Transfer, now: Instant = Instant.now()): Boolean {
            if (transfer.transferStatus != TransferStatus.SERVER_ERROR) return false
            val pause = FIRST_ADD_TO_HOSTER_RETRY_PAUSE.multipliedBy(1L shl (transfer.failedAddsToHoster - 1).coerceIn(0, 10))
            return !transfer.updated.plus(pause).isAfter(now)
        }
        const val TRAFFIC_CACHE_SECONDS = 30L
        const val REMOTE_TORRENTS_CACHE_SECONDS = 10L

        /** A new transfer goes to a multifilehoster with more traffic left than this (and than the torrent needs). */
        private const val MIN_TRAFFIC_FOR_NEW_TRANSFER_MB = 30000.0

        /** A queued torrent cached at a hoster goes there only with this much traffic left there (150 GB). */
        private const val MIN_TRAFFIC_FOR_CACHED_MB = 150.0 * 1024

        /**
         * Premiumize, and AllDebrid if `ALLDEBRID_APIKEY` is set. A transfer the user adds goes to the hoster with the
         * lowest [MultifileHoster.getPrio] among those with traffic left, so AllDebrid (prio 2) only gets those when
         * Premiumize runs out; without a subscription it has no traffic and gets none. A queued one goes by traffic,
         * see [addQueuedTorrentToTransfer].
         */
        internal fun createMultifileHosters(httpHelper: HttpHelper, lookup: (String) -> String?): List<MultifileHoster> =
            listOfNotNull(
                Premiumize(httpHelper),
                Alldebrid(httpHelper).takeIf { !lookup("ALLDEBRID_APIKEY").isNullOrBlank() },
            )
    }
}
