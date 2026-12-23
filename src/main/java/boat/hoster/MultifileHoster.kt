package boat.hoster

import boat.search.SearchHit
import boat.core.TorrentFile

interface MultifileHoster {
    /** Adds a magnet uri or a direct download url. */
    fun addToDownloadQueue(uri: String): AddTransferResult
    fun getTransfers(): List<HosterTransfer>
    /** The [transfers] with their [HosterTransfer.size], for a hoster which doesn't list it: it is asked for them one by one. */
    fun withSizes(transfers: List<HosterTransfer>): List<HosterTransfer> = transfers
    /** The [SearchHit.torrentId]s of those of the [torrents] the hoster has cached. */
    fun cachedTorrentIds(torrents: List<SearchHit>): Set<String>
    /**
     * Like [cachedTorrentIds], with the names of the files of each cached torrent if the hoster lists them (null
     * otherwise): a torrent without a video is a fake.
     */
    fun cachedTorrentFiles(torrents: List<SearchHit>): Map<String, List<String>?> = cachedTorrentIds(torrents).associateWith { null }
    fun delete(transfer: HosterTransfer)
    fun getFiles(torrent: HosterTransfer): List<TorrentFile>
    fun getPrio(): Int
    fun getRemainingTrafficInMB(): Double
    fun getMaximumActiveTransfers(): Int
    /** Whether a torrent the hoster has cached starts even if all its active slots are taken. */
    fun startsCachedWithoutSlot(): Boolean = false
    /** The active slots boat leaves free of torrents the hoster doesn't have cached. */
    fun getSlotsKeptForCached(): Int = 0
    /** The largest torrent the hoster takes in bytes, 0 for no limit. A larger one is refused when it is added. */
    fun getMaximumTorrentSizeInBytes(): Long = 0
    fun getName(): String
    override fun toString(): String
}

/**
 * @param message raw response of the hoster
 * @param remoteId id of the transfer as listed by the hoster, null if the hoster couldn't resolve it
 */
data class AddTransferResult(val message: String, val remoteId: String? = null)
