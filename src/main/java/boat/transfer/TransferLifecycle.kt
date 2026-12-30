package boat.transfer

import boat.transfer.TransferStatus.ADDED
import boat.transfer.TransferStatus.ADDED_TO_MULTIHOSTER
import boat.transfer.TransferStatus.DELETED
import boat.transfer.TransferStatus.DOWNLOADING_TO_MULTIHOSTER
import boat.transfer.TransferStatus.ERROR
import boat.transfer.TransferStatus.NONE
import boat.transfer.TransferStatus.READY_TO_BE_DOWNLOADED
import boat.transfer.TransferStatus.SERVER_ERROR
import boat.transfer.TransferStatus.UNKNOWN
import boat.transfer.TransferStatus.UPLOADING_TO_DRIVE
import boat.transfer.TransferStatus.UPLOADING_TO_MULTIHOSTER
import boat.transfer.TransferStatus.UPLOAD_TO_DRIVE_FAILED
import boat.transfer.TransferStatus.WAITING_FOR_TRAFFIC
import org.slf4j.LoggerFactory
import java.time.Duration
import java.time.Instant

/**
 * The life of a [Transfer], from being added until it is uploaded to the drive (then it is deleted) or removed by the
 * cleanup:
 *
 * ```
 * ADDED ──hoster accepts──▶ ADDED_TO_MULTIHOSTER ──sync──▶ DOWNLOADING_TO_MULTIHOSTER ──sync──▶ READY_TO_BE_DOWNLOADED
 *   │  ▲                                                                                          │      ▲
 *   │  └── retry due ── SERVER_ERROR ◀── hoster rejects (up to MAX_ADD_TO_HOSTER_RETRIES)         │      │ upload failed
 *   └── rejected too often / added twice ──▶ ERROR                                    upload starts      │ (retries left)
 *                                                                                                 ▼      │
 *                       UPLOAD_TO_DRIVE_FAILED ◀── upload failed (no retries left) ── UPLOADING_TO_DRIVE ┘
 * ```
 *
 * A ready transfer its hoster has no traffic for goes to [WAITING_FOR_TRAFFIC], also if the hoster refuses its running
 * upload for that, and back to [READY_TO_BE_DOWNLOADED] once there is enough. It uses up no retries. If another hoster
 * has it cached and the traffic for it, it starts again there from [ADDED].
 *
 * A ready transfer whose files hold no video is a fake, it goes to [ERROR] instead of being uploaded.
 * The sync with the hoster sets whatever the hoster says (also [ERROR], [DELETED], [UNKNOWN]), a restart starts again
 * from [ADDED] or, if the hoster still has the files, from [READY_TO_BE_DOWNLOADED]. Each transition sets the status
 * together with what belongs to it: the counters of the retries, the progress, [Transfer.errorSince] and the message.
 * The rules for how long a transfer is kept are in [boat.download.TransferCleanup.isTransferObsolete].
 */
object TransferLifecycle {
    private val log = LoggerFactory.getLogger(TransferLifecycle::class.java)

    /** How often an upload to the drive is tried again: every try downloads from the hoster, which costs traffic. */
    const val MAX_UPLOAD_TO_DRIVE_RETRIES = 2

    /** How often a hoster may reject a transfer in a row before it is an error. */
    const val MAX_ADD_TO_HOSTER_RETRIES = 5

    /** What the sync with a hoster can set: whatever the hoster says about the torrent. */
    private val FROM_HOSTER = setOf(
        ADDED_TO_MULTIHOSTER, DOWNLOADING_TO_MULTIHOSTER, UPLOADING_TO_MULTIHOSTER, READY_TO_BE_DOWNLOADED, ERROR, DELETED, UNKNOWN,
    )

    /** Where a restart by hand goes, from any status but a running upload (see [restart]). */
    private val RESTARTED = setOf(ADDED, READY_TO_BE_DOWNLOADED)

    /**
     * The statuses a transfer in a status may go to; staying in the same status is always allowed. The sync matches
     * the torrents of a hoster also to transfers it doesn't know as added yet, by their info hash.
     */
    val TRANSITIONS: Map<TransferStatus, Set<TransferStatus>> = mapOf(
        NONE to setOf(ADDED),
        ADDED to FROM_HOSTER + SERVER_ERROR + RESTARTED,
        SERVER_ERROR to FROM_HOSTER + SERVER_ERROR + RESTARTED,
        ADDED_TO_MULTIHOSTER to FROM_HOSTER + RESTARTED,
        DOWNLOADING_TO_MULTIHOSTER to FROM_HOSTER + RESTARTED,
        UPLOADING_TO_MULTIHOSTER to FROM_HOSTER + RESTARTED,
        UNKNOWN to FROM_HOSTER + RESTARTED,
        DELETED to FROM_HOSTER + RESTARTED,
        READY_TO_BE_DOWNLOADED to FROM_HOSTER + setOf(UPLOADING_TO_DRIVE, UPLOAD_TO_DRIVE_FAILED, WAITING_FOR_TRAFFIC) + RESTARTED,
        WAITING_FOR_TRAFFIC to FROM_HOSTER + RESTARTED,
        UPLOADING_TO_DRIVE to setOf(READY_TO_BE_DOWNLOADED, UPLOAD_TO_DRIVE_FAILED, WAITING_FOR_TRAFFIC),
        UPLOAD_TO_DRIVE_FAILED to RESTARTED,
        ERROR to FROM_HOSTER + RESTARTED,
    )

    fun isAllowed(from: TransferStatus, to: TransferStatus): Boolean = from == to || to in TRANSITIONS[from].orEmpty()

    /**
     * Sets the [status] and when the transfer went into an error. A transition which isn't in [TRANSITIONS] is logged,
     * not refused: the hoster has the last word about its torrents.
     */
    internal fun Transfer.moveTo(status: TransferStatus, now: Instant = Instant.now()) {
        if (!isAllowed(transferStatus, status)) log.warn("unexpected change of transfer {} from {} to {}", id, transferStatus, status)
        errorSince = if (status.isError()) errorSince.takeIf { transferStatus.isError() } ?: now else null
        transferStatus = status
    }

    private fun Transfer.resetProgress() {
        progressInPercentage = 0.0
        eta = Duration.ZERO
        speedBytesPerSecond = 0
    }

    /** The hoster took the transfer as [remoteId]. */
    fun Transfer.acceptedByHoster(remoteId: String?) {
        failedAddsToHoster = 0
        this.remoteId = remoteId
        progressedAt = Instant.now()
        moveTo(ADDED_TO_MULTIHOSTER)
    }

    /** The hoster has the torrent already from an earlier add, it can't be added again. */
    fun Transfer.addedTwice() = moveTo(ERROR)

    /**
     * The hoster rejected the transfer (e.g. it is down): it is sent again later ([SERVER_ERROR]), after
     * [MAX_ADD_TO_HOSTER_RETRIES] rejections it is an error. Returns true if it was given up on.
     */
    fun Transfer.rejectedByHoster(): Boolean {
        failedAddsToHoster++
        // maybe not cached there after all, then it needs an active slot like the others
        cachedAtHoster = false
        if (failedAddsToHoster > MAX_ADD_TO_HOSTER_RETRIES) {
            moveTo(ERROR)
            feedbackMessage = "$feedbackMessage, rejected by the hoster $failedAddsToHoster times, gave up"
            return true
        }
        moveTo(SERVER_ERROR)
        return false
    }

    /** The hoster is done with the download itself, going there or back is a change which counts as progress. */
    private val DOWNLOADED = setOf(UPLOADING_TO_MULTIHOSTER, READY_TO_BE_DOWNLOADED, WAITING_FOR_TRAFFIC)

    /**
     * What the hoster says about the torrent of the transfer. That it is ready doesn't end [WAITING_FOR_TRAFFIC], only
     * the traffic does ([trafficIsBack]).
     */
    fun Transfer.syncedWithHoster(hosterStatus: TransferStatus, progressInPercentage: Double, eta: Duration, speedBytesPerSecond: Long, remoteId: String?) {
        val status = if (transferStatus == WAITING_FOR_TRAFFIC && hosterStatus == READY_TO_BE_DOWNLOADED) WAITING_FOR_TRAFFIC else hosterStatus
        val gotFurther = progressInPercentage > this.progressInPercentage ||
            status != transferStatus && (status in DOWNLOADED || transferStatus in DOWNLOADED)
        progressedAt = if (gotFurther) Instant.now() else lastProgress
        moveTo(status)
        this.progressInPercentage = progressInPercentage
        this.eta = eta
        this.speedBytesPerSecond = speedBytesPerSecond
        this.remoteId = remoteId
    }

    /** The upload to the drive is running, with its progress so far. */
    fun Transfer.uploading(progressInPercentage: Double, eta: Duration, speedBytesPerSecond: Long) {
        moveTo(UPLOADING_TO_DRIVE)
        this.progressInPercentage = progressInPercentage
        this.eta = eta
        this.speedBytesPerSecond = speedBytesPerSecond
    }

    /**
     * The upload to the drive failed: it is tried again ([MAX_UPLOAD_TO_DRIVE_RETRIES] times, after the other waiting
     * transfers), then it is given up on and its files stay at the hoster for a restart. Returns true if it was given up on.
     */
    fun Transfer.uploadFailed(reason: String): Boolean {
        failedUploadsToDrive++
        resetProgress()
        if (failedUploadsToDrive > MAX_UPLOAD_TO_DRIVE_RETRIES) {
            moveTo(UPLOAD_TO_DRIVE_FAILED)
            feedbackMessage = "$reason $failedUploadsToDrive times, files kept on the multifilehoster"
            return true
        }
        moveTo(READY_TO_BE_DOWNLOADED)
        feedbackMessage = "$reason, retry $failedUploadsToDrive/$MAX_UPLOAD_TO_DRIVE_RETRIES"
        return false
    }

    /** Its hoster has not enough traffic left for it. That is no failed upload, so it uses up no retry. */
    fun Transfer.waitForTraffic() {
        resetProgress()
        moveTo(WAITING_FOR_TRAFFIC)
        feedbackMessage = "not enough traffic left at $source"
    }

    /** Its hoster has enough traffic for it again. */
    fun Transfer.trafficIsBack() {
        moveTo(READY_TO_BE_DOWNLOADED)
        feedbackMessage = "enough traffic at $source again"
    }

    /**
     * The files at the hoster hold no video, the torrent is a fake named like a release (e.g. an exe): nothing is
     * uploaded and nothing is tried again.
     */
    fun Transfer.fakeRelease(reason: String) {
        resetProgress()
        moveTo(ERROR)
        feedbackMessage = reason
    }

    /** The process was stopped while the upload ran, it starts again. */
    fun Transfer.uploadInterrupted() {
        moveTo(READY_TO_BE_DOWNLOADED)
        resetProgress()
        feedbackMessage = "upload interrupted by a restart"
    }

    /**
     * Started again by hand, with no retries used up: uploaded again if the hoster still has its files ([filesAtHoster]),
     * otherwise added again to a hoster (its torrent at the old hoster is gone), the caller picks the [Transfer.source].
     */
    fun Transfer.restart(filesAtHoster: Boolean) {
        failedUploadsToDrive = 0
        failedAddsToHoster = 0
        triedHosters = emptyList()
        progressedAt = null
        resetProgress()
        if (filesAtHoster) {
            moveTo(READY_TO_BE_DOWNLOADED)
        } else {
            remoteId = null
            moveTo(ADDED)
        }
    }

    /**
     * The torrent is added to the hoster [next], which has it [cached] or not. The [Transfer.source] [gotNowhere] with it
     * and isn't tried again, or it only has no traffic for it.
     */
    fun Transfer.changeHoster(next: String, cached: Boolean, reason: String, gotNowhere: Boolean = true) {
        if (gotNowhere) triedHosters = triedHosters + source
        source = next
        cachedAtHoster = cached
        failedAddsToHoster = 0
        remoteId = null
        progressedAt = null
        resetProgress()
        moveTo(ADDED)
        feedbackMessage = reason
    }
}
