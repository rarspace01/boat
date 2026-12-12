package boat.torrent

import boat.model.TransferStatus
import java.time.Duration

/** A torrent at a multifilehoster, with the state of its transfer there. The search finds [SearchHit]s. */
data class Torrent(
    /** The name of the hoster. */
    var source: String = "NONE",
    var name: String = "",
    var size: String = "",
    var sizeInMB: Double = 0.0,
    var magnetUri: String = "",
    var remoteStatusText: String = "",
    var remoteStatusCode: Int = 0,
    var remoteTransferStatus: TransferStatus = TransferStatus.NONE,
    var localTransferStatus: TransferStatus = TransferStatus.NONE,
    var remoteProgress: String? = null,
    var remoteProgressInPercent: Double = 0.0,
    var progress: String? = null,
    var eta: Duration = Duration.ZERO,
    var speedBytesPerSecond: Long = 0,
    var remoteId: String = "",
    var folder_id: String? = null,
    var file_id: String = "",
    var fileList: List<TorrentFile> = mutableListOf(),
) {

    /** For the logs and the source of the info page, plain text. */
    override fun toString(): String =
        "Torrent[$name, $source" + (if (size.isNotEmpty()) ", $size" else "") +
            (if (remoteId.isNotEmpty()) ", remote $remoteId" else "") +
            (if (remoteStatusText.isNotEmpty()) ", \"$remoteStatusText\"" + (remoteProgress?.let { " $it" } ?: "") else "") + "]"

    override fun equals(other: Any?): Boolean {
        return other is Torrent && torrentId == other.torrentId
    }

    override fun hashCode(): Int {
        return torrentId.hashCode()
    }

    /** The btih hash of the magnet uri, null for other uris (e.g. direct download urls). */
    val infoHash: String?
        get() = MagnetUris.infoHash(magnetUri)

    /**
     * Never empty: the info hash, else the remote id, else the uri, else an id of this instance. An empty id would be
     * contained in every uri and so match any transfer.
     */
    val torrentId: String
        get() = infoHash
            ?: remoteId.ifEmpty { null }
            ?: magnetUri.ifEmpty { null }
            ?: "torrent-" + System.identityHashCode(this)

    companion object {
        /** A torrent to add to a hoster, it only needs the uri. */
        fun of(magnetUri: String): Torrent = Torrent(source = "🖥", magnetUri = magnetUri)
    }
}
