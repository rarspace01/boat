package boat.multifileHoster

import boat.config.BoatSettings
import boat.library.CloudService
import boat.info.MediaItem
import boat.info.MediaProxyService
import boat.info.MediaType
import boat.library.LibraryIndex
import boat.mapper.TorrentMapper
import boat.model.Transfer
import boat.model.TransferLifecycle
import boat.model.TransferLifecycle.restart
import boat.model.TransferLifecycle.uploadFailed
import boat.model.TransferLifecycle.uploadInterrupted
import boat.model.TransferLifecycle.uploading
import boat.model.TransferStatus
import boat.rename.EpisodeParser
import boat.rename.LibraryPaths
import boat.rename.ReleaseMatcher
import boat.services.TransferService
import boat.torrent.Torrent
import boat.torrent.TorrentFile
import boat.torrent.TorrentHelper
import boat.torrent.TorrentType
import boat.utilities.LoggerDelegate
import boat.utilities.Parallel
import boat.library.RcloneUploader
import boat.utilities.StringUtil
import jakarta.annotation.PostConstruct
import java.io.File
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import org.springframework.stereotype.Component

/**
 * Uploads the files of the transfers which are ready at their hoster to the library on the drive, one transfer at a
 * time: picks the next one (traffic and free space), finds its title, builds the target paths, runs rclone, keeps the
 * progress, and refreshes the index of the library afterwards. A failed upload is retried a few times.
 */
@Component
class DriveUploader(
    private val hosters: HosterGateway,
    private val transferService: TransferService,
    private val cloudService: CloudService,
    private val libraryIndex: LibraryIndex,
    private val mediaProxyService: MediaProxyService,
    private val rcloneUploader: RcloneUploader,
    private val settings: BoatSettings,
) {

    private val isDownloadInProgress = AtomicBoolean(false)

    /** Transfers already logged as too big for the free space, so the poll doesn't log them every time. */
    private val transfersWaitingForSpace = ConcurrentHashMap.newKeySet<String>()

    private val releaseMatcher = ReleaseMatcher(mediaProxyService)

    @Volatile
    private var isRcloneInstalled: Boolean? = null

    private var rcloneCheckedAtNanos = 0L

    /** How often live rclone progress callbacks are saved to the transfer repository. */
    internal var progressUpdateIntervalNanos: Long = TimeUnit.SECONDS.toNanos(5)

    private val localStatusStorage = ConcurrentHashMap<String, String>()

    @Volatile
    var activeTorrents: List<Torrent> = emptyList()

    /**
     * A new process uploads nothing: a transfer still marked as uploading was interrupted by a restart (e.g. the
     * deployment calls `/boat/shutdown`). Without this it would never be uploaded nor matched again.
     */
    @PostConstruct
    fun resumeInterruptedUploads() {
        runCatching {
            transferService.getAll().filter { it.transferStatus == TransferStatus.UPLOADING_TO_DRIVE }.forEach { transfer ->
                log.warn("upload interrupted by a restart, uploading again: {}", transfer)
                transfer.uploadInterrupted()
                transferService.save(transfer)
            }
        }.onFailure { log.error("could not check for interrupted uploads: {}", it.message) }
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
            val remoteTorrentsList = hosters.remoteTorrents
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

                val filesFromTorrent = hosters.getFilesFromTorrent(remoteTorrent)
                if (filesFromTorrent.isEmpty()) {
                    // might be a temporary hoster failure, so it is retried like a failed upload, but not forever
                    log.warn("No files found to download for transfer: {}", transferToBeDownloaded)
                    handleFailedUploadToDrive(transferToBeDownloaded, "no files found at the multifilehoster")
                    return null
                }

                val basePath = settings.requiredRcloneDir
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
                    hosters.delete(remoteTorrent)
                    transferService.delete(transferToBeDownloaded)
                }
                updateIndexInBackground(listOfCharactersToIndexUpdate.toSet())
            } catch (exception: Exception) {
                log.error(String.format("Couldn't download Transfer: %s", transferToBeDownloaded), exception)
            } finally {
                // the download used some of both, the next one is checked against what is left now
                cloudService.forgetFreeSpace()
                hosters.forgetRemainingTraffic()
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
            runCatching { libraryIndex.refreshLetters(indexLetters) }
                .onFailure { log.warn("could not refresh the cache for letters {}: {}", indexLetters, it.message) }
        }
    }

    /**
     * Every download from the multifilehoster costs traffic, so a transfer whose upload to the drive failed is only
     * retried [MAX_UPLOAD_TO_DRIVE_RETRIES] times, after the other waiting transfers (they are picked by their last
     * update). After that it is marked as failed and its files stay on the multifilehoster.
     */
    private fun handleFailedUploadToDrive(transfer: Transfer, reason: String = "upload to drive failed") {
        // a transfer deleted meanwhile (e.g. on the info page) stays deleted
        transferService.updateTransfer(transfer.id) { currentTransfer ->
            currentTransfer.uploadFailed(reason)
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
                mediaItem?.let { LibraryPaths.getTargetFile(file, it, LibraryPaths.getSafeTitle(it), null, null, basePath) },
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
        val safeTitle = LibraryPaths.getSafeTitle(mediaItem)
        val (namedSeason, episode) = EpisodeParser.extractSeasonAndEpisode(file, mediaItem)
        val isNumberedFromTheStart = episode != null && (namedSeason == null || namedSeason == 1)
        val season = if (queuedSeason != null && isNumberedFromTheStart) queuedSeason else namedSeason
        val targetFilePath = LibraryPaths.getTargetFile(file, mediaItem, safeTitle, season, episode, basePath)
        return Pair(targetFilePath, StringUtil.deductFirstTorrentLetter(safeTitle))
    }

    fun getTransferToBeDownloaded(): Transfer? {
        val readyTransfers = transferService.getAll()
                .filter { transfer -> TransferStatus.READY_TO_BE_DOWNLOADED == transfer.transferStatus }
        // the traffic of the hoster which has the transfer, the others' doesn't help
        val trafficByHoster = if (readyTransfers.any { it.sizeInBytes != 0L }) hosters.getRemainingTrafficInMBByHoster() else emptyMap()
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
        val transfer = transferService.updateTransfer(transferToBeDownloaded.id) { transfer ->
            transfer.uploading(tracker.progressInPercentage(), tracker.remainingDuration(), tracker.speedBytesPerSecond())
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
        val remoteTorrents = hosters.remoteTorrents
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

    companion object {
        private val log by LoggerDelegate()
        const val MAX_UPLOAD_TO_DRIVE_RETRIES = TransferLifecycle.MAX_UPLOAD_TO_DRIVE_RETRIES
        private const val RCLONE_CHECK_MINUTES = 5L
    }
}
