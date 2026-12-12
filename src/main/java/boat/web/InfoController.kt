package boat.web

import boat.admin.AdminController
import boat.info.MediaItem
import boat.info.QueueService
import boat.library.CloudService
import boat.library.LibraryIndex
import boat.model.QueueEntry
import boat.model.Transfer
import boat.model.TransferStatus
import boat.multifileHoster.DriveUploader
import boat.multifileHoster.HosterGateway
import boat.multifileHoster.TransferCommands
import boat.services.ConfigurationService
import boat.services.ShutdownService
import boat.services.TransferService
import boat.torrent.Torrent
import boat.torrent.TorrentHelper.humanReadableByteCountBinary
import boat.torrent.TorrentSearchEngineService
import boat.utilities.LoggerDelegate
import boat.utilities.Parallel
import boat.utilities.Parallel.await
import boat.utilities.PropertiesHelper
import boat.web.WebPages.BACK_TO_SEARCH_BUTTON
import boat.web.WebPages.CONFIRM_CLEAR_QUEUE_SCRIPT
import boat.web.WebPages.CONFIRM_DELETE_SCRIPT
import boat.web.WebPages.HTML_FOOTER
import boat.web.WebPages.HTML_HEADER
import boat.web.WebPages.describe
import boat.web.WebPages.mediaIdHtml
import boat.web.WebPages.redirectToInfo
import boat.web.WebPages.urlEncode
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.security.core.Authentication
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.util.HtmlUtils
import java.lang.management.ManagementFactory
import java.util.Date

/** The info page: the status of boat, its transfers and its queue, and the buttons of the transfers. */
@RestController
class InfoController(
    private val torrentSearchEngineService: TorrentSearchEngineService,
    private val cloudService: CloudService,
    private val hosterGateway: HosterGateway,
    private val driveUploader: DriveUploader,
    private val transferCommands: TransferCommands,
    private val queueService: QueueService,
    private val libraryIndex: LibraryIndex,
    private val transferService: TransferService,
    private val configurationService: ConfigurationService,
    private val shutdownService: ShutdownService,
) {

    companion object {
        private val logger by LoggerDelegate()

        /** The titles of older entries and of releases are not from TMDB/TVDB, so everything is escaped. */
        internal fun queueHtml(queue: List<MediaItem>): String {
            val clearButton = if (queue.isEmpty()) "" else
                """ <form method="post" action="./queueClear" class="transfer-control" onsubmit="$CONFIRM_CLEAR_QUEUE_SCRIPT">""" +
                        """<button type="submit">Clear queue</button></form>"""
            return "<br/>Queue [${queue.size}]:$clearButton" + queue.joinToString(separator = "") {
                "<br/>" + HtmlUtils.htmlEscape(describe(it, yearInBrackets = true)) + mediaIdHtml(it) +
                        """ <form method="post" action="./queueRemove" class="transfer-control">""" +
                        """<input type="hidden" name="id" value="${HtmlUtils.htmlEscape(QueueEntry.idOf(it))}">""" +
                        """<button type="submit" title="remove">🗑</button></form>"""
            }
        }

        /**
         * Restart and delete buttons of a transfer on the info page, not while it is uploading to the drive.
         */
        internal fun transferControls(transfer: Transfer): String {
            if (transfer.transferStatus == TransferStatus.UPLOADING_TO_DRIVE) return ""
            val id = HtmlUtils.htmlEscape(transfer.id)
            return """ <form method="post" action="./transferRestart" class="transfer-control">""" +
                    """<input type="hidden" name="id" value="$id"><button type="submit" title="restart">↻</button></form>""" +
                    """<form method="post" action="./transferDelete" class="transfer-control" """ +
                    """onsubmit="$CONFIRM_DELETE_SCRIPT">""" +
                    """<input type="hidden" name="id" value="$id"><button type="submit" title="delete">🗑</button></form>"""
        }
    }

    @GetMapping("/boat/info")
    fun info(@RequestParam(value = "message", required = false) message: String?, authentication: Authentication? = null): String {
        // the hosters and the drive are asked at the same time
        val torrentRefresh = Parallel.async { driveUploader.refreshTorrents() }
        val traffic = Parallel.async { hosterGateway.getRemainingTrafficInMBByHoster() }
        val targetFolderReady = Parallel.async { cloudService.isTargetFolderReady }
        val freeSpace = Parallel.async { cloudService.freeSpaceInBytes }
        torrentRefresh.await()
        val remoteTorrents: List<Torrent> = driveUploader.activeTorrents
        val runtimeBean = ManagementFactory.getRuntimeMXBean()
        val startTime = runtimeBean.startTime
        val startDate = Date(startTime)
        val transfers = transferService.getAll()
        val blockedSearchEngines = torrentSearchEngineService.blockedSearchEngines
        return HTML_HEADER + BACK_TO_SEARCH_BUTTON + (message?.takeIf { it.isNotBlank() }?.let { "<b>" + HtmlUtils.htmlEscape(it) + "</b><br/>" } ?: "") +
                ("v:" + PropertiesHelper.version + " started: " + startDate
                + "<br/>MODE: " + configurationService.getServiceMode()
                + "<br/>target folder: " + (if (targetFolderReady.await()) "✅" else "❌")
                + "<br/>search Cache: " + (if (libraryIndex.isFilled) "✅" else "❌")
                + (if (AdminController.isAdmin(authentication)) " <a href=\"./admin\">Admin</a>" else "")
                + "<br/>ActiveSearchEngines: " + torrentSearchEngineService.getActiveSearchEngines()
                + "<br/>InActiveSearchEngines: " + (torrentSearchEngineService.inActiveSearchEngines - blockedSearchEngines.toSet())
                + "<br/>BlockedSearchEngines: " + blockedSearchEngines
                + "<br/>Active MultifileHoster: " + hosterGateway.multifileHosterList
                + "<br/>Active DL MultifileHoster: " + hosterGateway.multifileHosterListForDownloads
                + "<br/>TrafficLeft: " + traffic.await().entries
                    .joinToString(", ") { (hoster, trafficInMB) -> hoster + ": " + humanReadableByteCountBinary(trafficInMB.toLong() * 1024 * 1024) }
                + "<br/>SpaceLeft: " + (freeSpace.await()?.let { humanReadableByteCountBinary(it) } ?: "unknown")
                + String.format(
            "<br/>Transfers [%d]: %s",
            transfers.size,
            transfers.joinToString(separator = ", ", prefix = "[", postfix = "]") { it.toHtml() + transferControls(it) }
        ) + String.format("<br/><!-- D [%d]: %s -->", remoteTorrents.size, remoteTorrents) + queueHtml(queueService.getQueue())) + HTML_FOOTER
    }

    @PostMapping("/boat/transferDelete")
    fun deleteTransfer(@RequestParam(value = "id") transferId: String): ResponseEntity<Void> {
        logger.info("delete transfer request received: {}", transferId)
        return redirectToInfo(transferCommands.deleteTransfer(transferId))
    }

    @PostMapping("/boat/transferRestart")
    fun restartTransfer(@RequestParam(value = "id") transferId: String): ResponseEntity<Void> {
        logger.info("restart transfer request received: {}", transferId)
        return redirectToInfo(transferCommands.restartTransfer(transferId))
    }

    /** The former name of the info page, for bookmarks and links. */
    @GetMapping("/boat/debug")
    fun debugRedirect(@RequestParam(value = "message", required = false) message: String?): ResponseEntity<Void> {
        return ResponseEntity.status(HttpStatus.MOVED_PERMANENTLY)
            .header(HttpHeaders.LOCATION, "./info" + (message?.let { "?message=" + urlEncode(it) } ?: ""))
            .build()
    }

    @GetMapping("/boat/shutdown")
    fun shutdownServer(): String = shutdownService.shutdownWhenNoUploadIsRunning("shutdown request")
}
