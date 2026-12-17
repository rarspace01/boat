package boat.hoster

import boat.core.Caches
import boat.core.Expiring
import java.time.Duration
import boat.transfer.Transfer
import boat.search.CacheStateLookup
import boat.search.SearchHit
import boat.releases.MagnetUris
import boat.core.TorrentFile
import boat.core.LoggerDelegate
import boat.core.Parallel
import org.springframework.stereotype.Component

/**
 * The multifilehosters as boat sees them: their list (by [MultifileHoster.getPrio]), their torrents and their traffic
 * (both reused for a few seconds, each is an API call per hoster), which hoster a torrent goes to, and the files and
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

    /** The hits in the same order, as copies which name the hosters that have them [SearchHit.cached]. */
    override fun getCachedStateOfTorrents(returnResults: List<SearchHit>): List<SearchHit> {
        val cachedIdsByHoster = multifileHosterList.map { it.getName() to it.cachedTorrentIds(returnResults) }
        return returnResults.map { hit ->
            val hostersHavingIt = cachedIdsByHoster.filter { (_, ids) -> hit.torrentId in ids }.map { (name, _) -> name }
            if (hostersHavingIt.isEmpty()) hit else hit.copy(cached = hit.cached + hostersHavingIt)
        }
    }

    override fun canTakeCached(torrent: SearchHit): Boolean = cachedHosterWithTrafficFor(torrent, minimumTrafficInMB = 0.0) != null

    /**
     * Whether [hoster] takes a torrent of the size of [torrent] ([MultifileHoster.getMaximumTorrentSizeInBytes]); one of
     * unknown size (0) is taken. Asked after the traffic: TorBox learns its plan, and with it its limit, from that.
     */
    private fun takesTheSizeOf(torrent: SearchHit, hoster: MultifileHoster): Boolean {
        val limit = hoster.getMaximumTorrentSizeInBytes()
        return limit <= 0 || torrent.sizeInBytes <= limit
    }

    /**
     * The hoster with the most traffic left among those which have the torrent cached, more than it needs and take
     * torrents of its size.
     */
    fun cachedHosterWithTrafficFor(torrent: SearchHit, minimumTrafficInMB: Double): MultifileHoster? {
        if (torrent.cached.isEmpty()) return null
        val trafficByHoster = getRemainingTrafficInMBByHoster()
        val sizeInMB = torrent.sizeInBytes / 1024.0 / 1024.0
        return multifileHosterList
                .filter { torrent.cached.contains(it.getName()) && takesTheSizeOf(torrent, it) }
                .map { it to (trafficByHoster[it.getName()] ?: 0.0) }
                .filter { (_, traffic) -> traffic >= minimumTrafficInMB && traffic > sizeInMB }
                .maxByOrNull { (_, traffic) -> traffic }
                ?.first
    }

    /** The hoster with the most traffic left among those which take torrents of the size of [torrent], null if none does. */
    fun hosterWithTheMostTraffic(torrent: SearchHit): MultifileHoster? {
        val trafficByHoster = getRemainingTrafficInMBByHoster()
        return multifileHosterList.filter { takesTheSizeOf(torrent, it) }.maxByOrNull { trafficByHoster[it.getName()] ?: 0.0 }
    }

    fun selectHosterByPrio(torrent: SearchHit): MultifileHoster {
        val trafficByHoster = getRemainingTrafficInMBByHoster()
        val sizeInMB = torrent.sizeInBytes / 1024.0 / 1024.0
        // enough for this torrent and some more
        // a hoster refuses a torrent above its size limit, unless none takes it
        val takingTheSize = multifileHosterList.filter { takesTheSizeOf(torrent, it) }.ifEmpty { multifileHosterList }
        val listOfMultiHostersWithTrafficLeft = takingTheSize.filter { multifileHoster ->
            val traffic = trafficByHoster[multifileHoster.getName()] ?: 0.0
            traffic > MIN_TRAFFIC_FOR_NEW_TRANSFER_MB && traffic > sizeInMB
        }
        val potentialMultiHosters = listOfMultiHostersWithTrafficLeft.ifEmpty { takingTheSize }
        return potentialMultiHosters.minByOrNull { it.getPrio() } ?: potentialMultiHosters.first()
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

        /** A new transfer goes to a multifilehoster with more traffic left than this (and than the torrent needs). */
        private const val MIN_TRAFFIC_FOR_NEW_TRANSFER_MB = 30000.0
    }
}
