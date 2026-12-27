package boat.jobs

import boat.library.CloudService
import boat.library.LibraryIndex
import boat.download.DriveUploader
import boat.download.TransferSync

import boat.search.TorrentSearchEngineService
import boat.core.HttpHelper
import boat.core.LoggerDelegate
import boat.core.Parallel
import boat.core.PropertiesHelper
import com.google.gson.JsonParser
import org.apache.logging.log4j.util.Strings
import org.springframework.scheduling.annotation.Async
import org.springframework.scheduling.annotation.EnableAsync
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import boat.core.ConfigurationService
import boat.download.TransferCleanup
import boat.queue.QueueProcessor
import boat.subscription.SubscriptionProcessor

/**
 * The jobs, and only the schedule of them: each runs the step of its part, at most one run of a job at a time (see
 * `docs/adr/0001-concurrency.md`). The web and the status sync trigger jobs ([requestSync], `onTransferReady`) instead
 * of running the steps themselves.
 */
@EnableAsync
@Component
class DownloadMonitor(
    private val torrentSearchEngineService: TorrentSearchEngineService,
    private val cloudService: CloudService,
    private val libraryIndex: LibraryIndex,
    private val configurationService: ConfigurationService,
    private val httpHelper: HttpHelper,
    private val shutdownService: ShutdownService,
    private val queueProcessor: QueueProcessor,
    private val transferCleanup: TransferCleanup,
    private val transferSync: TransferSync,
    private val driveUploader: DriveUploader,
    private val subscriptionProcessor: SubscriptionProcessor,
) {
    /**
     * The `@Async` jobs which are running. A job is skipped while its last run is still going (each runs on a thread of
     * its own), e.g. a queue entry is only removed after its torrent search, which can take longer than the 30 s between two runs.
     */
    private val runningJobs: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /** A sync was asked for ([requestSync]), maybe while one was running which had read the transfers already. */
    private val isSyncRequested = AtomicBoolean(false)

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
        // what a fake was meant for is searched again, the search leaves the fake out now
        driveUploader.onWantedAgain = { mediaItems -> queueProcessor.queueAgain(mediaItems) }
        // on a thread of its own: an upload takes hours and must not hold up the status updates
        transferSync.onTransferReady = {
            Parallel.async {
                runCatching { checkForDownloadableTorrents() }
                    .onFailure { logger.error("download of a ready transfer failed", it) }
            }
        }
        // the queue goes on meanwhile, sending a transfer to its hoster can take a few seconds
        queueProcessor.onTransferAdded = {
            Parallel.async {
                runCatching { requestSync() }
                    .onFailure { logger.error("sending a transfer of the queue to its hoster failed", it) }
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
            if (driveUploader.isRcloneInstalled()) {
                libraryIndex.refreshAll()
            } else {
                logger.error("rclone not installed")
            }
        }
    }

    @Async
    @Scheduled(fixedRate = (SECONDS_BETWEEN_TRANSFER_POLLING * 1000).toLong())
    fun addTransfersToDownloadQueueAndUpdateTransferStatus() {
        if (configurationService.isDownloadMode()) sync()
    }

    /**
     * Follows the transfers closely while there is something to follow, so none waits for the next [sync] or upload
     * check: the hosters don't tell when a torrent is finished, they have to be asked. They are only asked while they
     * work on a transfer. A ready transfer can also come from another instance or have been missed by an upload job
     * which was just ending.
     */
    @Async
    @Scheduled(fixedRate = (SECONDS_BETWEEN_FOLLOWING_TRANSFERS * 1000).toLong())
    fun followTransfers() {
        if (!configurationService.isDownloadMode()) return
        if (transferSync.isHosterWorking()) {
            runExclusively(SYNC_JOB) { updateStatusAndFillFreedSlots() }
            syncIfRequested()
        }
        if (transferSync.isUploadDue()) checkForDownloadableTorrents()
    }

    /**
     * Sends the new transfers to their hoster right away, in every mode (a search instance adds the transfers its
     * users picked): `/boat/download`, a restart and the queue trigger it. If a sync is running it is run again
     * afterwards, by the thread of that one: it may have read the transfers before the new one was saved.
     */
    @Async
    fun requestSync() {
        isSyncRequested.set(true)
        syncIfRequested()
    }

    private fun sync() {
        runExclusively(SYNC_JOB) { addAndUpdate() }
        syncIfRequested()
    }

    /** A request made while another sync runs is seen by that one here, after it let go of the job. */
    private fun syncIfRequested() {
        while (isSyncRequested.get() && SYNC_JOB !in runningJobs) {
            runExclusively(SYNC_JOB) { if (isSyncRequested.getAndSet(false)) addAndUpdate() }
        }
    }

    private fun addAndUpdate() {
        transferSync.addTransfersToDownloadQueue()
        updateStatusAndFillFreedSlots()
    }

    private fun updateStatusAndFillFreedSlots() {
        // a transfer waiting for an active slot takes the one of a finished torrent right away
        if (transferSync.updateTransferStatus()) transferSync.addTransfersToDownloadQueue()
    }

    @Async
    @Scheduled(fixedRate = (SECONDS_BETWEEN_DOWNLOAD_POLLING * 1000).toLong())
    fun checkForDownloadableTorrents() {
        // a restart waits for the running upload, no other one starts meanwhile
        if (configurationService.isDownloadMode() && !shutdownService.isShuttingDown) {
            driveUploader.checkForDownloadableTorrentsAndDownload()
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
            logger.warn("version out of date, shutting down")
            shutdownService.shutdownWhenNoUploadIsRunning("new version $githubVersion")
        }
    }

    @Async
    @Scheduled(fixedRate = (SECONDS_BETWEEN_QUEUE_POLLING * 1000).toLong())
    fun checkForQueueEntries() {
        if (cloudService.isTargetFolderReady && configurationService.isSearchMode()) runExclusively("checkForQueueEntries") {
            logger.info("checkForQueueEntryAndAddToTransfers")
            queueProcessor.processNext()
        }
    }

    /** Queues the new and missing episodes of the subscribed seasons, where the queue runs. */
    @Async
    @Scheduled(fixedRate = (SECONDS_BETWEEN_SUBSCRIPTION_CHECKS * 1000).toLong(), initialDelay = 60 * 10 * 1000)
    fun checkSubscriptions() {
        if (cloudService.isTargetFolderReady && configurationService.isSearchMode()) runExclusively("checkSubscriptions") {
            logger.info("checkSubscriptions()")
            subscriptionProcessor.checkAll()
        }
    }

    @Scheduled(fixedRate = (SECONDS_BETWEEN_CLEAR_TRANSFER_POLLING * 1000).toLong())
    fun clearTransferAndTorrentsWithErrors() {
        if (configurationService.isDownloadMode()) {
            logger.info("clearTransferTorrents()")
            transferCleanup.cleanUp()
        }
    }

    companion object {
        /** True if [githubVersion] is the local version, ignoring that `1.2.1` is a prefix of `1.2.10`. */
        internal fun isVersionUpToDate(localVersion: String?, githubVersion: String): Boolean =
            localVersion != null && Regex("(?<![0-9.])" + Regex.escape(githubVersion) + "(?![0-9.])").containsMatchIn(localVersion)

        private const val SYNC_JOB = "addTransfersToDownloadQueueAndUpdateTransferStatus"
        /** One request per hoster, far below their limits (TorBox: 300 a minute). */
        private const val SECONDS_BETWEEN_FOLLOWING_TRANSFERS = 5
        private const val SECONDS_BETWEEN_DOWNLOAD_POLLING = 30
        private const val SECONDS_BETWEEN_TRANSFER_POLLING = 30
        private const val SECONDS_BETWEEN_VERSION_CHECK = 60 * 60
        private const val SECONDS_BETWEEN_QUEUE_POLLING = 30
        private const val SECONDS_BETWEEN_SUBSCRIPTION_CHECKS = 60 * 60 * 3
        private const val SECONDS_BETWEEN_SEARCH_ENGINE_POLLING = 240
        private const val SECONDS_BETWEEN_CLEAR_TRANSFER_POLLING = 3600
        private const val SECONDS_BETWEEN_FILE_CACHE_REFRESH = 60 * 60 * 6
        private val logger by LoggerDelegate()
    }
}
