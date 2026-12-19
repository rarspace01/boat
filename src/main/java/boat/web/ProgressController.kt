package boat.web

import boat.core.LoggerDelegate
import boat.download.TransferCommands
import boat.jobs.ShutdownService
import boat.media.MediaItem
import boat.queue.QueueEntry
import boat.queue.QueueService
import boat.subscription.Subscription
import boat.subscription.SubscriptionService
import boat.transfer.Transfer
import boat.transfer.TransferService
import boat.web.TransferHtml.transferEntry
import boat.web.WebPages.CONFIRM_CLEAR_QUEUE_SCRIPT
import boat.web.WebPages.CONFIRM_STOP_SUBSCRIPTION_SCRIPT
import boat.web.WebPages.Section
import boat.web.WebPages.describe
import boat.web.WebPages.mediaId
import boat.web.WebPages.redirectToProgress
import boat.web.WebPages.seeOther
import boat.web.WebPages.urlEncode
import boat.web.WebPages.webPage
import boat.web.admin.AdminController
import kotlinx.html.ButtonType
import kotlinx.html.FlowContent
import kotlinx.html.FormMethod
import kotlinx.html.a
import kotlinx.html.button
import kotlinx.html.div
import kotlinx.html.form
import kotlinx.html.h1
import kotlinx.html.h2
import kotlinx.html.hiddenInput
import kotlinx.html.onSubmit
import kotlinx.html.p
import kotlinx.html.title
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.security.core.Authentication
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * The progress page: the transfers of all users, by what they wait for, the queue and the subscriptions, with their
 * buttons. It only reads the database, the hosters aren't asked, so it loads quickly. The status of boat itself is on
 * the admin pages (`/boat/admin/status`).
 */
@RestController
class ProgressController(
    private val transferCommands: TransferCommands,
    private val queueService: QueueService,
    private val transferService: TransferService,
    private val shutdownService: ShutdownService,
    private val subscriptionService: SubscriptionService,
) {

    companion object {
        private val logger by LoggerDelegate()

        /** How often the page reloads itself while a transfer still changes. */
        const val REFRESH_SECONDS = 30

        /** "2 downloading · 1 waiting · 4 in the queue", what boat has to do, empty if nothing. */
        fun summaryText(transfers: List<Transfer>, queueSize: Int): String {
            val byGroup = transfers.groupingBy { TransferHtml.Group.of(it.transferStatus) }.eachCount()
            return listOfNotNull(
                byGroup[TransferHtml.Group.ACTIVE]?.let { "$it downloading" },
                byGroup[TransferHtml.Group.WAITING]?.let { "$it waiting" },
                byGroup[TransferHtml.Group.FAILED]?.let { "$it failed" },
                queueSize.takeIf { it > 0 }?.let { "$it in the queue" },
            ).joinToString(" · ")
        }

        /** The titles of older entries and of releases are not from TMDB/TVDB, kotlinx.html escapes them. */
        internal fun FlowContent.queue(queue: List<MediaItem>) {
            h2 { +"Queue (${queue.size})" }
            if (queue.isEmpty()) {
                p(classes = "muted") { +"The queue is empty. Titles are queued when no hoster can take them right now, from a list search and by subscriptions." }
                return
            }
            queue.forEach { item ->
                div(classes = "item") {
                    div(classes = "main") {
                        +describe(item, yearInBrackets = true)
                        mediaId(item)
                    }
                    div(classes = "actions") {
                        form(action = "./queueRemove", method = FormMethod.post) {
                            hiddenInput(name = "id") { value = QueueEntry.idOf(item) }
                            button(type = ButtonType.submit, classes = "icon") { title = "remove"; attributes["aria-label"] = "remove from the queue"; +"🗑" }
                        }
                    }
                }
            }
            form(action = "./queueClear", method = FormMethod.post) {
                onSubmit = CONFIRM_CLEAR_QUEUE_SCRIPT
                button(type = ButtonType.submit) { +"Clear queue" }
            }
        }

        private val CHECK_TIME: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(ZoneId.systemDefault())

        /** The subscribed seasons with what their last check found, each with a button to stop it. */
        internal fun FlowContent.subscriptions(subscriptions: List<Subscription>) {
            h2 { +"Subscriptions (${subscriptions.size})" }
            if (subscriptions.isEmpty()) {
                p(classes = "muted") { +"No subscriptions. The page of a season of a series offers to subscribe to it." }
                return
            }
            subscriptions.forEach { subscription ->
                div(classes = "item") {
                    div(classes = "main") {
                        val item = subscription.toMediaItem()
                        +describe(item, yearInBrackets = true)
                        mediaId(item)
                        div(classes = "meta") {
                            val episodes = subscription.episodes
                            val aired = subscription.aired
                            val inLibrary = subscription.inLibrary
                            val progress = if (episodes != null && aired != null && inLibrary != null) {
                                SubscriptionController.progressText(episodes, aired, inLibrary) + " · "
                            } else ""
                            +(progress + (subscription.lastCheckedAt?.let { "checked " + CHECK_TIME.format(it) } ?: "not checked yet"))
                        }
                    }
                    div(classes = "actions") {
                        form(action = "./subscriptionRemove", method = FormMethod.post) {
                            onSubmit = CONFIRM_STOP_SUBSCRIPTION_SCRIPT
                            hiddenInput(name = "id") { value = subscription.id }
                            button(type = ButtonType.submit, classes = "icon") { title = "stop the subscription"; attributes["aria-label"] = "stop the subscription"; +"🗑" }
                        }
                    }
                }
            }
        }
    }

    @GetMapping("/boat/progress")
    fun progress(@RequestParam(value = "message", required = false) message: String?, authentication: Authentication? = null): String {
        val transfers = transferService.getAll()
        val queue = queueService.getQueue()
        // reloads itself while something changes, without the message of the last action
        val changing = transfers.any { it.transferStatus in TransferHtml.CHANGING }
        val isAdmin = AdminController.isAdmin(authentication)
        return webPage(
            "Progress", Section.PROGRESS, message,
            refreshSeconds = REFRESH_SECONDS.takeIf { changing }, refreshUrl = "./progress".takeIf { changing },
        ) {
            h1 { +"Progress" }
            summaryText(transfers, queue.size).takeIf { it.isNotEmpty() }?.let { p(classes = "muted") { +it } }
            if (transfers.isEmpty()) p(classes = "muted") { +"Nothing is downloading." }
            val byGroup = transfers.groupBy { TransferHtml.Group.of(it.transferStatus) }
            TransferHtml.Group.entries.forEach { group ->
                val ofGroup = byGroup[group].orEmpty()
                if (ofGroup.isEmpty()) return@forEach
                h2 { +"${group.heading} (${ofGroup.size})" }
                ofGroup.forEach { transferEntry(it, showHoster = isAdmin) }
            }
            queue(queue)
            subscriptions(subscriptionService.getAll())
            if (changing) p(classes = "meta") { +"This page updates itself every $REFRESH_SECONDS s." }
            if (isAdmin) {
                p { a(href = "./admin") { +"Admin" }; +" · "; a(href = "./admin/status") { +"System status" } }
            }
        }
    }

    /** The former page of the status and the transfers, for bookmarks and links. Its status is on the admin pages now. */
    @GetMapping("/boat/info")
    fun infoRedirect(@RequestParam(value = "message", required = false) message: String?): ResponseEntity<Void> =
        seeOther("./progress" + (message?.let { "?message=" + urlEncode(it) } ?: ""))

    /** The name of the info page before it, for bookmarks and links. */
    @GetMapping("/boat/debug")
    fun debugRedirect(@RequestParam(value = "message", required = false) message: String?): ResponseEntity<Void> {
        return ResponseEntity.status(HttpStatus.MOVED_PERMANENTLY)
            .header(HttpHeaders.LOCATION, "./progress" + (message?.let { "?message=" + urlEncode(it) } ?: ""))
            .build()
    }

    @PostMapping("/boat/transferDelete")
    fun deleteTransfer(@RequestParam(value = "id") transferId: String): ResponseEntity<Void> {
        logger.info("delete transfer request received: {}", transferId)
        return redirectToProgress(transferCommands.deleteTransfer(transferId))
    }

    @PostMapping("/boat/transferRestart")
    fun restartTransfer(@RequestParam(value = "id") transferId: String): ResponseEntity<Void> {
        logger.info("restart transfer request received: {}", transferId)
        return redirectToProgress(transferCommands.restartTransfer(transferId))
    }

    @GetMapping("/boat/shutdown")
    fun shutdownServer(): String = shutdownService.shutdownWhenNoUploadIsRunning("shutdown request")
}
