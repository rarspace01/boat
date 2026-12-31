package boat.download

import boat.core.LoggerDelegate
import boat.hoster.HosterEvent
import boat.hoster.HosterGateway
import boat.hoster.HosterStatistics
import boat.hoster.HosterTransfer
import boat.releases.MagnetUris
import boat.transfer.Transfer
import boat.transfer.TransferLifecycle.changeHoster
import boat.transfer.TransferService
import boat.transfer.TransferStatus
import org.springframework.dao.OptimisticLockingFailureException
import org.springframework.stereotype.Component
import java.time.Duration
import java.time.Instant

/**
 * Moves the torrents which get nowhere at their hoster to the next one: hosters find other peers, which one gets a
 * torrent can't be known before. Each hoster is tried once ([Transfer.triedHosters]). Also moves the finished ones which
 * wait for the traffic of their hoster ([moveWaitingForTraffic]).
 */
@Component
class StalledTransfers(
    private val transferService: TransferService,
    private val hosters: HosterGateway,
    private val statistics: HosterStatistics,
) {
    /**
     * A transfer which can't go anywhere now (all hosters tried, or the others have no free slot or traffic) stays where
     * it is, its seeder might come back. It is looked at again the next time, until [TransferCleanup] removes it.
     */
    fun moveToNextHoster(now: Instant = Instant.now()) {
        val listed = hosters.hosterTransfers
        for (transfer in Transfer.prioritizedFirst(transferService.getAll())) {
            val torrent = listed.firstOrNull { TransferCleanup.belongsTo(transfer, it) } ?: continue
            if (!isStalled(transfer, torrent, now)) continue
            runCatching { moveToNextHoster(transfer, torrent) }
                .onFailure { log.error("could not move the stalled transfer {} to another hoster", transfer, it) }
        }
    }

    private fun moveToNextHoster(transfer: Transfer, torrent: HosterTransfer) {
        val hit = hosters.withCacheState(transfer)
        // read again, the transfers moved before take slots now
        val next = hosters.selectNextHoster(hit, transferService.getAll(), transfer.triedHosters + transfer.source) ?: return
        val previous = transfer.source
        val takenOver = transfer.triedHosters.isNotEmpty()
        val gaveUpItself = torrent.remoteTransferStatus == TransferStatus.ERROR
        val wasCached = transfer.cachedAtHoster
        val reason = if (gaveUpItself) "$previous gave up on it" else "no progress at $previous for ${STALLED_AFTER.toHours()} h"
        transfer.changeHoster(next.getName(), hit.cached.contains(next.getName()), "$reason, goes to ${next.getName()}")
        try {
            transferService.save(transfer)
        } catch (e: OptimisticLockingFailureException) {
            log.debug("transfer {} changed meanwhile, it is looked at again the next time", transfer.id)
            return
        }
        log.info("moved [{}]: {}", transfer.name, transfer.feedbackMessage)
        // a torrent the hoster gave up on was counted when it told so
        if (!gaveUpItself && !wasCached) statistics.count(previous, HosterEvent.STALLED, takenOver)
        // only now: if the save fails, the torrent is still where the transfer expects it
        hosters.delete(torrent)
    }

    /**
     * Moves the finished torrents whose hoster has no traffic for them to one which has it, but only if that one has
     * them cached: the finished files aren't given up for a download which might never end, that is up to the user
     * ([TransferCommands.restartTransfer]).
     */
    fun moveWaitingForTraffic() {
        val waiting = Transfer.prioritizedFirst(transferService.getAll().filter { it.transferStatus == TransferStatus.WAITING_FOR_TRAFFIC })
        if (waiting.isEmpty()) return
        val listed = hosters.hosterTransfers
        for (transfer in waiting) {
            val torrent = listed.firstOrNull { TransferCleanup.belongsTo(transfer, it) } ?: continue
            runCatching { moveToHosterWithTraffic(transfer, torrent) }
                .onFailure { log.error("could not move the transfer {} waiting for traffic to another hoster", transfer, it) }
        }
    }

    private fun moveToHosterWithTraffic(transfer: Transfer, torrent: HosterTransfer) {
        if (hosters.hasTrafficFor(transfer)) return
        val hit = hosters.withCacheState(transfer)
        // read again, the transfers moved before need traffic now
        val next = hosters.selectHosterWithTraffic(hit, transferService.getAll(), transfer.source, onlyCached = true) ?: return
        val reason = "not enough traffic left at ${transfer.source}, goes to ${next.getName()}, cached there"
        transfer.changeHoster(next.getName(), cached = true, reason, gotNowhere = false)
        try {
            transferService.save(transfer)
        } catch (e: OptimisticLockingFailureException) {
            log.debug("transfer {} changed meanwhile, it is looked at again the next time", transfer.id)
            return
        }
        log.info("moved [{}]: {}", transfer.name, reason)
        // only now: if the save fails, the files are still where the transfer expects them
        hosters.delete(torrent)
    }

    companion object {
        private val log by LoggerDelegate()

        /** Long enough for a torrent with a single seeder which is offline for a part of the day. */
        internal val STALLED_AFTER: Duration = Duration.ofHours(24)

        /**
         * Whether the [transfer] made no progress for [STALLED_AFTER] while its hoster works on it, or gave up on it. A
         * fake is an error too, but its torrent is finished at the hoster. Only a magnet can go to any hoster.
         */
        internal fun isStalled(transfer: Transfer, torrent: HosterTransfer, now: Instant): Boolean {
            val unfinished = HosterTransfer.ACTIVE_STATUSES + TransferStatus.ERROR
            return transfer.transferStatus in unfinished && torrent.remoteTransferStatus in unfinished &&
                MagnetUris.infoHash(transfer.uri) != null && !transfer.lastProgress.isAfter(now.minus(STALLED_AFTER))
        }
    }
}
