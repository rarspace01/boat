package boat.download

import boat.transfer.Transfer
import boat.transfer.TransferStatus
import boat.hoster.HosterEvent
import boat.hoster.HosterGateway
import boat.hoster.HosterStatistics
import boat.hoster.HosterTransfer
import boat.core.LoggerDelegate
import org.springframework.stereotype.Component
import java.time.Duration
import java.time.Instant
import java.time.temporal.ChronoUnit
import boat.transfer.TransferService

/**
 * Removes what is done with: transfers in error and torrents in error at the hosters (after they were visible for a
 * while), failed uploads (with their files at the hoster, after a week for a restart), stalled downloads and
 * transfers whose torrent is gone from the hoster. See [isTransferObsolete] for how long each is kept.
 */
@Component
class TransferCleanup(
    private val transferService: TransferService,
    private val hosters: HosterGateway,
    private val stalledTransfers: StalledTransfers,
    private val statistics: HosterStatistics = HosterStatistics.NONE,
) {
    fun cleanUp() {
        // first, so a transfer another hoster can still try isn't removed
        stalledTransfers.moveToNextHoster()
        stalledTransfers.moveWaitingForTraffic()
        val transfers = transferService.getAll()
        val hosterTransfers = hosters.hosterTransfers
        hosterTransfers
            .filter { torrent: HosterTransfer -> isTorrentStuckOnError(torrent) }
            // the error stays visible at the hoster as long as its transfer stays, also one the sync hasn't marked as
            // error yet (it runs on its own schedule): it shows the error for a day once it is marked
            .filter { torrent: HosterTransfer -> transfers.none { belongsTo(it, torrent) && !isTransferObsolete(it, atHoster = true) } }
            .forEach { torrent: HosterTransfer -> hosters.delete(torrent) }
        transfers.forEach { transfer ->
            val torrent = hosterTransfers.firstOrNull { belongsTo(transfer, it) }
            // no torrent of a hoster at all might be a failure of that hoster, then it isn't known what is still there
            val atHoster = when {
                torrent != null -> true
                hosterTransfers.any { it.source == transfer.source } -> false
                else -> null
            }
            if (isTransferObsolete(transfer, atHoster)) {
                // the files of a failed upload or a stalled download go with it, torrents in error are deleted above
                if (torrent != null && !isTorrentStuckOnError(torrent)) hosters.delete(torrent)
                transferService.delete(transfer)
                if (torrent != null && !transfer.cachedAtHoster && transfer.transferStatus in HosterTransfer.ACTIVE_STATUSES) {
                    statistics.count(transfer.source, HosterEvent.STALLED, transfer.triedHosters.isNotEmpty())
                }
            }
        }
    }

    private fun isTorrentStuckOnError(torrent: HosterTransfer): Boolean {
        return torrent.remoteTransferStatus == TransferStatus.ERROR
    }

    companion object {
        private val logger by LoggerDelegate()

        /** How long a transfer in error (and its torrent at the hoster) is kept before the cleanup removes it. */
        internal const val ERROR_VISIBLE_HOURS = 24L

        /** How long a transfer whose upload to the drive failed for good is kept (with its files at the hoster) for a restart. */
        internal val FAILED_UPLOAD_KEPT: Duration = Duration.ofDays(7)

        /** A download without progress for this long, which no other hoster could take ([StalledTransfers]), is removed. */
        internal val STALLED_AT_HOSTER: Duration = Duration.ofDays(3)

        /**
         * Whether the cleanup removes the transfer. [atHoster] tells if its hoster still has its torrent, null if that
         * isn't known. A transfer is only saved when something changed, so [Transfer.updated] is its last change:
         * - errors are kept visible for [ERROR_VISIBLE_HOURS],
         * - a failed upload for [FAILED_UPLOAD_KEPT], so it can be restarted (its files at the hoster go with it),
         * - a transfer waiting in [TransferStatus.ADDED] for traffic or a free active slot at its hoster for 7 days,
         * - a finished one at the hoster waits for traffic or space as long as it takes, a download at the hoster which
         *   made no progress ([Transfer.lastProgress]) for [STALLED_AT_HOSTER] is stalled,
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
                    true -> when (transfer.transferStatus) {
                        TransferStatus.READY_TO_BE_DOWNLOADED, TransferStatus.WAITING_FOR_TRAFFIC -> false
                        in HosterTransfer.ACTIVE_STATUSES -> transfer.lastProgress.isBefore(now.minus(STALLED_AT_HOSTER))
                        else -> unchangedFor(STALLED_AT_HOSTER)
                    }
                    false -> unchangedFor(Duration.ofDays(1))
                    null -> false
                }
            }
        }

        /** Whether the [torrent] at a hoster is the one of the [transfer]: at its hoster, by the remote id or the info hash. */
        internal fun belongsTo(transfer: Transfer, torrent: HosterTransfer): Boolean =
            transfer.source == torrent.source &&
                    ((transfer.remoteId != null && transfer.remoteId == torrent.remoteId) ||
                            TransferMatching.uriIsTheTorrent(transfer, torrent))
    }
}
