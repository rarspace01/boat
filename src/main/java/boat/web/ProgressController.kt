package boat.web

import boat.core.LoggerDelegate
import boat.download.TransferCommands
import boat.jobs.DownloadMonitor
import boat.jobs.ShutdownService
import boat.media.MediaItem
import boat.queue.QueueEntry
import boat.queue.QueueService
import boat.subscription.Subscription
import boat.subscription.SubscriptionService
import boat.transfer.Transfer
import boat.transfer.TransferService
import boat.transfer.TransferStatus
import boat.web.TransferHtml.transferEntry
import boat.web.WebPages.CONFIRM_CLEAR_QUEUE_SCRIPT
import boat.web.WebPages.CONFIRM_STOP_SUBSCRIPTION_SCRIPT
import boat.web.html.Section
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
import kotlinx.html.id
import kotlinx.html.onSubmit
import kotlinx.html.p
import kotlinx.html.script
import kotlinx.html.stream.createHTML
import kotlinx.html.title
import kotlinx.html.unsafe
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.security.core.Authentication
import org.springframework.util.DigestUtils
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * The progress page: the transfers of all users, by what they wait for, the queue and the subscriptions, with their
 * buttons. It only reads the database, the hosters aren't asked, so it loads quickly. The status of boat itself is on
 * the status page ([StatusController]).
 */
@RestController
class ProgressController(
    private val transferCommands: TransferCommands,
    private val queueService: QueueService,
    private val transferService: TransferService,
    private val shutdownService: ShutdownService,
    private val subscriptionService: SubscriptionService,
    private val jobs: DownloadMonitor,
) {

    companion object {
        private val logger by LoggerDelegate()

        /** How often the page reloads itself while a transfer still changes. */
        const val REFRESH_SECONDS = 30

        /** How often the section of the transfers updates itself while one still changes, the rest of the page waits. */
        const val TRANSFERS_REFRESH_SECONDS = 10

        /**
         * Replaces the section of the transfers and the queue (`#transfers`) every [TRANSFERS_REFRESH_SECONDS] with what
         * `./progress/transfers` gives. It sends the ETag of the section it shows, boat answers 304 without a body while
         * nothing changed, then the section stays as it is. The page only has the script while a transfer changes, so the
         * reload of the page every [REFRESH_SECONDS] stops it. The "debug" details of the admins that are open stay
         * open. The script is always the same, so the Content Security
         * Policy allows it by its hash ([boat.SecurityConfiguration]).
         */
        const val TRANSFERS_REFRESH_SCRIPT = "(function(){setInterval(function(){" +
            "var e=document.getElementById('transfers').dataset.etag;" +
            "fetch('./progress/transfers',{cache:'no-store',headers:{'If-None-Match':e}})" +
            ".then(function(r){if(r.status==304)return '';if(!r.ok)throw r.status;return r.text()})" +
            ".then(function(h){if(!h)return;var s=document.getElementById('transfers');" +
            "var o=[].map.call(s.querySelectorAll('details[open]'),function(d){return d.dataset.debug});s.outerHTML=h;" +
            "var n=document.getElementById('transfers');o.forEach(function(i){var d=n.querySelector('details[data-debug=\"'+i+'\"]');if(d)d.open=true})})" +
            ".catch(function(){})},${TRANSFERS_REFRESH_SECONDS * 1000})})()"

        /**
         * What changes together when a transfer goes on, in the element the [TRANSFERS_REFRESH_SCRIPT] replaces: the
         * summary, the transfers by group and the queue. All of it at once, otherwise a transfer which goes from one group
         * to the next is in none or in both until the page reloads.
         */
        internal class TransfersSection(transfers: List<Transfer>, queue: List<MediaItem>, forAdmin: Boolean) {
            private val content: String = createHTML(prettyPrint = false).div {
                summaryText(transfers, queue.size).takeIf { it.isNotEmpty() }?.let { p(classes = "muted") { +it } }
                if (transfers.isEmpty()) p(classes = "muted") { +"Nothing is downloading." }
                val byGroup = transfers.groupBy { TransferHtml.Group.of(it.transferStatus) }
                TransferHtml.Group.entries.forEach { group ->
                    val ofGroup = byGroup[group].orEmpty()
                    if (ofGroup.isEmpty()) return@forEach
                    h2 { +"${group.heading} (${ofGroup.size})" }
                    TransferHtml.inOrder(group, ofGroup).forEach { transferEntry(it, forAdmin = forAdmin) }
                }
                queue(queue)
            }.removePrefix("<div>").removeSuffix("</div>")

            /**
             * Of the content, not the time of the last change: a deleted transfer leaves no time behind and an HTTP date
             * only has seconds. Weak, so the answer can still be compressed.
             */
            val etag: String = "W/\"" + DigestUtils.md5DigestAsHex(content.toByteArray()) + "\""

            val html: String = createHTML(prettyPrint = false).div {
                id = "transfers"
                attributes["data-etag"] = etag
                unsafe { raw(content) }
            }
        }

        /** "1 uploading · 3 ready to upload · 2 downloading · 1 waiting · 4 in the queue", what boat has to do, empty if nothing. */
        fun summaryText(transfers: List<Transfer>, queueSize: Int): String {
            val byGroup = transfers.groupingBy { TransferHtml.Group.of(it.transferStatus) }.eachCount()
            return listOfNotNull(
                // apart, only one is uploaded at a time
                transfers.count { it.transferStatus == TransferStatus.UPLOADING_TO_DRIVE }.takeIf { it > 0 }?.let { "$it uploading" },
                transfers.count { it.transferStatus == TransferStatus.READY_TO_BE_DOWNLOADED }.takeIf { it > 0 }?.let { "$it ready to upload" },
                byGroup[TransferHtml.Group.TRAFFIC]?.let { "$it waiting for traffic" },
                byGroup[TransferHtml.Group.DOWNLOADING]?.let { "$it downloading" },
                byGroup[TransferHtml.Group.WAITING]?.let { "$it waiting" },
                byGroup[TransferHtml.Group.FAILED]?.let { "$it failed" },
                queueSize.takeIf { it > 0 }?.let { "$it in the queue" },
            ).joinToString(" · ")
        }

        /** The titles of older entries and of releases are not from TMDB/TVDB, kotlinx.html escapes them. */
        /** Of a longer queue (an imported backup has thousands of titles) the next ones, the page would be megabytes otherwise. */
        internal const val MAX_QUEUE_ENTRIES_SHOWN = 200

        internal fun FlowContent.queue(queue: List<MediaItem>) {
            h2 { +"Queue (${queue.size})" }
            if (queue.isEmpty()) {
                p(classes = "muted") { +"The queue is empty. Titles are queued when no hoster can take them right now, from a list search and by subscriptions." }
                return
            }
            queue.take(MAX_QUEUE_ENTRIES_SHOWN).forEach { item ->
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
            if (queue.size > MAX_QUEUE_ENTRIES_SHOWN) {
                p(classes = "muted") { +"… and ${queue.size - MAX_QUEUE_ENTRIES_SHOWN} more, shown when it is their turn." }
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
            refreshSeconds = REFRESH_SECONDS.takeIf { changing }, refreshUrl = "./progress".takeIf { changing }, isAdmin = isAdmin,
        ) {
            h1 { +"Progress" }
            unsafe { raw(TransfersSection(transfers, queue, forAdmin = isAdmin).html) }
            if (changing) script { unsafe { raw(TRANSFERS_REFRESH_SCRIPT) } }
            subscriptions(subscriptionService.getAll())
            if (changing) {
                p(classes = "meta") { +"The transfers and the queue update themselves every $TRANSFERS_REFRESH_SECONDS s, the page every $REFRESH_SECONDS s." }
            }
        }
    }

    /**
     * The section of the transfers and the queue of the progress page, for its [TRANSFERS_REFRESH_SCRIPT]. Spring answers
     * 304 without the section if the request has its ETag.
     */
    @GetMapping("/boat/progress/transfers")
    fun transfers(authentication: Authentication? = null): ResponseEntity<String> {
        val section = TransfersSection(transferService.getAll(), queueService.getQueue(), forAdmin = AdminController.isAdmin(authentication))
        return ResponseEntity.ok().eTag(section.etag).body(section.html)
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
        val message = transferCommands.restartTransfer(transferId)
        jobs.requestSync()
        return redirectToProgress(message)
    }

    /** Below `/boat/admin`, which [boat.SecurityConfiguration] keeps for the admins. */
    @PostMapping("/boat/admin/transferPriority")
    fun prioritizeTransfer(@RequestParam(value = "id") transferId: String, @RequestParam(value = "prioritized") prioritized: Boolean): ResponseEntity<Void> {
        logger.info("priority of transfer {} requested: {}", transferId, prioritized)
        return seeOther("../progress?message=" + urlEncode(transferCommands.prioritizeTransfer(transferId, prioritized)))
    }

    @GetMapping("/boat/shutdown")
    fun shutdownServer(): String = shutdownService.shutdownWhenNoUploadIsRunning("shutdown request")
}
