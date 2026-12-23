package boat.hoster

import boat.transfer.Transfer
import boat.transfer.TransferStatus
import boat.core.Formatting
import boat.releases.MagnetUris
import java.time.Duration

/**
 * A transfer as a multifilehoster lists it: its id and state there. The persistent transfer of boat is
 * [boat.transfer.Transfer], what the search finds is a [boat.search.SearchHit].
 */
data class HosterTransfer(
    /** The name of the hoster. */
    val source: String,
    val name: String = "",
    /** For the logs and the status page, like "1.4 GiB", empty if it is unknown. */
    val size: String = "",
    /** The magnet uri, if the hoster tells it. */
    val magnetUri: String = "",
    /** The id at the hoster. */
    val remoteId: String = "",
    /** The status as the hoster says it, while boat uploads the files the progress of the upload. */
    val remoteStatusText: String = "",
    val remoteTransferStatus: TransferStatus = TransferStatus.NONE,
    /** The progress as the hoster says it, for the logs. */
    val remoteProgress: String? = null,
    val remoteProgressInPercent: Double = 0.0,
    val eta: Duration = Duration.ZERO,
    val speedBytesPerSecond: Long = 0,
    /** Premiumize: the folder of a transfer with more than one file. */
    val folderId: String? = null,
    /** Premiumize: the file of a single file transfer. */
    val fileId: String = "",
) {

    /** For the logs and the status page, plain text. */
    override fun toString(): String =
        "HosterTransfer[$name, $source" + (if (size.isNotEmpty()) ", $size" else "") +
            (if (remoteId.isNotEmpty()) ", remote $remoteId" else "") +
            (if (remoteStatusText.isNotEmpty()) ", \"$remoteStatusText\"" + (remoteProgress?.let { " $it" } ?: "") else "") + "]"

    /** Two listings of the same torrent are the same transfer. */
    override fun equals(other: Any?): Boolean = other is HosterTransfer && torrentId == other.torrentId

    override fun hashCode(): Int = torrentId.hashCode()

    /** Still at work at the hoster (queued, downloading or moving to its storage), it takes one of its active slots. */
    val isActive: Boolean
        get() = remoteTransferStatus in ACTIVE_STATUSES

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
            ?: "transfer-" + System.identityHashCode(this)

    companion object {
        /** The statuses of a transfer the hoster still works on, those count against its active limit. */
        val ACTIVE_STATUSES = setOf(
            TransferStatus.ADDED_TO_MULTIHOSTER, TransferStatus.DOWNLOADING_TO_MULTIHOSTER, TransferStatus.UPLOADING_TO_MULTIHOSTER,
        )

        /**
         * A transfer the hoster doesn't list (any more), as it should be there: its files are asked for by its remote
         * id, at the hoster it was added to.
         */
        fun assumedFor(transfer: Transfer) = HosterTransfer(
            source = transfer.source,
            name = transfer.hosterName,
            size = Formatting.humanReadableByteCountBinary(transfer.sizeInBytes),
            magnetUri = transfer.uri,
            remoteId = transfer.remoteId ?: "",
            remoteStatusText = transfer.feedbackMessage ?: "",
            remoteTransferStatus = transfer.transferStatus,
        )
    }
}
