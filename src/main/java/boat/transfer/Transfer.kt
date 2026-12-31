package boat.transfer

import boat.media.MediaType
import boat.core.Formatting.formatDuration
import boat.core.Formatting.humanReadableByteCountBinary
import org.springframework.data.annotation.AccessType
import org.springframework.data.annotation.Id
import org.springframework.data.annotation.Version
import java.time.Duration
import java.time.Instant
import java.util.UUID

/**
 * Why a transfer replaces files the library has: the queue took it for a title wanted in at least [minimumHeight].
 * [episodes] are the episodes of [Transfer.season] it is for, null for the whole season (or a movie).
 * With [isSmaller] it was picked to save space: it never overwrites a file, the duplicate cleanup decides afterwards, and
 * nothing is searched again for it.
 */
data class QualityUpgrade(val minimumHeight: Int, val episodes: List<Int>? = null, val isSmaller: Boolean = false)

data class Transfer(
    @Id
    var id: String = UUID.randomUUID().toString(),
    /** The name the hoster reports for it, the release name until the hoster has it. */
    var hosterName: String = "",
    /** The title of the movie or series it was downloaded for, null if it was not downloaded for one. */
    var mediaTitle: String? = null,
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
    /** Set if it was queued to replace files of a lower quality, null if it was queued because it was missing. */
    var upgrade: QualityUpgrade? = null,
    /** Whether [source] had the torrent cached when it was picked, as far as known. */
    var cachedAtHoster: Boolean = false,
    /** The hosters which had the torrent before [source] and got nowhere with it, see [boat.download.StalledTransfers]. */
    var triedHosters: List<String> = emptyList(),
    /** The subtitles of a file of a Mediathek, which are uploaded with it, null for none. */
    var subtitleUri: String? = null,
    /**
     * When the download at the hoster last got further. Unlike [updated], which also changes with the speed and the eta.
     * Null before the hoster has it.
     */
    var progressedAt: Instant? = null,
    /** An admin wants it before the others: it gets the next free slot at its hoster and is the next upload. */
    var prioritized: Boolean = false,
    /**
     * Optimistic locking: a save of a transfer which was changed or deleted since it was read fails with an
     * [org.springframework.dao.OptimisticLockingFailureException] instead of overwriting the change (or bringing a
     * deleted transfer back). Null for a transfer which was never saved.
     */
    @Version
    var version: Long? = null,
) {
    /** Whether it is meant to replace this [episode] in the library, see [QualityUpgrade]. */
    fun replacesEpisode(season: Int, episode: Int): Boolean =
        upgrade?.let { this.season == season && (it.episodes == null || episode in it.episodes) } ?: false

    /** [progressedAt], or the last change of a transfer saved before that was kept. */
    internal val lastProgress: Instant
        get() = progressedAt ?: updated

    /** For the logs, plain text. The progress page shows it as html. */
    override fun toString(): String =
        "Transfer[$id, $name, ${transferStatus.name}, ${percentageString}, ${source.take(1)}" +
            (remoteId?.let { ", remote $it" } ?: "") + (remoteMediaId?.let { ", $it" } ?: "") +
            (feedbackMessage?.let { ", \"$it\"" } ?: "") + "]"

    /**
     * "<media title> | <hoster name>", or the hoster name without a media title, as the progress page and the logs show it.
     * It is saved too, through its getter, so a document always has the name which belongs to its two parts, and an
     * older version of boat, which only knows the name, can still read it. What is read from the database is ignored:
     * the two parts are the data ([boat.transfer.TransferService.splitNamesOfOlderTransfers] fills them in once).
     */
    @get:AccessType(AccessType.Type.PROPERTY)
    var name: String
        get() = if (mediaTitle.isNullOrBlank()) hosterName else mediaTitle + MEDIA_TITLE_SEPARATOR + hosterName
        @Suppress("UNUSED_PARAMETER")
        set(value) = Unit

    companion object {
        const val MEDIA_TITLE_SEPARATOR = " | "

        /** The order of the uploads: the [prioritized] ones first, each by their last change, the oldest first. */
        val UPLOAD_ORDER: Comparator<Transfer> = compareBy({ !it.prioritized }, { it.updated })

        /** The [prioritized] ones first, otherwise in the order they are in. */
        fun prioritizedFirst(transfers: List<Transfer>): List<Transfer> = transfers.sortedBy { !it.prioritized }

        /**
         * The media title and the hoster name of a [name] saved before they were fields of their own. Only a transfer
         * downloaded for a title ([hasRemoteMediaId]) has a title in its name, the name of another one is the hoster name
         * as it is, " | " included.
         */
        fun splitName(name: String, hasRemoteMediaId: Boolean): Pair<String?, String> =
            if (hasRemoteMediaId && name.contains(MEDIA_TITLE_SEPARATOR)) name.substringBefore(MEDIA_TITLE_SEPARATOR) to name.substringAfter(MEDIA_TITLE_SEPARATOR)
            else null to name
    }

    internal val type: String
        get() = transferType.string
    internal val percentageString: String
        get() = String.format("%.2f%%", progressInPercentage * 100.0)

    /** The size after the progress on the progress page, empty if it is unknown (0). */
    internal fun printSize(): String =
        if (sizeInBytes > 0) ", " + humanReadableByteCountBinary(sizeInBytes) else ""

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