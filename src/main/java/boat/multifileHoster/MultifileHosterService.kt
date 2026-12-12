package boat.multifileHoster

import boat.config.BoatSettings
import boat.library.CloudService
import boat.info.MediaItem
import boat.info.MediaProxyService
import boat.info.MediaType
import boat.library.LibraryIndex
import boat.model.Transfer
import boat.model.TransferLifecycle
import boat.services.TransferService
import boat.torrent.CacheStateLookup
import boat.torrent.SearchHit
import boat.torrent.Torrent
import boat.torrent.TorrentFile
import boat.library.RcloneUploader
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.stereotype.Service
import java.time.Instant

/**
 * The download side in one place for its callers (the web, the jobs and the search), split along the life of a
 * transfer into the parts which do the work:
 * - [HosterGateway]: the hosters, their torrents and traffic, which hoster a torrent goes to,
 * - [TransferCommands]: add a torrent, delete or restart a transfer,
 * - [TransferSync]: send the transfers to their hoster and take over its status,
 * - [DriveUploader]: upload the ready transfers to the library on the drive.
 */
@Service
class MultifileHosterService @Autowired constructor(
    private val hosters: HosterGateway,
    private val commands: TransferCommands,
    private val sync: TransferSync,
    private val uploader: DriveUploader,
) : CacheStateLookup {
    /** The parts built from their collaborators, for tests. */
    constructor(
        multifileHosters: List<MultifileHoster>,
        transferService: TransferService,
        cloudService: CloudService,
        libraryIndex: LibraryIndex,
        mediaProxyService: MediaProxyService,
        rcloneUploader: RcloneUploader = RcloneUploader(),
        settings: BoatSettings = BoatSettings(),
    ) : this(HosterGateway(multifileHosters), transferService, cloudService, libraryIndex, mediaProxyService, rcloneUploader, settings)

    private constructor(
        hosters: HosterGateway,
        transferService: TransferService,
        cloudService: CloudService,
        libraryIndex: LibraryIndex,
        mediaProxyService: MediaProxyService,
        rcloneUploader: RcloneUploader,
        settings: BoatSettings,
    ) : this(
        hosters,
        TransferCommands(hosters, transferService, mediaProxyService),
        TransferSync(hosters, transferService),
        DriveUploader(hosters, transferService, cloudService, libraryIndex, mediaProxyService, rcloneUploader, settings),
    )

    // the hosters

    /** How long [remoteTorrents] reuses the list of the hosters, shorter in tests. */
    internal var remoteTorrentsTtl: java.time.Duration
        get() = hosters.remoteTorrentsTtl
        set(value) {
            hosters.remoteTorrentsTtl = value
        }

    val remoteTorrents: List<Torrent> get() = hosters.remoteTorrents

    override fun getCachedStateOfTorrents(torrents: List<SearchHit>): List<SearchHit> = hosters.getCachedStateOfTorrents(torrents)

    fun getRemainingTrafficInMB(): Double = hosters.getRemainingTrafficInMB()

    fun getRemainingTrafficInMBByHoster(): Map<String, Double> = hosters.getRemainingTrafficInMBByHoster()

    fun delete(torrent: Torrent) = hosters.delete(torrent)

    fun getActiveMultifileHosters(): List<MultifileHoster> = hosters.multifileHosterList

    fun getActiveMultifileHosterForDownloads(): List<MultifileHoster> = hosters.multifileHosterListForDownloads

    // the commands

    fun addTorrentToTransfer(torrent: SearchHit, remoteMediaId: String? = null, mediaType: MediaType? = null): Boolean =
        commands.addTorrentToTransfer(torrent, remoteMediaId, mediaType)

    fun addQueuedTorrentToTransfer(
        torrents: List<SearchHit>, remoteMediaId: String? = null, mediaType: MediaType? = null, season: Int? = null,
    ): QueuedTorrentResult = commands.addQueuedTorrentToTransfer(torrents, remoteMediaId, mediaType, season)

    override fun canTakeCached(torrent: SearchHit): Boolean = commands.canTakeCached(torrent)

    fun deleteTransfer(transferId: String): String = commands.deleteTransfer(transferId)

    fun restartTransfer(transferId: String): String = commands.restartTransfer(transferId)

    // the sync

    /** Called when [updateTransferStatus] finds a transfer which just became ready, so its upload can start right away. */
    var onTransferReady: () -> Unit
        get() = sync.onTransferReady
        set(value) {
            sync.onTransferReady = value
        }

    fun addTransfersToDownloadQueue() = sync.addTransfersToDownloadQueue()

    fun updateTransferStatus() = sync.updateTransferStatus()

    fun extractRemoteIdFromMessage(transfer: Transfer): String? = sync.extractRemoteIdFromMessage(transfer)

    // the uploads

    /** How often live rclone progress callbacks are saved to the transfer repository. */
    internal var progressUpdateIntervalNanos: Long
        get() = uploader.progressUpdateIntervalNanos
        set(value) {
            uploader.progressUpdateIntervalNanos = value
        }

    /** The torrents at the hosters with the progress of their upload, as [refreshTorrents] found them. */
    val activeTorrents: List<Torrent> get() = uploader.activeTorrents

    fun refreshTorrents() = uploader.refreshTorrents()

    fun resumeInterruptedUploads() = uploader.resumeInterruptedUploads()

    fun checkForDownloadableTorrentsAndDownload() = uploader.checkForDownloadableTorrentsAndDownload()

    internal fun checkForDownloadableTorrentsAndDownloadTheFirst(): String? = uploader.checkForDownloadableTorrentsAndDownloadTheFirst()

    fun getTransferToBeDownloaded(): Transfer? = uploader.getTransferToBeDownloaded()

    fun isRcloneInstalled(): Boolean = uploader.isRcloneInstalled()

    internal fun uniqueTargetFilePaths(torrentFiles: List<TorrentFile>, targets: List<String>, mediaItem: MediaItem?, basePath: String): List<String?> =
        uploader.uniqueTargetFilePaths(torrentFiles, targets, mediaItem, basePath)

    companion object {
        const val MAX_UPLOAD_TO_DRIVE_RETRIES = TransferLifecycle.MAX_UPLOAD_TO_DRIVE_RETRIES
        const val MAX_ADD_TO_HOSTER_RETRIES = TransferLifecycle.MAX_ADD_TO_HOSTER_RETRIES

        internal fun isServerErrorRetryDue(transfer: Transfer, now: Instant = Instant.now()): Boolean = TransferSync.isServerErrorRetryDue(transfer, now)
    }
}
