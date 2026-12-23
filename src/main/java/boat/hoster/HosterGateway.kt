package boat.hoster

import boat.core.Caches
import boat.core.Expiring
import java.time.Duration
import boat.transfer.Transfer
import boat.transfer.TransferStatus
import boat.search.CacheStateLookup
import boat.search.SearchHit
import boat.releases.MagnetUris
import boat.core.TorrentFile
import boat.core.LoggerDelegate
import boat.core.Parallel
import org.springframework.stereotype.Component

/**
 * The multifilehosters as boat sees them: their list (by [MultifileHoster.getPrio]), their torrents and their traffic
 * (both reused for a few seconds, each is an API call per hoster), which hoster a torrent goes to ([selectHoster]), and the files and
 * the deletion of a torrent at its hoster. The search asks it which hosters have its hits cached.
 */
@Component
class HosterGateway(
    /** See [HosterConfiguration], the one with the lowest [MultifileHoster.getPrio] first. */
    multifileHosters: List<MultifileHoster>,
) : CacheStateLookup {
    val multifileHosterList: List<MultifileHoster> = multifileHosters.sortedBy { it.getPrio() }
    val multifileHosterListForDownloads: List<MultifileHoster> = multifileHosterList

    /** How long [hosterTransfers] reuses the list of the hosters, shorter in tests. */
    internal var transfersTtl: Duration = Caches.HOSTER_TRANSFERS

    private val cachedTransfers = Expiring<List<HosterTransfer>> { transfersTtl }

    private val cachedRemainingTraffic = Expiring<Map<String, Double>>(Caches.HOSTER_TRAFFIC)

    /**
     * The hits in the same order, as copies which name the hosters that have them [SearchHit.cached], with the
     * [SearchHit.fileNames] of the first of them which listed the files.
     */
    override fun getCachedStateOfTorrents(torrents: List<SearchHit>): List<SearchHit> {
        val cachedFilesByHoster = multifileHosterList.map { it.getName() to it.cachedTorrentFiles(torrents) }
        return torrents.map { hit ->
            val havingIt = cachedFilesByHoster.filter { (_, files) -> hit.torrentId in files }
            if (havingIt.isEmpty()) return@map hit
            val fileNames = hit.fileNames ?: havingIt.firstNotNullOfOrNull { (_, files) -> files[hit.torrentId] }
            hit.copy(cached = hit.cached + havingIt.map { (name, _) -> name }, fileNames = fileNames)
        }
    }

    override fun canTakeCached(torrent: SearchHit): Boolean {
        val trafficByHoster = getRemainingTrafficInMBByHoster()
        return multifileHosterList.any { isCachedAt(torrent, it) && takesTheSizeOf(torrent, it) && hasTrafficFor(torrent, it, trafficByHoster) }
    }

    /**
     * Whether [hoster] takes a torrent of the size of [torrent] ([MultifileHoster.getMaximumTorrentSizeInBytes]); one of
     * unknown size (0) is taken. Asked after the traffic: TorBox learns its plan, and with it its limit, from that.
     */
    private fun takesTheSizeOf(torrent: SearchHit, hoster: MultifileHoster): Boolean {
        val limit = hoster.getMaximumTorrentSizeInBytes()
        return limit <= 0 || torrent.sizeInBytes <= limit
    }

    private fun isCachedAt(torrent: SearchHit, hoster: MultifileHoster): Boolean = torrent.cached.contains(hoster.getName())

    private fun hasTrafficFor(torrent: SearchHit, hoster: MultifileHoster, trafficByHoster: Map<String, Double>): Boolean =
        (trafficByHoster[hoster.getName()] ?: 0.0) > torrent.sizeInBytes / 1024.0 / 1024.0

    /**
     * The hoster a torrent goes to, the same for one the user picks, one of the queue and a restart. Of the hosters
     * which take its size and have more traffic left than it needs (if none has, those which take its size):
     * 1. those with a free active slot ([freeSlotsFor]), if any has one; otherwise the transfer waits for a slot,
     * 2. of these, those which have it cached, if any has: the one with the most traffic left,
     * 3. otherwise the one with the lowest [MultifileHoster.getPrio] of those with more than [MIN_GB_FOR_UNCACHED] of
     *    traffic left, so slow torrents don't take the few active slots of TorBox, which those only it has cached need,
     * 4. if none has that much, the one with the most traffic left.
     * With equal traffic the lowest [MultifileHoster.getPrio] is taken.
     * A cached torrent without seeders can only come from a hoster which has it cached and the traffic for it. Null if
     * no hoster can take it. [transfers] are boat's transfers, those of a hoster count for its slots.
     */
    fun selectHoster(torrent: SearchHit, transfers: List<Transfer>): MultifileHoster? {
        val trafficByHoster = getRemainingTrafficInMBByHoster()
        val takingTheSize = multifileHosterList.filter { takesTheSizeOf(torrent, it) }
        val withTraffic = takingTheSize.filter { hasTrafficFor(torrent, it, trafficByHoster) }
        val candidates = if (torrent.cached.isNotEmpty() && torrent.seeder <= 0) {
            withTraffic.filter { isCachedAt(torrent, it) }
        } else {
            withTraffic.ifEmpty { takingTheSize }
        }
        val freeSlots = freeSlotsFor(transfers)
        val withAFreeSlot = candidates.filter { (freeSlots[it.getName()] ?: 1) > 0 }.ifEmpty { candidates }
        val traffic = { hoster: MultifileHoster -> trafficByHoster[hoster.getName()] ?: 0.0 }
        // multifileHosterList is sorted by the prio, so the first one is the one with the lowest
        return withAFreeSlot.filter { isCachedAt(torrent, it) }.maxByOrNull(traffic)
                ?: withAFreeSlot.firstOrNull { traffic(it) > MIN_GB_FOR_UNCACHED * 1024 }
                ?: withAFreeSlot.maxByOrNull(traffic)
    }

    /**
     * The active slots each hoster has left for a new transfer: [freeSlotsAt] less boat's transfers which wait to be sent
     * to it. Empty if the hosters can't be asked for their torrents, then every hoster counts as having one.
     */
    private fun freeSlotsFor(transfers: List<Transfer>): Map<String, Int> {
        val listed = runCatching { hosterTransfers }
                .onFailure { log.warn("the active slots of the hosters are unknown: {}", it.message) }
                .getOrNull() ?: return emptyMap()
        return multifileHosterList.associate { hoster ->
            val waiting = transfers.count { it.source == hoster.getName() && it.transferStatus == TransferStatus.ADDED }
            hoster.getName() to freeSlotsAt(hoster, transfers, listed.filter { it.source == hoster.getName() }) - waiting
        }
    }

    /**
     * The active slots all hosters have left for a new transfer ([freeSlotsFor]): torrents which are finished or failed
     * at a hoster don't take one, boat's transfers which wait to be sent to it do. Null if the hosters can't be asked
     * for their torrents.
     */
    fun freeActiveSlots(transfers: List<Transfer>): Int? =
        freeSlotsFor(transfers).takeIf { it.isNotEmpty() }?.values?.sumOf { it.coerceAtLeast(0) }

    /**
     * How many more transfers [hoster] takes now: its active limit minus what it still works on. That is the larger of
     * what it lists as active ([listed], also torrents boat didn't add) and the transfers boat sent it which aren't ready
     * yet (a torrent the hoster only queued may not be listed yet).
     */
    fun freeSlotsAt(hoster: MultifileHoster, transfers: List<Transfer>, listed: List<HosterTransfer>): Int {
        val listedActive = listed.count { it.isActive }
        val sentActive = transfers.count { it.source == hoster.getName() && it.transferStatus in HosterTransfer.ACTIVE_STATUSES }
        return (hoster.getMaximumActiveTransfers() - maxOf(listedActive, sentActive)).coerceAtLeast(0)
    }

    /**
     * The torrents at the multifilehosters. The status, the queue, the uploads and the cleanup all ask for them, each is
     * an API call per hoster: the list is reused for [Caches.HOSTER_TRANSFERS] and asked for again after boat added
     * or deleted a torrent.
     */
    val hosterTransfers: List<HosterTransfer>
        get() = cachedTransfers.get {
            Parallel.all(multifileHosterListForDownloads.map { multifileHoster -> { multifileHoster.getTransfers() } }).flatten()
        }

    /** The torrents at the hosters changed, the next [hosterTransfers] asks them again. */
    fun forgetTransfers() {
        cachedTransfers.forget()
    }

    /**
     * Asking the multifilehosters costs HTTP calls and this is needed very often, so the sum is reused for
     * [Caches.HOSTER_TRAFFIC].
     */
    fun getRemainingTrafficInMB(): Double = getRemainingTrafficInMBByHoster().values.sum()

    /** The traffic left at each multifilehoster by its name, reused for [Caches.HOSTER_TRAFFIC]. */
    fun getRemainingTrafficInMBByHoster(): Map<String, Double> = cachedRemainingTraffic.get {
        Parallel.all(multifileHosterList.map { multifileHoster -> { multifileHoster.getName() to multifileHoster.getRemainingTrafficInMB() } }).toMap()
    }

    /** Some traffic was used, the next [getRemainingTrafficInMBByHoster] asks the hosters again. */
    fun forgetRemainingTraffic() {
        cachedRemainingTraffic.forget()
    }

    fun getFiles(transfer: HosterTransfer): List<TorrentFile> {
        val hoster = multifileHosterList.firstOrNull { multifileHoster: MultifileHoster -> multifileHoster.getName() == transfer.source }
        return if (hoster != null) {
            hoster.getFiles(transfer)
        } else {
            log.error("no MFH Files present to be downloaded")
            ArrayList()
        }
    }

    fun delete(transfer: HosterTransfer) {
        val hoster = multifileHosterList.firstOrNull { multifileHoster: MultifileHoster -> multifileHoster.getName() == transfer.source }
        if (hoster != null) {
            log.info("Deleting torrent: {}", transfer)
            hoster.delete(transfer)
            forgetTransfers()
        } else {
            log.error("Deletion of Torrent not possible: {}", transfer.toString())
        }
    }

    /** What the hoster of the [transfer] lists for it, by its remote id or its info hash. */
    fun findHosterTransfer(transfer: Transfer): HosterTransfer? {
        val hoster = multifileHosterList.firstOrNull { it.getName() == transfer.source } ?: return null
        val infoHash = MagnetUris.infoHash(transfer.uri)
        return hoster.getTransfers().firstOrNull { listed ->
            (!transfer.remoteId.isNullOrEmpty() && listed.remoteId == transfer.remoteId) ||
                    (infoHash != null && listed.infoHash == infoHash)
        }
    }

    companion object {
        private val log by LoggerDelegate()

        /** A hoster with less traffic left gets uncached torrents only if no other has more, the rest is for cached ones. */
        const val MIN_GB_FOR_UNCACHED = 100
    }
}
