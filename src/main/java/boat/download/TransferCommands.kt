package boat.download

import boat.media.MediaProxyService
import boat.media.MediaType
import boat.transfer.QualityUpgrade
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
import boat.hoster.DirectLinkHoster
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
     * A torrent the user picked, to the hoster [HosterGateway.selectHoster] picks for it. If none can take it (a cached
     * one without seeders and no hoster which has it cached has the traffic for it, or none takes its size) it isn't
     * added (false), the caller can queue its title instead.
     */
    fun addTorrentToTransfer(torrent: SearchHit, remoteMediaId: String? = null, mediaType: MediaType? = null, subtitleUri: String? = null): Boolean {
        val hoster = hosters.selectHoster(torrent, transferService.getAll()) ?: run {
            log.info("[{}] can't be added now, cached at {}, seeders {}, traffic left: {}",
                    torrent.name, torrent.cached, torrent.seeder, hosters.getRemainingTrafficInMBByHoster())
            return false
        }
        saveTransfer(torrent, hoster, remoteMediaId, mediaType, subtitleUri = subtitleUri)
        return true
    }

    /**
     * The best of the [torrents] (sorted, best first) for an entry of the queue, to the hoster [HosterGateway.selectHoster]
     * picks for it, like one the user picks. One without seeders which isn't cached is skipped for the next, as is a
     * cached one without seeders if no hoster which has it cached has the traffic for it. When the queue adds an entry
     * at all is up to the queue ([boat.queue.QueueProcessor.MIN_GB_FOR_QUEUE]). With an [upgrade] it replaces files of
     * the library, the [torrents] have to be good enough already.
     */
    fun addQueuedTorrentToTransfer(
        torrents: List<SearchHit>, remoteMediaId: String? = null, mediaType: MediaType? = null, season: Int? = null,
        upgrade: QualityUpgrade? = null,
    ): QueuedTorrentResult {
        val transfers = transferService.getAll()
        var waitsForCachedHoster = false
        for (torrent in torrents) {
            val hoster = if (torrent.cached.isEmpty() && torrent.seeder <= 0) null else hosters.selectHoster(torrent, transfers)
            if (hoster == null) {
                if (torrent.cached.isNotEmpty()) waitsForCachedHoster = true
                log.info("skipped [{}] for the queue: cached at {}, seeders {}, no hoster can take it", torrent.name, torrent.cached, torrent.seeder)
                continue
            }
            log.info("queued torrent [{}] goes to {}{} (traffic left: {})", torrent.name, hoster.getName(),
                    if (torrent.cached.contains(hoster.getName())) ", cached there" else "", hosters.getRemainingTrafficInMBByHoster())
            saveTransfer(torrent, hoster, remoteMediaId, mediaType, season, upgrade)
            return QueuedTorrentResult.Added(torrent, hoster.getName())
        }
        return if (waitsForCachedHoster) QueuedTorrentResult.WaitsForTrafficOfCachedHoster else QueuedTorrentResult.NothingDownloadable
    }

    private fun saveTransfer(
        torrent: SearchHit, selectedMultiFileHosterSource: MultifileHoster, remoteMediaId: String?, mediaType: MediaType?,
        season: Int? = null, upgrade: QualityUpgrade? = null, subtitleUri: String? = null,
    ) {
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
                upgrade = upgrade,
                cachedAtHoster = isReadyAt(selectedMultiFileHosterSource, torrent),
                subtitleUri = subtitleUri,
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
     * Puts a transfer before the others, or back among them. What is running already isn't interrupted for it. Returns
     * a message for the user.
     */
    fun prioritizeTransfer(transferId: String, prioritized: Boolean): String {
        val transfer = transferService.getById(transferId) ?: return "transfer not found"
        if (!transferService.setPrioritized(transferId, prioritized)) return "transfer not found"
        return if (prioritized) "${transfer.name} goes before the others now" else "${transfer.name} is no longer prioritized"
    }

    /**
     * Restarts a transfer: if the multifilehoster still has the files ready, they are uploaded to the drive again
     * (they only exist there). If it has no traffic for that, the transfer goes to another hoster which has and can
     * start it now ([HosterGateway.selectHosterWithTraffic]), even if that one has to download it first; without one it
     * waits where it is. If the files aren't ready, the torrent is removed at the multifilehoster and added again, to the hoster
     * [selectHosterForRestart] picks now. Returns a message for the user.
     */
    fun restartTransfer(transferId: String): String {
        val transfer = transferService.getById(transferId) ?: return "transfer not found"
        if (transfer.transferStatus == TransferStatus.UPLOADING_TO_DRIVE) {
            return "${transfer.name} is uploading to the drive, try again when it's done"
        }
        val remoteTorrent = hosters.findHosterTransfer(transfer)
        val filesAtHoster = remoteTorrent?.remoteTransferStatus == TransferStatus.READY_TO_BE_DOWNLOADED
        val previousSource = transfer.source
        val hasTraffic = !filesAtHoster || hosters.hasTrafficFor(transfer)
        val isMoved = !hasTraffic && moveToHosterWithTraffic(transfer)
        if (!isMoved) transfer.restart(filesAtHoster)
        val message = if (isMoved) {
            "restarted ${transfer.name}, not enough traffic left at $previousSource, adding to ${transfer.source} instead"
        } else if (!hasTraffic) {
            "${transfer.name} still waits for traffic at $previousSource, no other hoster can take it now"
        } else if (filesAtHoster) {
            "restarted ${transfer.name}, uploading to the drive again"
        } else {
            remoteTorrent?.let { hosters.delete(it) }
            selectHosterForRestart(transfer)
            if (transfer.source == previousSource) {
                "restarted ${transfer.name}, adding to ${transfer.source} again"
            } else {
                "restarted ${transfer.name}, adding to ${transfer.source} instead of $previousSource"
            }
        }
        transfer.feedbackMessage = message
        return try {
            transferService.save(transfer)
            // only now: if the save fails, the finished files are still where the transfer expects them
            if (isMoved) {
                runCatching { hosters.delete(remoteTorrent) }
                    .onFailure { log.error("could not delete [{}] at {}, it went to {}", transfer.name, previousSource, transfer.source, it) }
            }
            message
        } catch (e: OptimisticLockingFailureException) {
            "${transfer.name} changed meanwhile, try again"
        }
    }

    /** Whether another hoster with traffic for the [transfer] takes it, then it starts again there. */
    private fun moveToHosterWithTraffic(transfer: Transfer): Boolean {
        val torrent = hosters.withCacheState(transfer)
        val next = hosters.selectHosterWithTraffic(torrent, transferService.getAll(), transfer.source) ?: return false
        transfer.restart(filesAtHoster = false)
        transfer.source = next.getName()
        transfer.cachedAtHoster = isReadyAt(next, torrent)
        return true
    }

    /**
     * Nothing is left at the old hoster, so the transfer may go elsewhere: to the hoster [HosterGateway.selectHoster]
     * picks for it. Its seeders are unknown, so if no hoster which has it cached can take it, it is picked as one which
     * isn't cached; if none takes it at all, it stays at its hoster.
     */
    private fun selectHosterForRestart(transfer: Transfer) {
        val torrent = hosters.withCacheState(transfer)
        val transfers = transferService.getAll().filter { it.id != transfer.id }
        val hoster = hosters.selectHoster(torrent, transfers)
                ?: hosters.selectHoster(torrent.copy(cached = emptyList()), transfers)
                ?: hosters.multifileHosterList.firstOrNull { it.getName() == transfer.source }
                ?: hosters.multifileHosterList.first()
        transfer.source = hoster.getName()
        transfer.cachedAtHoster = isReadyAt(hoster, torrent)
    }

    /** Cached there, or a direct link, which nobody has to download first. */
    private fun isReadyAt(hoster: MultifileHoster, torrent: SearchHit): Boolean =
        hoster is DirectLinkHoster || torrent.cached.contains(hoster.getName())

    companion object {
        private val log by LoggerDelegate()
    }
}
