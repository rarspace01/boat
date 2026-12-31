package boat.web

import boat.core.Formatting.humanReadableByteCountBinary
import boat.transfer.Transfer
import boat.transfer.TransferStatus
import boat.web.WebPages.CONFIRM_DELETE_SCRIPT
import boat.web.admin.AdminPages.TIME_FORMAT
import kotlinx.html.ButtonType
import kotlinx.html.FlowContent
import kotlinx.html.FormMethod
import kotlinx.html.button
import kotlinx.html.classes
import kotlinx.html.details
import kotlinx.html.div
import kotlinx.html.form
import kotlinx.html.hiddenInput
import kotlinx.html.onSubmit
import kotlinx.html.progress
import kotlinx.html.strong
import kotlinx.html.summary
import kotlinx.html.title
import java.time.Duration

/** How the progress page shows the transfers: by what a user waits for, in words, not by the status of the hosters. */
object TransferHtml {

    /** The groups of the progress page, in their order. */
    enum class Group(val heading: String, val statuses: Set<TransferStatus>) {
        /** The upload that is running and the transfers which wait for theirs, only one is uploaded at a time. */
        UPLOADING("Uploading to the library", setOf(TransferStatus.UPLOADING_TO_DRIVE, TransferStatus.READY_TO_BE_DOWNLOADED)),
        TRAFFIC("Waiting for traffic at the hoster", setOf(TransferStatus.WAITING_FOR_TRAFFIC)),
        DOWNLOADING(
            "Downloading at the hoster", setOf(
                TransferStatus.ADDED_TO_MULTIHOSTER, TransferStatus.DOWNLOADING_TO_MULTIHOSTER, TransferStatus.UPLOADING_TO_MULTIHOSTER,
            )
        ),
        WAITING(
            "Waiting for a hoster", setOf(TransferStatus.NONE, TransferStatus.ADDED, TransferStatus.SERVER_ERROR, TransferStatus.UNKNOWN)
        ),
        FAILED("Failed or removed", setOf(TransferStatus.ERROR, TransferStatus.UPLOAD_TO_DRIVE_FAILED, TransferStatus.DELETED));

        companion object {
            fun of(status: TransferStatus): Group = entries.first { status in it.statuses }
        }
    }

    /** The statuses whose transfers still change by themselves, the progress page reloads itself while there is one. */
    val CHANGING: Set<TransferStatus> = Group.UPLOADING.statuses + Group.TRAFFIC.statuses + Group.DOWNLOADING.statuses + Group.WAITING.statuses

    /** The statuses with a progress, a speed and a time left. A transfer which waits for its upload has none. */
    private val IN_PROGRESS: Set<TransferStatus> = Group.DOWNLOADING.statuses + TransferStatus.UPLOADING_TO_DRIVE

    /**
     * The transfers of a [group] in the order they are shown: the prioritized ones first. The running upload comes before
     * the next ones, which are in the order they are uploaded in.
     */
    fun inOrder(group: Group, transfers: List<Transfer>): List<Transfer> =
        if (group != Group.UPLOADING) Transfer.prioritizedFirst(transfers)
        else transfers.sortedWith(compareBy<Transfer> { it.transferStatus != TransferStatus.UPLOADING_TO_DRIVE }.then(Transfer.UPLOAD_ORDER))

    /** Whether something is left which a priority can bring forward: not for the running upload and what failed. */
    private fun canBePrioritized(transfer: Transfer): Boolean =
        transfer.transferStatus in CHANGING && transfer.transferStatus != TransferStatus.UPLOADING_TO_DRIVE

    /** The longest message of a failed transfer which is shown, the rest is cut off. */
    private const val MAX_MESSAGE_LENGTH = 300

    /**
     * What the transfer waits for or does, in words. It doesn't name the hoster: which one has the transfer doesn't
     * matter to the user, and before it is sent the hoster can still change. [hosterOf] tells it, for the admins.
     */
    fun statusText(transfer: Transfer): String = when (transfer.transferStatus) {
        TransferStatus.NONE, TransferStatus.ADDED -> "Waiting for the hoster"
        TransferStatus.ADDED_TO_MULTIHOSTER -> "Added at the hoster"
        TransferStatus.DOWNLOADING_TO_MULTIHOSTER -> "Downloading at the hoster"
        TransferStatus.UPLOADING_TO_MULTIHOSTER -> "Finishing at the hoster"
        TransferStatus.READY_TO_BE_DOWNLOADED -> "Ready at the hoster, waits for the upload to the library"
        TransferStatus.WAITING_FOR_TRAFFIC -> "Ready at the hoster, waits until it has enough traffic again"
        TransferStatus.UPLOADING_TO_DRIVE -> "Uploading to the library"
        TransferStatus.UPLOAD_TO_DRIVE_FAILED -> "The upload to the library failed, the files are kept at the hoster"
        TransferStatus.ERROR -> "Failed"
        TransferStatus.SERVER_ERROR -> "The hoster didn't take it, it is tried again"
        TransferStatus.DELETED -> "Removed at the hoster"
        TransferStatus.UNKNOWN -> "The hoster doesn't tell its status"
    }

    /** The name of the hoster which has the transfer or is meant to get it, null if it has none. */
    fun hosterOf(transfer: Transfer): String? = transfer.source.takeIf { it.any(Char::isLetter) }

    /** "about 12 min", "about 2 h 05 min", "about 3 days", null if it is unknown. */
    fun timeLeftText(eta: Duration): String? {
        if (eta.isZero || eta.isNegative) return null
        val minutes = eta.toMinutes()
        return when {
            minutes < 1 -> "less than a minute"
            minutes < 60 -> "about $minutes min"
            eta.toDays() < 2 -> "about ${eta.toHours()} h %02d min".format(minutes % 60)
            else -> "about ${eta.toDays()} days"
        }
    }

    /** "45% · 1.12 GiB · about 12 min · 3.20 MiB/s", what is known of it. */
    fun detailsText(transfer: Transfer): String = with(transfer) {
        val showsProgress = transferStatus in IN_PROGRESS && progressInPercentage > 0
        listOfNotNull(
            "%.0f%%".format(progressInPercentage * 100).takeIf { showsProgress },
            sizeInBytes.takeIf { it > 0 }?.let { humanReadableByteCountBinary(it) },
            timeLeftText(eta).takeIf { transferStatus in IN_PROGRESS },
            speedBytesPerSecond.takeIf { it > 0 && transferStatus in IN_PROGRESS }?.let { humanReadableByteCountBinary(it) + "/s" },
        ).joinToString(" · ")
    }

    /**
     * "id t-1 · hoster Torbox · remote r-1 · media tmdb-1 (Movie) · updated 2026-01-02 03:04 UTC · message: …", what is
     * known of it. The message only if [transferEntry] doesn't show it anyway, for a failed transfer.
     */
    fun adminDetailsText(transfer: Transfer): String = with(transfer) {
        val message = feedbackMessage?.takeIf { it.isNotBlank() && !showsMessage(transfer) }
            ?.let { if (it.length > MAX_MESSAGE_LENGTH) it.take(MAX_MESSAGE_LENGTH) + "…" else it }
        listOfNotNull(
            "id $id",
            hosterOf(transfer)?.let { "hoster $it" },
            remoteId?.takeIf { it.isNotBlank() }?.let { "remote $it" },
            remoteMediaId?.takeIf { it.isNotBlank() }?.let { "media $it" + (mediaType?.let { type -> " ($type)" } ?: "") },
            "updated ${TIME_FORMAT.format(updated)}",
            message?.let { "message: $it" },
        ).joinToString(" · ")
    }

    /** Why it failed is shown to everyone. */
    private fun showsMessage(transfer: Transfer): Boolean =
        Group.of(transfer.transferStatus) == Group.FAILED || transfer.transferStatus == TransferStatus.SERVER_ERROR

    /**
     * A transfer of the progress page: its title, the release, what it does in words with a progress bar, why it failed,
     * and the buttons to restart and delete it (not while it uploads). For admins ([forAdmin]) also which hoster it is,
     * and, collapsed under "debug", its ids, the last message of the hoster and when it was updated ([adminDetailsText]),
     * and the button to prioritize it. Names come from search engines and hosters, kotlinx.html escapes them.
     */
    fun FlowContent.transferEntry(transfer: Transfer, forAdmin: Boolean = false) = with(transfer) {
        div(classes = "item") {
            div(classes = "main") {
                strong { +(mediaTitle?.takeIf { it.isNotBlank() } ?: hosterName) }
                if (!mediaTitle.isNullOrBlank()) div(classes = "meta") { +hosterName }
                val group = Group.of(transferStatus)
                div {
                    if (group == Group.FAILED) classes = setOf("warn")
                    +statusText(transfer)
                    // for the admins, which hoster it is
                    hosterOf(transfer)?.takeIf { forAdmin }?.let { +" ($it)" }
                    if (prioritized) +" · prioritized"
                    detailsText(transfer).takeIf { it.isNotEmpty() }?.let { span -> +" · $span" }
                }
                if (transferStatus in IN_PROGRESS && progressInPercentage > 0) {
                    progress {
                        max = "100"; value = "%.1f".format(java.util.Locale.ROOT, progressInPercentage * 100)
                        +"%.0f%%".format(progressInPercentage * 100)
                    }
                }
                val message = feedbackMessage?.takeIf { it.isNotBlank() }
                if (message != null && showsMessage(transfer)) {
                    div(classes = "meta") { +(if (message.length > MAX_MESSAGE_LENGTH) message.take(MAX_MESSAGE_LENGTH) + "…" else message) }
                }
                if (forAdmin) {
                    // collapsed, the downloads keep it open when they update themselves
                    details(classes = "meta") {
                        attributes["data-debug"] = id
                        summary { +"debug" }
                        +adminDetailsText(transfer)
                        if (canBePrioritized(transfer)) priorityButton(transfer)
                    }
                }
            }
            transferControls(transfer)
        }
    }

    /** Puts the transfer before the others, or back among them. Below `/boat/admin`, so only admins can use it. */
    private fun FlowContent.priorityButton(transfer: Transfer) {
        form(action = "./admin/transferPriority", method = FormMethod.post) {
            hiddenInput(name = "id") { value = transfer.id }
            hiddenInput(name = "prioritized") { value = (!transfer.prioritized).toString() }
            button(type = ButtonType.submit) { +(if (transfer.prioritized) "Remove the priority" else "Prioritize") }
        }
    }

    /** Restart and delete buttons of a transfer, not while it is uploading to the drive. */
    fun FlowContent.transferControls(transfer: Transfer) {
        if (transfer.transferStatus == TransferStatus.UPLOADING_TO_DRIVE) return
        div(classes = "actions") {
            form(action = "./transferRestart", method = FormMethod.post) {
                hiddenInput(name = "id") { value = transfer.id }
                button(type = ButtonType.submit, classes = "icon") { title = "restart"; attributes["aria-label"] = "restart"; +"↻" }
            }
            form(action = "./transferDelete", method = FormMethod.post) {
                onSubmit = CONFIRM_DELETE_SCRIPT
                hiddenInput(name = "id") { value = transfer.id }
                button(type = ButtonType.submit, classes = "icon") { title = "delete"; attributes["aria-label"] = "delete"; +"🗑" }
            }
        }
    }
}
