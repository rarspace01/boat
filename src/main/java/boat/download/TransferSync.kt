package boat.download

import boat.transfer.saveWith
import boat.transfer.Transfer
import boat.transfer.TransferLifecycle
import boat.transfer.TransferLifecycle.acceptedByHoster
import boat.transfer.TransferLifecycle.addedTwice
import boat.transfer.TransferLifecycle.rejectedByHoster
import boat.transfer.TransferLifecycle.syncedWithHoster
import boat.transfer.TransferStatus
import boat.transfer.TransferService
import boat.releases.ReleaseNames
import boat.core.LoggerDelegate
import java.time.Duration
import java.time.Instant
import java.util.regex.Pattern
import org.apache.logging.log4j.util.Strings
import org.springframework.dao.OptimisticLockingFailureException
import org.springframework.stereotype.Component
import boat.hoster.HosterEvent
import boat.hoster.HosterGateway
import boat.hoster.HosterStatistics
import boat.hoster.HosterTransfer
import boat.hoster.MultifileHoster

/**
 * Keeps the transfers and the torrents at the hosters in step: sends the new transfers to their hoster (again, after
 * it rejected them) and takes over what the hoster says about their torrents.
 */
@Component
class TransferSync(
    private val hosters: HosterGateway,
    private val transferService: TransferService,
    private val statistics: HosterStatistics = HosterStatistics.NONE,
) {

    /** Called when [updateTransferStatus] finds a transfer which just became ready, so its upload can start right away. */
    var onTransferReady: () -> Unit = {}

    /** The torrents and transfers without a counterpart as logged last, so they are only logged when they change. */
    private var lastUnmatched = ""

    /** Whether a hoster works on a transfer, so its status can change any moment. */
    fun isHosterWorking(): Boolean = transferService.getAll().any { it.transferStatus in HosterTransfer.ACTIVE_STATUSES }

    /** Whether a transfer is ready for its first upload. A failed one isn't retried right away, but by the upload job. */
    fun isUploadDue(): Boolean =
        transferService.getAll().any { it.transferStatus == TransferStatus.READY_TO_BE_DOWNLOADED && it.failedUploadsToDrive == 0 }

    @Synchronized
    fun addTransfersToDownloadQueue() {
        val allTransfers = transferService.getAll()
        val transfersToBeDownloaded = Transfer.prioritizedFirst(allTransfers)
                .filter { transfer -> TransferStatus.ADDED == transfer.transferStatus || isServerErrorRetryDue(transfer) }
                .filter { transfer -> hosters.multifileHosterListForDownloads.any { multifileHoster -> multifileHoster.getName() == transfer.source } }
        hosters.multifileHosterListForDownloads.forEach { multifileHoster ->
            val transfersForHoster = transfersToBeDownloaded.filter { transfer -> transfer.source == multifileHoster.getName() }
            if (transfersForHoster.isEmpty()) return@forEach
            // those cached there don't wait for a slot, the others leave the slots free which are kept for cached ones
            val (withoutSlot, needingSlot) = transfersForHoster.partition { hosters.needsNoSlot(it, multifileHoster) }
            val freeSlots = if (needingSlot.isEmpty()) 0
            else (freeSlotsAt(multifileHoster, allTransfers) - multifileHoster.getSlotsKeptForCached()).coerceAtLeast(0)
            if (freeSlots < needingSlot.size) {
                log.info("{} has {} of {} active slots free, {} transfers wait", multifileHoster.getName(), freeSlots,
                    multifileHoster.getMaximumActiveTransfers(), needingSlot.size - freeSlots)
            }
            (withoutSlot + needingSlot.take(freeSlots)).forEach { transfer ->
                val addTransferResult = multifileHoster.addToDownloadQueue(transfer.uri)
                hosters.forgetTransfers()
                val addTorrentToQueueMessage = addTransferResult.message
                if (addTorrentToQueueMessage.contains("error")) {
                    log.error("addTorrentToQueueMessage error: {} for transfer {}", addTorrentToQueueMessage, transfer)
                }
                if (!addTorrentToQueueMessage.contains("error")) count(transfer, HosterEvent.ADDED)
                // the hoster has it now, this must not get lost if the transfer changed meanwhile
                transferService.saveWith(transfer) { current ->
                    current.feedbackMessage = addTorrentToQueueMessage
                    if (addTorrentToQueueMessage.contains("error")) {
                        if (addTorrentToQueueMessage.contains("You already added this job")) {
                            current.addedTwice()
                        } else {
                            handleRejectedByHoster(current)
                        }
                    } else {
                        current.acceptedByHoster(addTransferResult.remoteId ?: extractRemoteIdFromMessage(current))
                    }
                }
            }
        }
        // once for all added transfers, it asks the hoster for its whole list
        if (transfersToBeDownloaded.isNotEmpty()) updateTransferStatus()
    }

    /**
     * [HosterGateway.freeSlotsAt], asking [hoster] itself for its torrents. A transfer the hoster refuses for its limit
     * would count as rejected and, after a few tries, fail.
     */
    private fun freeSlotsAt(hoster: MultifileHoster, transfers: List<Transfer>): Int =
        // only this hoster, the others are asked once by the status update afterwards
        hosters.freeSlotsAt(hoster, transfers, hoster.getTransfers())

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
     * Takes over what the hosters say about the transfers. True if a hoster is done with one it worked on (finished or
     * failed), so its active slot is free for another.
     */
    fun updateTransferStatus(): Boolean {
        // what e.g. the queue asked for a few seconds ago would delay the news
        hosters.forgetTransfers()
        // read once per check, also for the log of the torrents without a transfer
        val allTransfers = transferService.getAll()
        val transfers = allTransfers
                .filter { transfer -> hosters.multifileHosterListForDownloads.any { multifileHoster -> multifileHoster.getName() == transfer.source } }
                // the multifilehoster still reports these as ready, which would start the download again
                .filter { transfer -> transfer.transferStatus !in listOf(TransferStatus.UPLOADING_TO_DRIVE, TransferStatus.UPLOAD_TO_DRIVE_FAILED) }
        val readyBefore = transfers.filter { it.transferStatus == TransferStatus.READY_TO_BE_DOWNLOADED }.map { it.id }.toSet()
        val activeBefore = transfers.filter { it.transferStatus in HosterTransfer.ACTIVE_STATUSES }.map { it.id }.toSet()
        val matchedTransfers = mutableListOf<Transfer>()
        val matchedTorrents = mutableListOf<HosterTransfer>()
        val torrentsForDownload = hosters.hosterTransfers
        matchTransfersAndTorrentsByIdAndUpdateStatus(torrentsForDownload, transfers, matchedTransfers, matchedTorrents)

        fun unmatchedTransfers(): List<Transfer> {
            val matchedIds = matchedTransfers.mapTo(HashSet()) { it.id }
            return transfers.filter { it.id !in matchedIds }
        }
        fun unmatchedTorrents(): List<HosterTransfer> {
            val matchedIds = matchedTorrents.mapTo(HashSet()) { it.torrentId }
            return torrentsForDownload.filter { it.torrentId !in matchedIds }
        }

        val unmatched = (unmatchedTransfers().map { "${it.id} ${it.transferStatus}" } + unmatchedTorrents().map { it.torrentId }).sorted().joinToString()
        if (unmatched != lastUnmatched) {
            lastUnmatched = unmatched
            unmatchedTorrents().forEach { torrent ->
                // the transfers which are left out on purpose, so the log tells why a torrent has none
                allTransfers.filter { it !in transfers && it.remoteId != null && it.remoteId == torrent.remoteId && TransferMatching.isAtTheHosterOf(it, torrent) }.forEach {
                    log.warn("torrent {} belongs to transfer {} in status {}", torrent.name, it.name, it.transferStatus)
                }
            }
            if (unmatched.isNotEmpty()) {
                log.warn("listOfUnmatchedTransfers: [{}]", unmatchedTransfers())
                log.warn("listOfUnmatchedTorrents: [{}]", unmatchedTorrents())
            }
        }
        if (matchedTransfers.any { it.transferStatus == TransferStatus.READY_TO_BE_DOWNLOADED && it.id !in readyBefore }) {
            onTransferReady()
        }
        return matchedTransfers.any { it.id in activeBefore && it.transferStatus !in HosterTransfer.ACTIVE_STATUSES }
    }

    /**
     * Only saved if something changed: [Transfer.updated] then tells the last change, which orders the waiting uploads
     * (a failed one goes after the others) and tells a stalled download at the hoster ([boat.download.TransferCleanup.isTransferObsolete]).
     */
    private fun updateTransferFromTorrent(transfer: Transfer, torrent: HosterTransfer) {
        val before = transfer.copy()
        transfer.syncedWithHoster(torrent.remoteTransferStatus, torrent.remoteProgressInPercent, torrent.eta, torrent.speedBytesPerSecond, torrent.remoteId)
        transfer.hosterName = ReleaseNames.resolveDownloadName(torrent.name, torrent.magnetUri, transfer.hosterName)
        if (transfer == before) return
        try {
            transferService.save(transfer)
            if (before.transferStatus in HosterTransfer.ACTIVE_STATUSES) {
                if (transfer.transferStatus == TransferStatus.READY_TO_BE_DOWNLOADED) count(transfer, HosterEvent.FINISHED)
                if (transfer.transferStatus == TransferStatus.ERROR) count(transfer, HosterEvent.FAILED)
            }
        } catch (e: OptimisticLockingFailureException) {
            // e.g. its upload started or ended meanwhile, the next status update looks at it again
            log.debug("transfer {} changed meanwhile, its status is updated the next time", transfer.id)
        }
    }

    /** Only torrents the hoster has to download itself tell how good it is at that. */
    private fun count(transfer: Transfer, event: HosterEvent) {
        if (!transfer.cachedAtHoster) statistics.count(transfer.source, event, transfer.triedHosters.isNotEmpty())
    }

    private fun matchTransfersAndTorrentsByIdAndUpdateStatus(
            torrentsForDownload: List<HosterTransfer>,
            transfers: List<Transfer>,
            matchedTransfers: MutableList<Transfer>,
            matchedTorrents: MutableList<HosterTransfer>
    ) {
        torrentsForDownload.forEach { torrent ->
            transfers.find { transfer ->
                TransferMatching.isAtTheHosterOf(transfer, torrent) && (
                        TransferMatching.uriIsTheTorrent(transfer, torrent) ||
                        transfer.remoteId != null && transfer.remoteId == torrent.remoteId ||
                        TransferMatching.transferMatchedTorrentBySource(transfer, torrent))
            }
                    ?.also { transfer ->
                        updateTransferFromTorrent(transfer, torrent)
                        matchedTransfers.add(transfer)
                        matchedTorrents.add(torrent)
                    }
        }
    }

    /**
     * A transfer the hoster rejects is sent again later, with a growing pause ([isServerErrorRetryDue]). After
     * [MAX_ADD_TO_HOSTER_RETRIES] tries it is an error, the cleanup removes it.
     */
    private fun handleRejectedByHoster(transfer: Transfer) {
        if (transfer.rejectedByHoster()) {
            log.error("giving up on transfer after {} rejections by the hoster: {}", transfer.failedAddsToHoster, transfer)
        }
    }

    companion object {
        private val log by LoggerDelegate()
        const val MAX_ADD_TO_HOSTER_RETRIES = TransferLifecycle.MAX_ADD_TO_HOSTER_RETRIES
        private val FIRST_ADD_TO_HOSTER_RETRY_PAUSE: Duration = Duration.ofMinutes(5)

        /** A rejected transfer is sent again after 5, 10, 20, 40 and 80 minutes. */
        internal fun isServerErrorRetryDue(transfer: Transfer, now: Instant = Instant.now()): Boolean {
            if (transfer.transferStatus != TransferStatus.SERVER_ERROR) return false
            val pause = FIRST_ADD_TO_HOSTER_RETRY_PAUSE.multipliedBy(1L shl (transfer.failedAddsToHoster - 1).coerceIn(0, 10))
            return !transfer.updated.plus(pause).isAfter(now)
        }
    }
}
