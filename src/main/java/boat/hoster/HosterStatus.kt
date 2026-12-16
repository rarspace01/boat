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

    /**
     * The `download_state` of TorBox (qBittorrent's states and its own) with `download_finished` and
     * `download_present`: only a torrent whose files are on TorBox's servers can be downloaded, `completed` alone
     * doesn't say that.
     */
    fun ofTorbox(downloadState: String?, downloadFinished: Boolean, downloadPresent: Boolean): TransferStatus {
        if (downloadFinished && downloadPresent) return TransferStatus.READY_TO_BE_DOWNLOADED
        val state = downloadState?.lowercase()?.trim() ?: ""
        return when {
            state.contains("error") || state.startsWith("failed") || state == "missingfiles" -> TransferStatus.ERROR
            state.startsWith("downloading") || state.startsWith("stalled") || state == "forceddl" -> TransferStatus.DOWNLOADING_TO_MULTIHOSTER
            state.startsWith("uploading") || state == "completed" || state == "cached" || downloadFinished -> TransferStatus.UPLOADING_TO_MULTIHOSTER
            state == "metadl" || state.startsWith("checking") || state.startsWith("queued") || state.startsWith("paused") ||
                state == "allocating" -> TransferStatus.ADDED_TO_MULTIHOSTER
            else -> TransferStatus.UNKNOWN
        }
    }
}
