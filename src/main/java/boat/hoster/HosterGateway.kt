package boat.hoster

import boat.core.Caches
import boat.core.Expiring
import java.time.Duration
import boat.transfer.Transfer
import boat.search.SearchHit
import boat.releases.MagnetUris
import boat.core.TorrentFile
import boat.core.LoggerDelegate
import boat.core.Parallel
import org.springframework.stereotype.Component

/**
 * The multifilehosters as boat sees them: their list (by [MultifileHoster.getPrio]), their torrents and their traffic
 * (both reused for a few seconds, each is an API call per hoster), which hoster a torrent goes to, and the files and
 * the deletion of a torrent at its hoster.
 */
@Component
class HosterGateway(
    /** See [HosterConfiguration], the one with the lowest [MultifileHoster.getPrio] first. */
    multifileHosters: List<MultifileHoster>,
) {
    val multifileHosterList: List<MultifileHoster> = multifileHosters.sortedBy { it.getPrio() }
    val multifileHosterListForDownloads: List<MultifileHoster> = multifileHosterList

    /** How long [remoteTorrents] reuses the list of the hosters, shorter in tests. */
    internal var remoteTorrentsTtl: Duration = Caches.REMOTE_TORRENTS

    private val cachedRemoteTorrents = Expiring<List<HosterTransfer>> { remoteTorrentsTtl }

    private val cachedRemainingTraffic = Expiring<Map<String, Double>>(Caches.HOSTER_TRAFFIC)

    /** The hits in the same order, as copies which name the hosters that have them [SearchHit.cached]. */
    fun getCachedStateOfTorrents(returnResults: List<SearchHit>): List<SearchHit> {
        val cachedIdsByHoster = multifileHosterList.map { it.getName() to it.cachedTorrentIds(returnResults) }
        return returnResults.map { hit ->
            val hostersHavingIt = cachedIdsByHoster.filter { (_, ids) -> hit.torrentId in ids }.map { (name, _) -> name }
            if (hostersHavingIt.isEmpty()) hit else hit.copy(cached = hit.cached + hostersHavingIt)
        }
    }

    /** The hoster with the most traffic left among those which have the torrent cached and more than it needs. */
    fun cachedHosterWithTrafficFor(torrent: SearchHit, minimumTrafficInMB: Double): MultifileHoster? {
        if (torrent.cached.isEmpty()) return null
        val trafficByHoster = getRemainingTrafficInMBByHoster()
        val sizeInMB = torrent.sizeInBytes / 1024.0 / 1024.0
        return multifileHosterList
                .filter { torrent.cached.contains(it.getName()) }
                .map { it to (trafficByHoster[it.getName()] ?: 0.0) }
                .filter { (_, traffic) -> traffic >= minimumTrafficInMB && traffic > sizeInMB }
                .maxByOrNull { (_, traffic) -> traffic }
                ?.first
    }

    fun hosterWithTheMostTraffic(): MultifileHoster {
        val trafficByHoster = getRemainingTrafficInMBByHoster()
        return multifileHosterList.maxBy { trafficByHoster[it.getName()] ?: 0.0 }
    }

    fun selectHosterByPrio(torrent: SearchHit): MultifileHoster {
        val trafficByHoster = getRemainingTrafficInMBByHoster()
        val sizeInMB = torrent.sizeInBytes / 1024.0 / 1024.0
        // enough for this torrent and some more
        val listOfMultiHostersWithTrafficLeft = multifileHosterList.filter { multifileHoster ->
            val traffic = trafficByHoster[multifileHoster.getName()] ?: 0.0
            traffic > MIN_TRAFFIC_FOR_NEW_TRANSFER_MB && traffic > sizeInMB
        }
        val potentialMultiHosters = listOfMultiHostersWithTrafficLeft.ifEmpty { multifileHosterList }
        return potentialMultiHosters.minByOrNull { it.getPrio() } ?: potentialMultiHosters.first()
    }

    /**
     * The torrents at the multifilehosters. The status, the queue, the uploads and the cleanup all ask for them, each is
     * an API call per hoster: the list is reused for [Caches.REMOTE_TORRENTS] and asked for again after boat added
     * or deleted a torrent.
     */
    val remoteTorrents: List<HosterTransfer>
        get() = cachedRemoteTorrents.get {
            Parallel.all(multifileHosterListForDownloads.map { multifileHoster -> { multifileHoster.getRemoteTorrents() } }).flatten()
        }

    /** The torrents at the hosters changed, the next [remoteTorrents] asks them again. */
    fun forgetRemoteTorrents() {
        cachedRemoteTorrents.forget()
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

    fun getFilesFromTorrent(torrentToBeDownloaded: HosterTransfer): List<TorrentFile> {
        val hoster = multifileHosterList.firstOrNull { multifileHoster: MultifileHoster -> multifileHoster.getName() == torrentToBeDownloaded.source }
        return if (hoster != null) {
            hoster.getFilesFromTorrent(torrentToBeDownloaded)
        } else {
            log.error("no MFH Files present to be downloaded")
            ArrayList()
        }
    }

    fun delete(torrent: HosterTransfer) {
        val hoster = multifileHosterList.firstOrNull { multifileHoster: MultifileHoster -> multifileHoster.getName() == torrent.source }
        if (hoster != null) {
            log.info("Deleting torrent: {}", torrent)
            hoster.delete(torrent)
            forgetRemoteTorrents()
        } else {
            log.error("Deletion of Torrent not possible: {}", torrent.toString())
        }
    }

    fun findRemoteTorrent(transfer: Transfer): HosterTransfer? {
        val hoster = multifileHosterList.firstOrNull { it.getName() == transfer.source } ?: return null
        val infoHash = MagnetUris.infoHash(transfer.uri)
        return hoster.getRemoteTorrents().firstOrNull { remoteTorrent ->
            (!transfer.remoteId.isNullOrEmpty() && remoteTorrent.remoteId == transfer.remoteId) ||
                    (infoHash != null && remoteTorrent.infoHash == infoHash)
        }
    }

    companion object {
        private val log by LoggerDelegate()

        /** A new transfer goes to a multifilehoster with more traffic left than this (and than the torrent needs). */
        private const val MIN_TRAFFIC_FOR_NEW_TRANSFER_MB = 30000.0
    }
}
