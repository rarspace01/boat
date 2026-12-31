package boat.download

import boat.transfer.updateTransfer
import boat.library.LibraryLayout
import boat.core.BoatSettings
import boat.library.CloudService
import boat.media.MediaItem
import boat.media.MediaProxyService
import boat.media.MediaType
import boat.releases.MagnetUris
import boat.releases.SeasonRelease
import boat.search.FakeReleases
import boat.library.LibraryIndex
import boat.transfer.Transfer
import boat.transfer.TransferLifecycle
import boat.transfer.TransferLifecycle.fakeRelease
import boat.transfer.TransferLifecycle.trafficIsBack
import boat.transfer.TransferLifecycle.waitForTraffic
import boat.transfer.TransferLifecycle.restart
import boat.transfer.TransferLifecycle.uploadFailed
import boat.transfer.TransferLifecycle.uploadInterrupted
import boat.transfer.TransferLifecycle.uploading
import boat.transfer.TransferStatus
import boat.rename.EpisodeParser
import boat.rename.FileAttributes
import boat.rename.LibraryPaths
import boat.rename.ReleaseMatcher
import boat.rename.SubtitlePlacement
import boat.transfer.TransferService
import boat.core.TorrentFile
import boat.core.Formatting
import boat.releases.TorrentType
import boat.core.LoggerDelegate
import boat.core.Parallel
import boat.library.RcloneUploader
import jakarta.annotation.PostConstruct
import java.io.File
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import org.springframework.stereotype.Component
import boat.hoster.HosterGateway
import boat.hoster.HosterTransfer
import boat.hoster.Mediathek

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
    /** Where a torrent without a video is kept as a fake, so the search leaves it out. */
    private val fakeReleases: FakeReleases = FakeReleases.NONE,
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

    /**
     * Gets what is wanted again, so it is searched again: what a rejected fake was meant for ([wantedAgain]), an entry
     * of the queue left the queue when its torrent was added, and the aired episodes an uploaded season pack didn't
     * have ([missingEpisodesOfThePack]). The queue sets it, it is above the downloads.
     */
    @Volatile
    var onWantedAgain: (List<MediaItem>) -> Unit = {}

    @Volatile
    var transfersWithUploadStatus: List<HosterTransfer> = emptyList()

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
            val hosterTransfers = hosters.hosterTransfers
            val remoteTorrent = hosterTransfers.firstOrNull {
                TransferMatching.isAtTheHosterOf(transferToBeDownloaded, it) && (it.remoteId == transferToBeDownloaded.remoteId ||
                        TransferMatching.uriIsTheTorrent(transferToBeDownloaded, it))
            } ?: HosterTransfer.assumedFor(transferToBeDownloaded)

            var wasDownloadSuccessful = false
            try {
                val mediaItem = (transferToBeDownloaded.remoteMediaId?.let {
                    mediaProxyService.findByRemoteMediaId(it, transferToBeDownloaded.hosterName, transferToBeDownloaded.mediaType)
                }
                    ?: transferToBeDownloaded.remoteMediaId?.let { mediaProxyService.search(it, transferToBeDownloaded.mediaType).firstOrNull() }
                    // without an id only a confident match of name and year, otherwise the download keeps its own name
                    ?: releaseMatcher.match(transferToBeDownloaded.hosterName, transferToBeDownloaded.mediaType))

                val filesFromTorrent = hosters.getFiles(remoteTorrent)
                if (filesFromTorrent.isEmpty()) {
                    // might be a temporary hoster failure, so it is retried like a failed upload, but not forever
                    log.warn("No files found to download for transfer: {}", transferToBeDownloaded)
                    handleFailedUploadToDrive(transferToBeDownloaded, "no files found at the multifilehoster")
                    return null
                }

                if (isFakeRelease(transferToBeDownloaded, mediaItem, filesFromTorrent)) {
                    rejectFakeRelease(transferToBeDownloaded, remoteTorrent, filesFromTorrent)
                    queueAgain(wantedAgain(transferToBeDownloaded, mediaItem), transferToBeDownloaded)
                    return null
                }

                val basePath = settings.requiredRcloneDir
                val listOfCharactersToIndexUpdate = mutableSetOf<String>()

                // the video of a movie or episode with its subtitles, everything else in the torrent is left out
                val subtitlesOfTheVideo = if (mediaItem != null && isSingleFileDownload(filesFromTorrent)) {
                    subtitlesOf(getMainFileURLFromTorrent(filesFromTorrent), filesFromTorrent, mediaItem, basePath, transferToBeDownloaded.season)
                } else emptyList()

                if (isSingleFileDownload(filesFromTorrent) && subtitlesOfTheVideo.isEmpty()) {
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
                        withoutOverwriting(transferToBeDownloaded, listOf(fileToDownload), listOf(targetFilePath)),
                        listOf(indexLetter),
                        listOfCharactersToIndexUpdate,
                    )
                } else {
                    log.info("MFD - {}", transferToBeDownloaded)
                    val filesToDownload = if (subtitlesOfTheVideo.isNotEmpty()) {
                        listOf(getMainFileURLFromTorrent(filesFromTorrent)) + subtitlesOfTheVideo
                    } else when (mediaItem?.type) {
                        MediaType.Movie -> withoutMovieExtras(filesFromTorrent)
                        MediaType.Series -> withoutEpisodesInTheLibrary(withoutNonMediaFiles(filesFromTorrent), transferToBeDownloaded, mediaItem)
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
                    val targetFilePaths = uniqueTargetFilePaths(
                        filesToDownload, nextToTheirVideos(filesToDownload, targets.map { it.first }, mediaItem), mediaItem, basePath
                    )
                    wasDownloadSuccessful = uploadFiles(
                        transferToBeDownloaded,
                        remoteTorrent,
                        filesToDownload,
                        withoutOverwriting(transferToBeDownloaded, filesToDownload, targetFilePaths),
                        targets.map { it.second },
                        listOfCharactersToIndexUpdate,
                    )
                }

                // the files are only removed from the hoster once all of them are in the drive
                if (wasDownloadSuccessful) {
                    hosters.delete(remoteTorrent)
                    transferService.delete(transferToBeDownloaded)
                    mediaItem?.let { queueMissingEpisodes(transferToBeDownloaded, it, filesFromTorrent) }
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

    /**
     * A transfer of a movie or a series whose files hold no video is a fake named like a release (e.g. an exe). One
     * which is neither may be anything, its files are uploaded as they are.
     */
    private fun isFakeRelease(transfer: Transfer, mediaItem: MediaItem?, files: List<TorrentFile>): Boolean =
        (mediaItem != null || transfer.mediaType != null) && NonMediaFiles.hasNoVideo(files)

    /**
     * Nothing of a fake is uploaded: its torrent is deleted at the hoster, the transfer is an error which isn't tried
     * again, and the search leaves the torrent out from now on, so the queue or a subscription doesn't pick it again.
     */
    private fun rejectFakeRelease(transfer: Transfer, remoteTorrent: HosterTransfer, files: List<TorrentFile>) {
        val fileNames = files.map { NonMediaFiles.nameOf(it).substringAfterLast('/') }
        val reason = "no video in the files, a fake: " + fileNames.take(MAX_LISTED_FAKE_FILES).joinToString(", ") +
            if (fileNames.size > MAX_LISTED_FAKE_FILES) ", ..." else ""
        log.warn("not uploading [{}], {}", transfer.hosterName, reason)
        val infoHash = MagnetUris.infoHash(transfer.uri) ?: remoteTorrent.infoHash
        if (infoHash != null) {
            runCatching { fakeReleases.markFake(infoHash, transfer.hosterName, reason) }
                .onFailure { log.error("could not keep [{}] as a fake: {}", transfer.hosterName, it.message) }
        }
        runCatching { hosters.delete(remoteTorrent) }
            .onFailure { log.error("could not delete the fake [{}] at the hoster: {}", transfer.hosterName, it.message) }
        transferService.updateTransfer(transfer.id) { it.fakeRelease(reason) }
        localStatusStorage.remove(remoteTorrent.torrentId)
    }

    /**
     * What the fake [transfer] was meant for: the movie, the season the queue added a pack for ([Transfer.season]),
     * the episodes or the season its name tells. Nothing if the title is unknown, or for a series whose name tells no
     * season: the whole series isn't searched again for it. What was wanted in a better quality is wanted in it again.
     */
    internal fun wantedAgain(transfer: Transfer, mediaItem: MediaItem?): List<MediaItem> {
        // the library has it already, only larger
        if (transfer.upgrade?.isSmaller == true) return emptyList()
        val title = mediaItem?.copy(season = null, episode = null, minimumHeight = transfer.upgrade?.minimumHeight) ?: return emptyList()
        if (title.type != MediaType.Series) return listOf(title)
        transfer.season?.let { season ->
            return transfer.upgrade?.episodes?.map { title.copy(season = season, episode = it) } ?: listOf(title.copy(season = season))
        }
        val episodes = SeasonRelease.episodesOf(transfer.hosterName)
        if (episodes.isNotEmpty()) return episodes.map { (season, episode) -> title.copy(season = season, episode = episode) }
        return listOfNotNull(SeasonRelease.seasonOf(transfer.hosterName)?.let { title.copy(season = it) })
    }

    /**
     * The aired episodes of the season of the uploaded season pack [transfer] which neither its [files] nor the library
     * have: a pack can hold only part of the season. Its season is the one the queue added it for, else the one its
     * name tells. Nothing if it is no season pack, its files don't name the episodes of the season (e.g. numbered from
     * season 1), or TMDB/TVDB don't know the episodes. A pack for a whole season in a better quality ([Transfer.upgrade])
     * leaves the old files of the episodes it didn't have, they are wanted in the better quality one by one. Not those
     * of a pack taken for single episodes: they were searched on their own already and would find the same pack again.
     */
    internal fun missingEpisodesOfThePack(transfer: Transfer, mediaItem: MediaItem, files: List<TorrentFile>): List<MediaItem> {
        if (mediaItem.type != MediaType.Series || transfer.upgrade?.isSmaller == true) return emptyList()
        val season = transfer.season ?: SeasonRelease.seasonOf(transfer.hosterName) ?: return emptyList()
        val remoteMediaId = transfer.remoteMediaId ?: mediaItem.id ?: return emptyList()
        val inThePack = SeasonRelease.episodesInFiles(files.map { it.name.orEmpty() }, season) ?: return emptyList()
        val aired = runCatching { mediaProxyService.airedEpisodes(remoteMediaId) }
            .onFailure { log.warn("couldn't get the episodes of {}: {}", remoteMediaId, it.message) }.getOrNull()
            ?.filter { it.first == season }?.map { it.second }?.sorted() ?: return emptyList()
        val title = mediaItem.copy(season = null, episode = null)
        val upgradeOfTheSeason = transfer.upgrade?.takeIf { it.episodes == null }
        return aired.filter { it !in inThePack }.mapNotNull { episode ->
            val missing = title.copy(season = season, episode = episode)
            if (libraryIndex.findExistingFilesOf(mediaItem.title, remoteMediaId, season, episode).isEmpty()) missing
            else upgradeOfTheSeason?.let { missing.copy(minimumHeight = it.minimumHeight) }
        }
    }

    private fun queueMissingEpisodes(transfer: Transfer, mediaItem: MediaItem, files: List<TorrentFile>) {
        val missing = runCatching { missingEpisodesOfThePack(transfer, mediaItem, files) }
            .onFailure { log.error("could not check the season pack [{}] for missing episodes: {}", transfer.hosterName, it.message) }
            .getOrNull().orEmpty()
        if (missing.isEmpty()) return
        log.info("the season pack [{}] misses {} aired episodes, queued them: {}", transfer.hosterName, missing.size,
            SeasonRelease.episodeRangesText(missing.mapNotNull { it.episode }))
        runCatching { onWantedAgain(missing) }
            .onFailure { log.error("could not queue the missing episodes {} of [{}]: {}", missing, transfer.hosterName, it.message) }
    }

    private fun queueAgain(wanted: List<MediaItem>, transfer: Transfer) {
        if (wanted.isEmpty()) {
            log.info("not queueing [{}] again, it is unknown what it was meant for", transfer.hosterName)
            return
        }
        runCatching { onWantedAgain(wanted) }
            .onFailure { log.error("could not queue {} again after the fake [{}]: {}", wanted, transfer.hosterName, it.message) }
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

    /**
     * The queue adds a season pack for the episodes the library lacks ([Transfer.season] is set only by the queue), so
     * the files of the episodes it has are left out: they aren't downloaded from the hoster and cost no traffic. A file
     * whose name tells no episode is kept, a double episode only if one of its episodes is missing. A season picked by
     * hand replaces the episodes, e.g. by a better release, and so does one queued for a better quality, but only those
     * it was queued for ([Transfer.replacesEpisode]). Of a smaller version only those are taken at all.
     */
    internal fun withoutEpisodesInTheLibrary(files: List<TorrentFile>, transfer: Transfer, mediaItem: MediaItem): List<TorrentFile> {
        if (transfer.season == null) return files
        val remoteMediaId = transfer.remoteMediaId ?: mediaItem.id
        // a smaller version is there to save space, so it doesn't bring what the library lacks
        val isSmaller = transfer.upgrade?.isSmaller == true
        val inTheLibrary = files.filter { file ->
            val episodes = SeasonRelease.episodesOf(file.name.orEmpty().substringAfterLast('/'))
            episodes.isNotEmpty() && episodes.all { (season, episode) ->
                !transfer.replacesEpisode(season, episode) &&
                        (isSmaller || libraryIndex.findExistingFilesOf(mediaItem.title, remoteMediaId, season, episode).isNotEmpty())
            }
        }
        if (inTheLibrary.isNotEmpty()) {
            log.info("not downloading {} episodes the library has or which weren't picked: {}", inTheLibrary.size, inTheLibrary.map { it.name })
        }
        return files - inTheLibrary.toSet()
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
     * update). After that it is marked as failed and its files stay on the multifilehoster. If the hoster has no traffic
     * left (TorBox refuses the download links then) that is why it failed: it waits for traffic and uses up no retry.
     */
    private fun handleFailedUploadToDrive(transfer: Transfer, reason: String = "upload to drive failed") {
        if (hasNoTrafficLeft(transfer)) {
            log.warn("no traffic left at {}, waits for it: {}", transfer.source, transfer)
            transferService.updateTransfer(transfer.id) { it.waitForTraffic() }
            return
        }
        // a transfer deleted meanwhile (e.g. on the progress page) stays deleted
        transferService.updateTransfer(transfer.id) { currentTransfer ->
            currentTransfer.uploadFailed(reason)
        }?.takeIf { it.transferStatus == TransferStatus.UPLOAD_TO_DRIVE_FAILED }?.let {
            log.error("giving up on transfer after {} failed uploads to drive: {}", it.failedUploadsToDrive, it)
        }
    }

    private fun hasNoTrafficLeft(transfer: Transfer): Boolean {
        // what was known before the upload doesn't tell why it failed
        hosters.forgetRemainingTraffic()
        return runCatching { hosters.getRemainingTrafficInMBByHoster()[transfer.source]?.let { it <= 0 } ?: false }
            .onFailure { log.warn("could not check the traffic left at {}: {}", transfer.source, it.message) }
            .getOrDefault(false)
    }

    private fun fileOf(torrentFile: TorrentFile) =
        File(torrentFile.name?.takeIf { it.isNotBlank() } ?: DownloadFileNames.extractFileNameFromUrl(torrentFile.url))

    /** The [targets] of the [files] of a [mediaItem], with the subtitles named like the video of the torrent they belong to. */
    internal fun nextToTheirVideos(files: List<TorrentFile>, targets: List<String>, mediaItem: MediaItem?): List<String> {
        if (mediaItem == null) return targets
        val sources = files.map(::fileOf)
        val videos = sources.zip(targets).filter { (source, _) -> source.extension.lowercase() in FileAttributes.videoExtensions }
            .map { (source, target) -> SubtitlePlacement.Video(source, File(target)) }
        return sources.zip(targets).map { (source, target) ->
            if (source.extension.lowercase() !in FileAttributes.subtitleExtensions) return@map target
            // the file isn't there yet, only its path tells the language
            val language = FileAttributes.subtitleLanguage(source, isEpisode = mediaItem.type != MediaType.Movie, content = null)
            SubtitlePlacement.nextToVideoOfTransfer(source, File(target), language, videos)?.path ?: target
        }
    }

    /** The subtitles among [files] which belong to the [video], not those of its extras. */
    private fun subtitlesOf(video: TorrentFile, files: List<TorrentFile>, mediaItem: MediaItem, basePath: String, queuedSeason: Int?): List<TorrentFile> {
        if (fileOf(video).extension.lowercase() !in FileAttributes.videoExtensions) return emptyList()
        val withoutExtras = if (mediaItem.type == MediaType.Movie) files - MovieExtras.find(files) else files
        val subtitles = withoutExtras.filter { fileOf(it).extension.lowercase() in FileAttributes.subtitleExtensions }
        val all = listOf(video) + subtitles
        val targets = all.map { buildMediaTargetFile(fileOf(it), mediaItem, basePath, queuedSeason).first }
        val stem = File(targets.first()).nameWithoutExtension
        val named = nextToTheirVideos(all, targets, mediaItem)
        return subtitles.filterIndexed { index, _ -> File(named[index + 1]).name.startsWith("$stem.") }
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
        return Pair(targetFilePath, LibraryLayout.letterOf(safeTitle))
    }

    /**
     * The next transfer to upload ([Transfer.UPLOAD_ORDER]). Ready transfers their hoster has no traffic for go to
     * [TransferStatus.WAITING_FOR_TRAFFIC], those waiting for it are ready again once there is enough.
     */
    fun getTransferToBeDownloaded(): Transfer? {
        val candidates = transferService.getAll().filter { it.transferStatus in READY_OR_WAITING }.sortedWith(Transfer.UPLOAD_ORDER)
        if (candidates.isEmpty()) return null
        // the traffic of the hoster which has the transfer, the others' doesn't help
        val trafficByHoster = hosters.getRemainingTrafficInMBByHoster()
        val transfersWithTrafficLeft = candidates.mapNotNull { withStatusForTraffic(it, trafficByHoster[it.source]) }
        // only if the remote tells its free space, otherwise the download is tried like before
        val freeSpaceInBytes = if (transfersWithTrafficLeft.isEmpty()) null else cloudService.freeSpaceInBytes
        return transfersWithTrafficLeft
                .filter { transfer -> fitsIntoFreeSpace(transfer, freeSpaceInBytes) }
                .minWithOrNull(Transfer.UPLOAD_ORDER)
    }

    /**
     * The [transfer] as ready to be uploaded if [trafficInMB] is enough for it, null if it has to wait. One of unknown
     * size needs any traffic at all. Without a known hoster (null, e.g. its key was removed) the status stays as it is.
     */
    private fun withStatusForTraffic(transfer: Transfer, trafficInMB: Double?): Transfer? {
        // the broadcasters have no limit
        if (transfer.source == Mediathek.NAME) return transfer.takeIf { it.transferStatus == TransferStatus.READY_TO_BE_DOWNLOADED }
        if (trafficInMB == null) return transfer.takeIf { it.sizeInBytes == 0L && it.transferStatus == TransferStatus.READY_TO_BE_DOWNLOADED }
        val isEnough = trafficInMB > transfer.sizeInBytes / 1024.0 / 1024.0
        val isWaiting = transfer.transferStatus == TransferStatus.WAITING_FOR_TRAFFIC
        if (isEnough != isWaiting) return transfer.takeIf { isEnough }
        val changed = transferService.updateTransfer(transfer.id) { current ->
            // the sync or the user may have changed it meanwhile
            if (current.transferStatus == transfer.transferStatus) if (isEnough) current.trafficIsBack() else current.waitForTraffic()
        }
        log.info("{}: {}", if (isEnough) "enough traffic again" else "waits for traffic", transfer)
        return changed?.takeIf { isEnough && it.transferStatus == TransferStatus.READY_TO_BE_DOWNLOADED }
    }

    private fun fitsIntoFreeSpace(transfer: Transfer, freeSpaceInBytes: Long?): Boolean {
        val fits = freeSpaceInBytes == null || transfer.sizeInBytes == 0L || transfer.sizeInBytes < freeSpaceInBytes
        if (fits) {
            transfersWaitingForSpace.remove(transfer.id)
        } else if (transfersWaitingForSpace.add(transfer.id)) {
            log.warn(
                "transfer needs {}, only {} left in the target folder, waits for space: {}",
                Formatting.humanReadableByteCountBinary(transfer.sizeInBytes),
                Formatting.humanReadableByteCountBinary(freeSpaceInBytes),
                transfer.hosterName
            )
        }
        return fits
    }

    /**
     * A smaller version ([boat.transfer.QualityUpgrade.isSmaller]) can have the name of the file it is meant to replace,
     * rclone would overwrite that before anyone saw if the new one is good enough. It gets a name of its own then, so
     * the duplicate cleanup can compare both. A subtitle which is there already is left out.
     */
    private fun withoutOverwriting(transfer: Transfer, files: List<TorrentFile>, targets: List<String?>): List<String?> {
        if (transfer.upgrade?.isSmaller != true) return targets
        return files.zip(targets) { file, target ->
            val free = target?.let { rcloneUploader.freePathFor(it, file.filesize) }
            if (free != target && File(target!!).extension.lowercase() in FileAttributes.subtitleExtensions) null else free
        }
    }

    private fun uploadFiles(
        transferToBeDownloaded: Transfer,
        remoteTorrent: HosterTransfer,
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
            val content = torrentFile.content
            val succeeded = if (content != null) rcloneUploader.copyText(content, targetFilePath) else rcloneUploader.copyUrl(torrentFile.url, targetFilePath, torrentFile.filesize) { progress ->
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
            if (!succeeded && content != null) {
                // the video isn't downloaded again for its subtitles
                log.warn("could not write [{}], the transfer goes on without it", targetFilePath)
            } else if (!succeeded) {
                failedUploads++
            }
            tracker.finishFile(index, skipped = skipped || !succeeded)
        }
        updateUploadStatus(transferToBeDownloaded, remoteTorrent, tracker)
        return failedUploads == 0
    }

    private fun updateUploadStatus(
        transferToBeDownloaded: Transfer,
        torrentToBeDownloaded: HosterTransfer,
        tracker: UploadProgress.Tracker,
    ) {
        val transfer = transferService.updateTransfer(transferToBeDownloaded.id) { transfer ->
            transfer.uploading(tracker.progressInPercentage(), tracker.remainingDuration(), tracker.speedBytesPerSecond())
        }
        if (transfer == null) log.warn("couldn't update transfer: $transferToBeDownloaded")
        localStatusStorage[torrentToBeDownloaded.torrentId] = tracker.statusString()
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

    fun refreshTransfersWithUploadStatus() {
        val hosterTransfers = hosters.hosterTransfers
        val withUploadStatus = hosterTransfers.map { torrent ->
            if (isReadyForDownloadStatus(torrent.remoteStatusText)) {
                localStatusStorage[torrent.torrentId]?.let { torrent.copy(remoteStatusText = it) } ?: torrent
            } else {
                localStatusStorage.remove(torrent.torrentId)
                torrent
            }
        }
        // the torrents which are gone from the hoster (uploaded and deleted); an empty list might be a failure of the hoster
        if (hosterTransfers.isNotEmpty()) localStatusStorage.keys.retainAll(hosterTransfers.map { it.torrentId }.toSet())
        transfersWithUploadStatus = withUploadStatus
    }

    private fun isReadyForDownloadStatus(status: String?): Boolean {
        return status != null && status.lowercase(Locale.getDefault()).matches(Regex("finished|seeding|ready"))
    }


    companion object {
        private val log by LoggerDelegate()
        const val MAX_UPLOAD_TO_DRIVE_RETRIES = TransferLifecycle.MAX_UPLOAD_TO_DRIVE_RETRIES
        private val READY_OR_WAITING = setOf(TransferStatus.READY_TO_BE_DOWNLOADED, TransferStatus.WAITING_FOR_TRAFFIC)
        private const val RCLONE_CHECK_MINUTES = 5L
        /** How many files of a fake its message names. */
        private const val MAX_LISTED_FAKE_FILES = 5
    }
}
