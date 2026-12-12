package boat.hoster

import boat.search.SearchHit
import boat.core.TorrentFile

interface MultifileHoster {
    /** Adds a magnet uri or a direct download url. */
    fun addToDownloadQueue(uri: String): AddTransferResult
    fun getRemoteTorrents(): List<HosterTransfer>
    /** The [SearchHit.torrentId]s of those of the [torrents] the hoster has cached. */
    fun cachedTorrentIds(torrents: List<SearchHit>): Set<String>
    fun delete(remoteTorrent: HosterTransfer)
    fun getFilesFromTorrent(torrent: HosterTransfer): List<TorrentFile>
    fun getPrio(): Int
    fun getRemainingTrafficInMB(): Double
    fun getMaximumActiveTransfers(): Int
    fun getName(): String
    override fun toString(): String
}

/**
 * @param message raw response of the hoster
 * @param remoteId id of the transfer as listed by the hoster, null if the hoster couldn't resolve it
 */
data class AddTransferResult(val message: String, val remoteId: String? = null)
