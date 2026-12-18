package boat.download

import boat.media.MediaProxyService
import boat.media.MediaType
import boat.transfer.Transfer
import boat.transfer.TransferLifecycle.restart
import boat.transfer.TransferLifecycle.uploading
import boat.transfer.TransferStatus
import boat.transfer.TransferType
import boat.transfer.TransferService
import boat.search.SearchHit
import boat.core.LoggerDelegate
import org.springframework.dao.OptimisticLockingFailureException
import org.springframework.stereotype.Component
import boat.hoster.HosterGateway
import boat.hoster.MultifileHoster

/** What [TransferCommands.addQueuedTorrentToTransfer] did with the torrents found for an entry of the queue. */
sealed interface QueuedTorrentResult {
    data class Added(val torrent: SearchHit, val hoster: String) : QueuedTorrentResult

    /** Only cached torrents without seeders, at hosters without enough traffic: the entry should wait. */
    data object WaitsForTrafficOfCachedHoster : QueuedTorrentResult
    data object NothingDownloadable : QueuedTorrentResult
}

/** What the user and the queue do with transfers: add a torrent (to the hoster it should go to), delete, restart. */
@Component
class TransferCommands(
    private val hosters: HosterGateway,
    private val transferService: TransferService,
    private val mediaProxyService: MediaProxyService,
) {

    /**
     * A torrent the user picked: a cached one to the hoster with the most traffic left among those which have it cached
     * and the traffic for it, otherwise to the hoster with the lowest prio among those with enough traffic left. A
     * cached one without seeders can only come from a hoster which has it cached: without one that has the traffic for
     * it, it isn't added (false), the caller can queue its title instead.
     */
    fun addTorrentToTransfer(torrent: SearchHit, remoteMediaId: String? = null, mediaType: MediaType? = null): Boolean {
        val cachedHoster = hosters.cachedHosterWithTrafficFor(torrent, minimumTrafficInMB = 0.0)
        val hoster = when {
            cachedHoster != null -> cachedHoster
            torrent.cached.isNotEmpty() && torrent.seeder <= 0 -> {
                log.info("[{}] is cached at {} without seeders, but there is not enough traffic left there: {}",
                        torrent.name, torrent.cached, hosters.getRemainingTrafficInMBByHoster())
                return false
            }
            else -> hosters.selectHosterByPrio(torrent)
        }
        saveTransfer(torrent, hoster, remoteMediaId, mediaType)
        return true
    }

    /**
     * The best of the [torrents] (sorted, best first) for an entry of the queue, and its hoster:
     * - cached at a hoster with [MIN_TRAFFIC_FOR_CACHED_MB] left (and enough for it): there,
     * - otherwise with seeders: the hoster with the most traffic left which takes its size, so the queue doesn't use up
     *   the traffic of one.
     * A cached torrent without seeders can only come from a hoster which has it cached, so without one that has
     * enough traffic it is skipped for the next.
     */
    fun addQueuedTorrentToTransfer(
        torrents: List<SearchHit>, remoteMediaId: String? = null, mediaType: MediaType? = null, season: Int? = null,
    ): QueuedTorrentResult {
        var waitsForCachedHoster = false
        for (torrent in torrents) {
            val cachedHoster = hosters.cachedHosterWithTrafficFor(torrent, MIN_TRAFFIC_FOR_CACHED_MB)
            val hoster = cachedHoster ?: if (torrent.seeder > 0) hosters.hosterWithTheMostTraffic(torrent) else null
            if (hoster == null) {
                if (torrent.cached.isNotEmpty()) waitsForCachedHoster = true
                log.info("skipped [{}] for the queue: no hoster with it cached has enough traffic (cached at {}), and it has no seeders or no hoster takes its size",
                        torrent.name, torrent.cached)
                continue
            }
            log.info("queued torrent [{}] goes to {}{} (traffic left: {})", torrent.name, hoster.getName(),
                    if (cachedHoster != null) ", cached there" else "", hosters.getRemainingTrafficInMBByHoster())
            saveTransfer(torrent, hoster, remoteMediaId, mediaType, season)
            return QueuedTorrentResult.Added(torrent, hoster.getName())
        }
        return if (waitsForCachedHoster) QueuedTorrentResult.WaitsForTrafficOfCachedHoster else QueuedTorrentResult.NothingDownloadable
    }

    private fun saveTransfer(torrent: SearchHit, selectedMultiFileHosterSource: MultifileHoster, remoteMediaId: String?, mediaType: MediaType?, season: Int? = null) {
        val hosterName = torrent.releaseName
        val mediaItem = remoteMediaId?.let { mediaProxyService.findByRemoteMediaId(it, hosterName, mediaType) }
        val transfer = Transfer(
                hosterName = hosterName,
                mediaTitle = mediaItem?.title?.takeIf { it.isNotBlank() },
                transferType = extractType(torrent.magnetUri),
                transferStatus = TransferStatus.ADDED,
                source = selectedMultiFileHosterSource.getName(),
                uri = torrent.magnetUri,
                remoteMediaId = remoteMediaId,
                mediaType = mediaItem?.type ?: mediaType,
                sizeInBytes = torrent.sizeInBytes,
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
     * Deletes a transfer and its torrent at the multifilehoster. Returns a message for the user.
     */
    fun deleteTransfer(transferId: String): String {
        val transfer = transferService.getById(transferId) ?: return "transfer not found"
        if (transfer.transferStatus == TransferStatus.UPLOADING_TO_DRIVE) {
            return "${transfer.name} is uploading to the drive, try again when it's done"
        }
        hosters.findHosterTransfer(transfer)?.let { hosters.delete(it) }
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
        val remoteTorrent = hosters.findHosterTransfer(transfer)
        val filesAtHoster = remoteTorrent?.remoteTransferStatus == TransferStatus.READY_TO_BE_DOWNLOADED
        transfer.restart(filesAtHoster)
        val message = if (filesAtHoster) {
            "restarted ${transfer.name}, uploading to the drive again"
        } else {
            remoteTorrent?.let { hosters.delete(it) }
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
     * and enough traffic for it, otherwise by prio among those with enough traffic left ([HosterGateway.selectHosterByPrio]).
     * The cache check is a request to the hosters, if it fails the torrent counts as not cached.
     */
    private fun selectHosterForRestart(transfer: Transfer): MultifileHoster {
        val hit = SearchHit(source = transfer.source, name = transfer.hosterName, magnetUri = transfer.uri, sizeInMB = transfer.sizeInBytes / 1024.0 / 1024.0)
        val torrent = runCatching { hosters.getCachedStateOfTorrents(listOf(hit)).single() }
                .onFailure { log.warn("could not check the cache state of {}: {}", transfer.name, it.message) }
                .getOrDefault(hit)
        return hosters.cachedHosterWithTrafficFor(torrent, minimumTrafficInMB = 0.0)
                ?: hosters.selectHosterByPrio(torrent)
    }

    companion object {
        private val log by LoggerDelegate()

        /** A queued torrent cached at a hoster goes there only with this much traffic left there (150 GB). */
        private const val MIN_TRAFFIC_FOR_CACHED_MB = 150.0 * 1024
    }
}
