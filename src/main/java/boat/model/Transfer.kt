package boat.model

import org.springframework.web.util.HtmlUtils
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
    /** For the logs, plain text. The info page shows [toHtml]. */
    override fun toString(): String =
        "Transfer[$id, $name, ${transferStatus.name}, ${percentageString}, ${source.take(1)}" +
            (remoteId?.let { ", remote $it" } ?: "") + (remoteMediaId?.let { ", $it" } ?: "") +
            (feedbackMessage?.let { ", \"$it\"" } ?: "") + "]"

    /** The line of the transfer on the info page, everything from outside is escaped. */
    fun toHtml(): String {
        return String.format(
            "\n<br/>[<!-- ID:[%s]RID:[%s]MID:[%s]MT:[%s] -->%s%s,\uD83C\uDFE0%s,%s,%s,%s<!-- MSG: %s -->%s<!-- ,%s -->]", esc(id), esc(remoteId), esc(remoteMediaId), mediaType, esc(name), visibleMediaId(),
            esc(source.take(1)), transferStatus.string, type, percentageString, esc(feedbackMessage),
            printDuration() + printSpeed(),
            updated
        )
    }

    /** The remote media id (e.g. `tmdb-27205`) shown next to the name, so it can be checked on the info page. */
    private fun visibleMediaId(): String = remoteMediaId?.takeIf { it.isNotBlank() }?.let { " <small>(${esc(it)})</small>" } ?: ""

    // the transfer is written into html (info page), names come from search engines and hosters
    private fun esc(value: String?): String? = value?.let { HtmlUtils.htmlEscape(it) }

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

    private val type: String
        get() = transferType.string
    private val percentageString: String
        get() = String.format("%.2f%%", progressInPercentage * 100.0)

    private fun printSpeed(): String =
        if (speedBytesPerSecond > 0) ", " + humanReadableByteCountBinary(speedBytesPerSecond) + "/s" else ""

    private fun printDuration(): String {
        return if (eta == Duration.ZERO) {
            ""
        } else {
            ", " + formatDuration(eta)
        }
    }
}