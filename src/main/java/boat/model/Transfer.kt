package boat.model

import boat.info.MediaType
import boat.torrent.TorrentHelper.formatDuration
import boat.torrent.TorrentHelper.humanReadableByteCountBinary
import org.springframework.data.annotation.Id
import org.springframework.data.annotation.Version
import java.time.Duration
import java.time.Instant
import java.util.UUID


data class Transfer(
    @Id
    var id: String = UUID.randomUUID().toString(),
    var name: String = "",
    var remoteId: String? = null,
    var remoteMediaId: String? = null,
    var mediaType: MediaType? = null,
    var source: String = "☕",
    var uri: String = "",
    var transferStatus: TransferStatus = TransferStatus.NONE,
    var transferType: TransferType = TransferType.TORRENT,
    var progressInPercentage: Double = 0.0,
    var sizeInBytes: Long = 0,
    var feedbackMessage: String? = null,
    var eta: Duration = Duration.ZERO,
    /** Of the download at the hoster or the upload to the drive, 0 if unknown. */
    var speedBytesPerSecond: Long = 0,
    var failedUploadsToDrive: Int = 0,
    /** How often the hoster rejected the transfer in a row ([TransferStatus.SERVER_ERROR]). */
    var failedAddsToHoster: Int = 0,
    var updated: Instant = Instant.now(),
    /** Since when the transfer is in an error status, null if it is not. Set when saving, the cleanup keeps errors for a while. */
    var errorSince: Instant? = null,
    /** The season which was queued, null if none was. */
    var season: Int? = null,
    /**
     * Optimistic locking: a save of a transfer which was changed or deleted since it was read fails with an
     * [org.springframework.dao.OptimisticLockingFailureException] instead of overwriting the change (or bringing a
     * deleted transfer back). Null for a transfer which was never saved.
     */
    @Version
    var version: Long? = null,
) {
    /** For the logs, plain text. The info page shows it as html (`boat.web.toHtml`). */
    override fun toString(): String =
        "Transfer[$id, $name, ${transferStatus.name}, ${percentageString}, ${source.take(1)}" +
            (remoteId?.let { ", remote $it" } ?: "") + (remoteMediaId?.let { ", $it" } ?: "") +
            (feedbackMessage?.let { ", \"$it\"" } ?: "") + "]"

    /**
     * The name as reported by the multifilehoster, without the media title prefix ("<media title> | <hoster name>").
     * Functions instead of properties, so they don't get persisted.
     */
    fun hosterName(): String {
        return if (hasMediaTitlePrefix()) name.substringAfter(MEDIA_TITLE_SEPARATOR) else name
    }

    fun updateHosterName(hosterName: String) {
        name = if (hasMediaTitlePrefix()) name.substringBefore(MEDIA_TITLE_SEPARATOR) + MEDIA_TITLE_SEPARATOR + hosterName else hosterName
    }

    private fun hasMediaTitlePrefix(): Boolean {
        return remoteMediaId != null && name.contains(MEDIA_TITLE_SEPARATOR)
    }

    companion object {
        const val MEDIA_TITLE_SEPARATOR = " | "

        fun buildName(mediaTitle: String?, hosterName: String): String {
            return if (mediaTitle.isNullOrBlank()) hosterName else mediaTitle + MEDIA_TITLE_SEPARATOR + hosterName
        }
    }

    internal val type: String
        get() = transferType.string
    internal val percentageString: String
        get() = String.format("%.2f%%", progressInPercentage * 100.0)

    internal fun printSpeed(): String =
        if (speedBytesPerSecond > 0) ", " + humanReadableByteCountBinary(speedBytesPerSecond) + "/s" else ""

    internal fun printDuration(): String {
        return if (eta == Duration.ZERO) {
            ""
        } else {
            ", " + formatDuration(eta)
        }
    }
}