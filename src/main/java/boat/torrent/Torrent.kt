package boat.torrent

import boat.info.MediaType
import boat.model.TransferStatus
import java.time.Duration
import java.util.*
import java.util.regex.Pattern

data class Torrent(
    var source: String = "NONE",
    var name: String = "",
    var date: Date? = null,
    var size: String = "",
    var sizeInMB: Double = 0.0,
    var seeder: Int = -1,
    var leecher: Int = -1,
    var magnetUri: String = "",
    var category: String? = null,
    var searchRating: Double = 0.0,
    /** How the rating came about, as plain text, the search results have it in a comment. */
    var debugRating: String = "",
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
    var remoteUrl: String = "",
    var cached: MutableList<String> = mutableListOf(),
    var fileList: List<TorrentFile> = mutableListOf(),
    var isVerified: Boolean = false,
    var statsVerified: Boolean = false,

    ) : Comparable<Torrent> {

    private val magnetPattern = Pattern.compile("(btih:)([a-zA-Z0-9]*)&*")
    private val magnetNamePattern = Pattern.compile("[?&]dn=([^&]*)", Pattern.CASE_INSENSITIVE)
    /** For the logs, plain text. The search results and the info page show it as html (`boat.web.toHtml`). */
    override fun toString(): String =
        "Torrent[$name, $source" + (if (size.isNotEmpty()) ", $size" else "") + (if (seeder >= 0) ", S/L $seeder/$leecher" else "") +
            (if (cached.isNotEmpty()) ", cached at $cached" else "") +
            (if (remoteId.isNotEmpty()) ", remote $remoteId" else "") +
            (if (remoteStatusText.isNotEmpty()) ", \"$remoteStatusText\"" + (remoteProgress?.let { " $it" } ?: "") else "") + "]"

    internal fun isNotARemoteTorrent(magnetUriBase64: String): Boolean {
        return magnetUriBase64.isNotEmpty() && remoteStatusText.isEmpty()
    }

    internal fun retrieveSourceName(): String {
        return if (isRemoteTorrent && source.isNotEmpty()) source[0].toString() else source
    }

    internal val isRemoteTorrent: Boolean
        get() = remoteId.isNotEmpty()

    override fun equals(other: Any?): Boolean {
        return other is Torrent && torrentId == other.torrentId
    }

    override fun hashCode(): Int {
        return torrentId.hashCode()
    }

    /**
     * The btih hash of the magnet uri, null for other uris (e.g. direct download urls).
     */
    val infoHash: String?
        get() {
            if (magnetUri.isEmpty()) {
                return null
            }
            val matcher = magnetPattern.matcher(magnetUri)
            return if (matcher.find() && matcher.group(2).isNotEmpty()) matcher.group(2).lowercase(Locale.ROOT) else null
        }

    /**
     * Never empty: the info hash, else the remote id, else the uri, else an id of this instance. An empty id would be
     * contained in every uri and so match any transfer.
     */
    val torrentId: String
        get() = infoHash
            ?: remoteId.ifEmpty { null }
            ?: magnetUri.ifEmpty { null }
            ?: "torrent-" + System.identityHashCode(this)
    val torrentNameFromUri: String?
        get() {
            if (magnetUri.isEmpty()) {
                return null
            }
            val matcher = magnetNamePattern.matcher(magnetUri)
            return if (matcher.find() && matcher.group(1).isNotBlank()) {
                matcher.group(1)
            } else {
                null
            }
        }
    /** By size, the same size compares equal (the old order never did, which breaks sorting). */
    override fun compareTo(other: Torrent): Int = sizeInMB.compareTo(other.sizeInMB)

    fun getByteSize(): Long {
        return (sizeInMB * 1024 * 1024).toLong()
    }

    companion object {
        fun of(magnetUri: String): Torrent {
            return Torrent(
                source = "\uD83D\uDDA5",
                name = "",
                size = "",
                magnetUri = magnetUri,
                remoteStatusText = "",
                remoteTransferStatus = TransferStatus.NONE,
                localTransferStatus = TransferStatus.NONE,
                remoteId = "",
            )
        }
    }
}
