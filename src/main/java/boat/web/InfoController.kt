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
import boat.multifileHoster.HosterTransfer
import boat.torrent.Formatting.humanReadableByteCountBinary
import boat.torrent.TorrentSearchEngineService
import boat.utilities.LoggerDelegate
import boat.utilities.Parallel
import boat.utilities.Parallel.await
import boat.utilities.PropertiesHelper
import boat.web.WebPages.CONFIRM_CLEAR_QUEUE_SCRIPT
import boat.web.WebPages.CONFIRM_DELETE_SCRIPT
import boat.web.WebPages.backToSearchButton
import boat.web.WebPages.describe
import boat.web.WebPages.mediaId
import boat.web.WebPages.webPage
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
import boat.html.sourceComment
import kotlinx.html.ButtonType
import kotlinx.html.FlowContent
import kotlinx.html.FormMethod
import kotlinx.html.a
import kotlinx.html.b
import kotlinx.html.br
import kotlinx.html.button
import kotlinx.html.form
import kotlinx.html.hiddenInput
import kotlinx.html.onSubmit
import kotlinx.html.title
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

        /** The titles of older entries and of releases are not from TMDB/TVDB, kotlinx.html escapes them. */
        internal fun FlowContent.queue(queue: List<MediaItem>) {
            br()
            +"Queue [${queue.size}]:"
            if (queue.isNotEmpty()) {
                +" "
                form(action = "./queueClear", method = FormMethod.post, classes = "transfer-control") {
                    onSubmit = CONFIRM_CLEAR_QUEUE_SCRIPT
                    button(type = ButtonType.submit) { +"Clear queue" }
                }
            }
            queue.forEach { item ->
                br()
                +describe(item, yearInBrackets = true)
                mediaId(item)
                +" "
                form(action = "./queueRemove", method = FormMethod.post, classes = "transfer-control") {
                    hiddenInput(name = "id") { value = QueueEntry.idOf(item) }
                    button(type = ButtonType.submit) { title = "remove"; +"🗑" }
                }
            }
        }

        /**
         * Restart and delete buttons of a transfer on the info page, not while it is uploading to the drive.
         */
        internal fun FlowContent.transferControls(transfer: Transfer) {
            if (transfer.transferStatus == TransferStatus.UPLOADING_TO_DRIVE) return
            +" "
            form(action = "./transferRestart", method = FormMethod.post, classes = "transfer-control") {
                hiddenInput(name = "id") { value = transfer.id }
                button(type = ButtonType.submit) { title = "restart"; +"↻" }
            }
            form(action = "./transferDelete", method = FormMethod.post, classes = "transfer-control") {
                onSubmit = CONFIRM_DELETE_SCRIPT
                hiddenInput(name = "id") { value = transfer.id }
                button(type = ButtonType.submit) { title = "delete"; +"🗑" }
            }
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
        val remoteTorrents: List<HosterTransfer> = driveUploader.activeTorrents
        val startDate = Date(ManagementFactory.getRuntimeMXBean().startTime)
        val transfers = transferService.getAll()
        val blockedSearchEngines = torrentSearchEngineService.blockedSearchEngines
        return webPage {
            backToSearchButton()
            message?.takeIf { it.isNotBlank() }?.let { b { +it }; br() }
            +"v:${PropertiesHelper.version} started: $startDate"
            br(); +"MODE: ${configurationService.getServiceMode()}"
            br(); +"target folder: ${if (targetFolderReady.await()) "✅" else "❌"}"
            br(); +"search Cache: ${if (libraryIndex.isFilled) "✅" else "❌"}"
            if (AdminController.isAdmin(authentication)) { +" "; a(href = "./admin") { +"Admin" } }
            br(); +"ActiveSearchEngines: ${torrentSearchEngineService.getActiveSearchEngines()}"
            br(); +"InActiveSearchEngines: ${torrentSearchEngineService.inActiveSearchEngines - blockedSearchEngines.toSet()}"
            br(); +"BlockedSearchEngines: $blockedSearchEngines"
            br(); +"Active MultifileHoster: ${hosterGateway.multifileHosterList}"
            br(); +"Active DL MultifileHoster: ${hosterGateway.multifileHosterListForDownloads}"
            br(); +("TrafficLeft: " + traffic.await().entries
                .joinToString(", ") { (hoster, trafficInMB) -> hoster + ": " + humanReadableByteCountBinary(trafficInMB.toLong() * 1024 * 1024) })
            br(); +"SpaceLeft: ${freeSpace.await()?.let { humanReadableByteCountBinary(it) } ?: "unknown"}"
            br(); +"Transfers [${transfers.size}]: ["
            transfers.forEachIndexed { index, transfer ->
                if (index > 0) +", "
                transferEntry(transfer)
                transferControls(transfer)
            }
            +"]"
            br()
            sourceComment(" D [${remoteTorrents.size}]: $remoteTorrents ")
            queue(queueService.getQueue())
        }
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
