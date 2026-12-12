package boat.multifileHoster

import boat.model.Transfer
import boat.torrent.Torrent
import boat.torrent.TorrentFile
import boat.utilities.LoggerDelegate
import boat.utilities.Parallel
import java.util.concurrent.TimeUnit
import java.util.function.Consumer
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
    internal var remoteTorrentsCacheNanos: Long = TimeUnit.SECONDS.toNanos(REMOTE_TORRENTS_CACHE_SECONDS)

    fun getCachedStateOfTorrents(returnResults: List<Torrent>): List<Torrent> {
        multifileHosterList.forEach(
                Consumer { multifileHoster: MultifileHoster ->
                    multifileHoster.enrichCacheStateOfTorrents(
                            returnResults
                    )
                }
        )
        return returnResults
    }

    /** The hoster with the most traffic left among those which have the torrent cached and more than it needs. */
    fun cachedHosterWithTrafficFor(torrent: Torrent, minimumTrafficInMB: Double): MultifileHoster? {
        if (torrent.cached.isEmpty()) return null
        val trafficByHoster = getRemainingTrafficInMBByHoster()
        val sizeInMB = torrent.getByteSize() / 1024.0 / 1024.0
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

    fun selectHosterByPrio(torrent: Torrent): MultifileHoster {
        val trafficByHoster = getRemainingTrafficInMBByHoster()
        val sizeInMB = torrent.getByteSize() / 1024.0 / 1024.0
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
     * an API call per hoster: the list is reused for [REMOTE_TORRENTS_CACHE_SECONDS] and asked for again after boat added
     * or deleted a torrent. Every caller gets copies, some change the torrents they get.
     */
    val remoteTorrents: List<Torrent>
        get() {
            val cached = cachedRemoteTorrents
            val now = System.nanoTime()
            val torrents = if (cached != null && now - cached.first < remoteTorrentsCacheNanos) {
                cached.second
            } else {
                Parallel.all(multifileHosterListForDownloads.map { multifileHoster -> { multifileHoster.getRemoteTorrents() } })
                    .flatten().also { cachedRemoteTorrents = now to it }
            }
            return torrents.map { it.copy(cached = it.cached.toMutableList(), fileList = it.fileList.toList()) }
        }

    @Volatile
    private var cachedRemoteTorrents: Pair<Long, List<Torrent>>? = null

    /** The torrents at the hosters changed, the next [remoteTorrents] asks them again. */
    fun forgetRemoteTorrents() {
        cachedRemoteTorrents = null
    }

    /**
     * Asking the multifilehosters costs HTTP calls and this is needed very often, so the sum is reused for
     * [TRAFFIC_CACHE_SECONDS].
     */
    fun getRemainingTrafficInMB(): Double = getRemainingTrafficInMBByHoster().values.sum()

    /** The traffic left at each multifilehoster by its name, reused for [TRAFFIC_CACHE_SECONDS]. */
    fun getRemainingTrafficInMBByHoster(): Map<String, Double> {
        val cached = cachedRemainingTraffic
        val now = System.nanoTime()
        if (cached != null && now - cached.first < TimeUnit.SECONDS.toNanos(TRAFFIC_CACHE_SECONDS)) {
            return cached.second
        }
        val remainingTraffic = Parallel.all(multifileHosterList.map { multifileHoster ->
            { multifileHoster.getName() to multifileHoster.getRemainingTrafficInMB() }
        }).toMap()
        cachedRemainingTraffic = now to remainingTraffic
        return remainingTraffic
    }

    /** Some traffic was used, the next [getRemainingTrafficInMBByHoster] asks the hosters again. */
    fun forgetRemainingTraffic() {
        cachedRemainingTraffic = null
    }

    @Volatile
    private var cachedRemainingTraffic: Pair<Long, Map<String, Double>>? = null

    fun getFilesFromTorrent(torrentToBeDownloaded: Torrent): List<TorrentFile> {
        val hoster = multifileHosterList.firstOrNull { multifileHoster: MultifileHoster -> multifileHoster.getName() == torrentToBeDownloaded.source }
        return if (hoster != null) {
            hoster.getFilesFromTorrent(torrentToBeDownloaded)
        } else {
            log.error("no MFH Files present to be downloaded")
            ArrayList()
        }
    }

    fun delete(torrent: Torrent) {
        val hoster = multifileHosterList.firstOrNull { multifileHoster: MultifileHoster -> multifileHoster.getName() == torrent.source }
        if (hoster != null) {
            log.info("Deleting torrent: {}", torrent)
            hoster.delete(torrent)
            forgetRemoteTorrents()
        } else {
            log.error("Deletion of Torrent not possible: {}", torrent.toString())
        }
    }

    fun findRemoteTorrent(transfer: Transfer): Torrent? {
        val hoster = multifileHosterList.firstOrNull { it.getName() == transfer.source } ?: return null
        val infoHash = Torrent.of(transfer.uri).infoHash
        return hoster.getRemoteTorrents().firstOrNull { remoteTorrent ->
            (!transfer.remoteId.isNullOrEmpty() && remoteTorrent.remoteId == transfer.remoteId) ||
                    (infoHash != null && remoteTorrent.infoHash == infoHash)
        }
    }

    companion object {
        private val log by LoggerDelegate()
        const val TRAFFIC_CACHE_SECONDS = 30L
        const val REMOTE_TORRENTS_CACHE_SECONDS = 10L

        /** A new transfer goes to a multifilehoster with more traffic left than this (and than the torrent needs). */
        private const val MIN_TRAFFIC_FOR_NEW_TRANSFER_MB = 30000.0
    }
}
