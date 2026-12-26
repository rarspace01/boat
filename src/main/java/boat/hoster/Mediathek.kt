package boat.hoster

import boat.core.Formatting
import boat.core.HttpHelper
import boat.core.LoggerDelegate
import boat.core.TorrentFile
import boat.releases.MediathekLinks
import boat.search.SearchHit
import boat.transfer.Transfer
import boat.transfer.TransferStatus

/**
 * The files of the public broadcasters, uploaded right from their servers to the library. There is nothing to wait for
 * and nothing to delete there: what it "has" are the transfers of boat themselves, so it survives a restart.
 */
class Mediathek(private val httpHelper: HttpHelper, private val transfers: () -> List<Transfer>) : DirectLinkHoster {

    override fun takes(uri: String): Boolean = MediathekLinks.isVideoFile(uri)

    /** The uri is the remote id. */
    override fun addToDownloadQueue(uri: String): AddTransferResult =
        if (takes(uri)) AddTransferResult("ready at the broadcaster", uri) else AddTransferResult("error: no video file of a public broadcaster")

    override fun getTransfers(): List<HosterTransfer> =
        transfers().filter { it.source == NAME && it.transferStatus !in NOT_LISTED }.map { transfer ->
            HosterTransfer(
                source = NAME, name = transfer.hosterName, size = Formatting.humanReadableByteCountBinary(transfer.sizeInBytes),
                magnetUri = transfer.uri, remoteId = transfer.uri, remoteStatusText = "ready",
                remoteTransferStatus = TransferStatus.READY_TO_BE_DOWNLOADED, remoteProgressInPercent = 1.0,
            )
        }

    override fun getFiles(torrent: HosterTransfer): List<TorrentFile> {
        val uri = torrent.magnetUri.takeIf(::takes) ?: return emptyList()
        val name = torrent.name.removeSuffix(EXTENSION).ifBlank { uri.substringAfterLast('/').removeSuffix(EXTENSION) }
        val transfer = transfers().firstOrNull { it.source == NAME && it.uri == uri }
        // only about right, but the upload has to see that the video is the largest file, not its subtitles
        val size = transfer?.sizeInBytes?.takeIf { it > 0 } ?: UNKNOWN_SIZE_BYTES
        val video = TorrentFile(id = uri, name = name + EXTENSION, filesize = size, url = uri)
        return listOfNotNull(video, transfer?.subtitleUri?.takeIf(MediathekLinks::isSubtitle)?.let { subtitleOf(it, name) })
    }

    /** The subtitles of the broadcaster as srt. A video whose subtitles can't be read is uploaded without them. */
    private fun subtitleOf(subtitleUri: String, name: String): TorrentFile? {
        val srt = EbuTtSubtitles.toSrt(httpHelper.getPage(subtitleUri, HttpHelper.SHORT_TIMEOUT))
        if (srt == null) log.warn("the subtitles of [{}] can't be read, it is uploaded without them", name)
        return srt?.let { TorrentFile(id = subtitleUri, name = "$name.de.srt", filesize = it.toByteArray().size.toLong(), url = subtitleUri, content = it) }
    }

    override fun delete(transfer: HosterTransfer) = Unit
    override fun cachedTorrentIds(torrents: List<SearchHit>): Set<String> = emptySet()
    override fun getPrio(): Int = 100
    override fun getRemainingTrafficInMB(): Double = Alldebrid.UNLIMITED_TRAFFIC_MB
    override fun getMaximumActiveTransfers(): Int = 1000
    override fun startsCachedWithoutSlot(): Boolean = true
    override fun getName(): String = NAME
    override fun toString(): String = NAME

    companion object {
        const val NAME = "Mediathek"
        private val log by LoggerDelegate()
        private const val EXTENSION = ".mp4"

        /** For a video whose size isn't listed. */
        private const val UNKNOWN_SIZE_BYTES = 1024L * 1024 * 1024

        /** Not sent yet, or done with: an error must not be ready again by itself. */
        private val NOT_LISTED = setOf(TransferStatus.NONE, TransferStatus.ADDED, TransferStatus.SERVER_ERROR, TransferStatus.ERROR, TransferStatus.DELETED)
    }
}
