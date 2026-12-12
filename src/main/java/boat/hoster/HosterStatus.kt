package boat.hoster

import boat.transfer.TransferStatus

/** The status of a transfer as boat sees it, from the status a hoster gives it. */
object HosterStatus {
    /** The `statusCode` of AllDebrid: 0-3 processing, 4 ready, 5-15 errors. */
    fun of(remoteStatusCode: Int?): TransferStatus =
        when (remoteStatusCode) {
            0 -> TransferStatus.ADDED_TO_MULTIHOSTER
            1 -> TransferStatus.DOWNLOADING_TO_MULTIHOSTER
            2, 3 -> TransferStatus.UPLOADING_TO_MULTIHOSTER
            4 -> TransferStatus.READY_TO_BE_DOWNLOADED
            in 5..15 -> TransferStatus.ERROR
            else -> TransferStatus.UNKNOWN
        }

    /** The `status` of Premiumize. */
    fun of(remoteStatus: String?): TransferStatus =
        when (remoteStatus) {
            "waiting", "queued" -> TransferStatus.ADDED_TO_MULTIHOSTER
            "finished", "seeding" -> TransferStatus.READY_TO_BE_DOWNLOADED
            "running" -> TransferStatus.DOWNLOADING_TO_MULTIHOSTER
            "deleted" -> TransferStatus.DELETED
            "banned", "error", "timeout" -> TransferStatus.ERROR
            else -> TransferStatus.UNKNOWN
        }
}
