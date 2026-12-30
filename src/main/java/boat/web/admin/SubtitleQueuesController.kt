package boat.web.admin

import boat.core.LoggerDelegate
import boat.subtitles.SubtitleDownloadService
import boat.subtitles.TranscriptionRecord
import boat.subtitles.TranscriptionService
import boat.subtitles.TranscriptionState
import boat.web.admin.AdminPages.TIME_FORMAT
import boat.web.admin.AdminPages.adminPage
import boat.web.admin.AdminPages.seeOther
import boat.web.admin.AdminPages.urlEncode
import boat.web.admin.TranscriptionSummary.transcriptionSummary
import kotlinx.html.ButtonType
import kotlinx.html.FlowContent
import kotlinx.html.FormMethod
import kotlinx.html.a
import kotlinx.html.b
import kotlinx.html.button
import kotlinx.html.form
import kotlinx.html.h3
import kotlinx.html.h4
import kotlinx.html.hiddenInput
import kotlinx.html.meta
import kotlinx.html.p
import kotlinx.html.style
import kotlinx.html.table
import kotlinx.html.td
import kotlinx.html.th
import kotlinx.html.tr
import org.springframework.http.ResponseEntity
import org.springframework.security.core.Authentication
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import java.time.Instant

/**
 * The subtitle download queue and the transcription queue on a page of their own: both are kept in MongoDB and go on
 * after a restart, but the missing subtitles page only shows them once the videos were read again. The buttons are
 * those of [SubtitleCheckController], which comes back here ([SubtitleCheckController.FROM_QUEUES]).
 */
@RestController
@RequestMapping("/boat/admin")
class SubtitleQueuesController(
    private val downloads: SubtitleDownloadService,
    private val transcriptions: TranscriptionService,
) {

    companion object {
        private val logger by LoggerDelegate()

        /** How many entries each list shows. */
        internal const val ROWS = 20

        private fun time(millis: Long?) = millis?.let { TIME_FORMAT.format(Instant.ofEpochMilli(it)) }.orEmpty()

        private fun percent(fit: Double) = "${Math.round(fit * 100)} %"
    }

    @GetMapping("/subtitleQueues")
    fun subtitleQueuesPage(@RequestParam(value = "message", required = false) message: String? = null): String = adminPage(title = "Subtitle queues", message = message) {
        h3 { +"Subtitle queues" }
        if (downloads.isRunning || transcriptions.working().isNotEmpty()) meta { httpEquiv = "refresh"; content = "30" }
        p {
            +"What is downloaded and transcribed, also after a restart. The videos are queued on "
            a(href = "./subtitles") { +"Missing subtitles" }
            +"."
            if (downloads.isRunning || transcriptions.working().isNotEmpty()) +" This page reloads itself while something runs."
        }
        downloadQueue()
        transcriptionQueue()
    }

    /** Queues the videos whose subtitles didn't fit after syncing, those rejected before that was done right away. */
    @PostMapping("/transcribeRejected")
    fun transcribeRejected(authentication: Authentication? = null): ResponseEntity<Void> {
        val untried = transcriptions.untried(downloads.rejectedLanguages())
        val added = transcriptions.enqueueRejected(untried)
        logger.info("{} videos whose subtitles didn't fit queued for transcription (admin {})", added, authentication?.name)
        val left = untried.size - added
        val message = "$added video(s) queued for transcription" + if (left > 0) ", $left not: they have a subtitle by now or are gone" else ""
        return seeOther("./subtitleQueues?message=" + urlEncode(message))
    }

    /** Queues the videos again which were skipped although the client wasn't sure of their language. */
    @PostMapping("/transcribeUnsure")
    fun transcribeUnsure(authentication: Authentication? = null): ResponseEntity<Void> {
        val unsure = transcriptions.unsure()
        val added = transcriptions.enqueueUnsure(unsure)
        logger.info("{} videos skipped with an unsure language queued for transcription (admin {})", added, authentication?.name)
        val left = unsure.size - added
        val message = "$added video(s) queued for transcription" + if (left > 0) ", $left not: they have a subtitle by now or are gone" else ""
        return seeOther("./subtitleQueues?message=" + urlEncode(message))
    }

    private fun FlowContent.action(action: String, text: String) {
        form(action = "./$action", method = FormMethod.post) {
            style = "display:inline"
            hiddenInput(name = "from") { value = SubtitleCheckController.FROM_QUEUES }
            button(type = ButtonType.submit) { +text }
        }
        +" "
    }

    private fun FlowContent.downloadQueue() {
        h4 { +"Download" }
        p {
            +"${downloads.queued} queued, ${downloads.downloadedCount} downloaded"
            if (downloads.rejectedCount > 0) +", ${downloads.rejectedCount} didn't fit after syncing"
            if (downloads.downloadedSinceStart > 0) +" (${downloads.downloadedSinceStart} since boat started)"
            downloads.remainingToday?.let { +", $it left today" }
            +". "
            val resumeAt = downloads.resumeAt
            when {
                downloads.isRunning -> +"Downloading. "
                downloads.isPaused && downloads.queued > 0 -> b { +"Stopped. " }
                resumeAt != null && downloads.queued > 0 -> +"Goes on at ${TIME_FORMAT.format(resumeAt)}. "
            }
            downloads.problem?.let { b { +"$it " } }
        }
        if (downloads.isRunning) action("pauseSubtitleDownload", "Stop")
        else if (downloads.queued > 0) {
            action("resumeSubtitleDownload", "Continue")
            action("clearSubtitleDownloads", "Clear the queue")
        }
        val next = downloads.firstQueued(ROWS)
        if (next.isNotEmpty()) {
            p { +"Next:" }
            table {
                tr { th { +"Video" }; th { +"Language" }; th { +"From" } }
                next.forEach { item ->
                    tr {
                        td { +item.relativePath }
                        td { +item.language }
                        td { +((item.provider ?: "opensubtitles") + if (item.sync) ", synced" else "") }
                    }
                }
            }
        }
        val last = downloads.lastDownloaded(ROWS)
        if (last.isNotEmpty()) {
            p { +"Last downloaded:" }
            table {
                tr { th { +"Video" }; th { +"Subtitle" }; th { +"When" } }
                last.forEach { (path, done) ->
                    tr {
                        td { +path }
                        td {
                            +(done.rejected?.let { "not kept: $it" } ?: done.fileName)
                            done.fit?.let { +" (fit ${percent(it)})" }
                        }
                        td { +time(done.at) }
                    }
                }
            }
        }
    }

    private fun FlowContent.transcriptionQueue() {
        h4 { +"Transcription (faster-whisper)" }
        transcriptions.notConfiguredReason?.let { p { b { +"$it, so no video can be transcribed." } } }
        val failed = transcriptions.count(TranscriptionState.FAILED)
        transcriptionSummary(transcriptions)
        if (failed > 0) action("retryTranscriptions", "Try the failed again")
        if (transcriptions.count(TranscriptionState.QUEUED) + failed > 0) action("clearTranscriptions", "Clear the queue")
        val untried = transcriptions.untried(downloads.rejectedLanguages()).size
        if (untried > 0) action("transcribeRejected", "Transcribe the $untried videos whose downloaded subtitle didn't fit")
        val unsure = transcriptions.unsure().size
        if (unsure > 0) action("transcribeUnsure", "Listen again to the $unsure videos skipped with an unsure language")
        records("Next:", transcriptions.firstQueued(ROWS), "Languages") { record ->
            record.languages.joinToString(", ").ifEmpty { "as set" } + (record.error?.let { ", again after: $it" } ?: "")
        }
        records("Last transcribed:", transcriptions.lastFinished(TranscriptionState.DONE, ROWS), "Subtitle") { record ->
            "${record.fileName} (${time(record.finishedAt)})"
        }
        records("Last failed:", transcriptions.lastFinished(TranscriptionState.FAILED, ROWS), "Why") { record ->
            "${record.error} (${time(record.finishedAt)})"
        }
        records("Last skipped:", transcriptions.lastFinished(TranscriptionState.SKIPPED, ROWS), "Why") { record ->
            "${record.error} (${time(record.finishedAt)})"
        }
    }

    private fun FlowContent.records(heading: String, records: List<TranscriptionRecord>, column: String, text: (TranscriptionRecord) -> String) {
        if (records.isEmpty()) return
        p { +heading }
        table {
            tr { th { +"Video" }; th { +column } }
            records.forEach { record -> tr { td { +record.relativePath }; td { +text(record) } } }
        }
    }
}
