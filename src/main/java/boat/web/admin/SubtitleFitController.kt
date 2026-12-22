package boat.web.admin

import boat.subtitles.SubtitleDownloadService.Companion.percent
import boat.subtitles.SubtitleFitRecord
import boat.subtitles.SubtitleFitService
import boat.subtitles.SubtitleFitService.Verdict
import boat.web.admin.AdminPages.adminPage
import boat.web.admin.AdminPages.folderLink
import boat.web.admin.AdminPages.normalizeLibraryPath
import boat.web.admin.AdminPages.parentPath
import boat.web.admin.AdminPages.seeOther
import boat.web.admin.AdminPages.urlEncode
import kotlinx.html.ButtonType
import kotlinx.html.FlowContent
import kotlinx.html.FormMethod
import kotlinx.html.a
import kotlinx.html.b
import kotlinx.html.button
import kotlinx.html.form
import kotlinx.html.h3
import kotlinx.html.h4
import kotlinx.html.meta
import kotlinx.html.p
import kotlinx.html.style
import kotlinx.html.table
import kotlinx.html.td
import kotlinx.html.textInput
import kotlinx.html.th
import kotlinx.html.tr
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import java.util.Locale

/** How well the srt files of the library fit their videos ([SubtitleFitService]), nothing is changed. */
@RestController
@RequestMapping("/boat/admin")
class SubtitleFitController(private val fits: SubtitleFitService) {

    companion object {
        /** How many subtitles of each verdict are listed. */
        internal const val ROWS = 200

        private fun page(folder: String, message: String? = null) =
            "./subtitleFit?folder=" + urlEncode(folder) + (message?.let { "&message=" + urlEncode(it) } ?: "")

        private fun heading(verdict: Verdict) = when (verdict) {
            Verdict.POOR -> "Poor fit"
            Verdict.SHIFTED -> "Wrong timing"
            Verdict.GOOD -> "Good"
            Verdict.FAILED -> "Not checked"
        }

        private fun explanation(verdict: Verdict) = when (verdict) {
            Verdict.POOR -> "Doesn't lie on the speech however it is moved (up to a minute): maybe of another cut or video. Videos with little speech or much music end up here too, have a look first."
            Verdict.SHIFTED -> "The right subtitle, it fits once it is moved or stretched as told."
            Verdict.GOOD -> "Lies on the speech as it is."
            Verdict.FAILED -> "Something went wrong, checking the folder again tries them again."
        }

        /** "3.2 s later, stretched by 1.043": what has to be done to the subtitle. */
        internal fun change(record: SubtitleFitRecord): String {
            val offset = record.offsetSeconds ?: 0.0
            val moved = String.format(Locale.ROOT, "%.1f s %s", kotlin.math.abs(offset), if (offset < 0) "earlier" else "later")
            val scale = record.scale ?: 1.0
            return if (kotlin.math.abs(scale - 1) > SubtitleFitService.MAX_STRETCH) moved + String.format(Locale.ROOT, ", stretched by %.3f", scale) else moved
        }
    }

    @GetMapping("/subtitleFit")
    fun subtitleFitPage(
        @RequestParam(value = "folder", required = false) folder: String? = null,
        @RequestParam(value = "message", required = false) message: String? = null,
    ): String = adminPage(title = "Subtitle fit", message = message) {
        val chosen = normalizeLibraryPath(folder).orEmpty()
        h3 { +"How well the subtitles fit" }
        if (fits.isRunning) meta { httpEquiv = "refresh"; content = "30" }
        p {
            +("Compares the lines of the srt files with the speech of their videos (ffsubsync). Only the timing, not the text. Nothing is changed. " +
                    "Each check reads the whole video, a minute or more on a mount, so start with a show or a letter. " +
                    "Subtitles checked before are only checked again if they or their video changed.")
        }
        val problem = fits.notConfiguredReason
        problem?.let { p { b { +"$it, so nothing can be checked." } } }
        form(action = "./checkSubtitleFit", method = FormMethod.post) {
            textInput(name = "folder") { value = chosen; placeholder = "Series-Shows/A/A Show"; size = "60"; required = true }
            +" "
            button(type = ButtonType.submit) { disabled = problem != null; +"Check this folder" }
        }
        status()
        val checked = fits.checked(chosen)
        if (chosen.isNotEmpty()) p { +"Only $chosen is shown. "; a(href = "./subtitleFit") { +"Show all" } }
        if (checked.isEmpty()) return@adminPage run { p { +"No subtitle checked yet." } }
        val byVerdict = checked.groupBy { fits.verdict(it) }
        Verdict.entries.forEach { verdict -> byVerdict[verdict]?.let { results(verdict, it) } }
    }

    private fun FlowContent.status() {
        p {
            fits.listing?.let { +"Listing $it. " }
            fits.current?.let { +"Checking $it. " }
            +"${fits.queued} waiting. "
            fits.message?.let { +"$it. " }
            if (fits.isRunning) +"This page reloads itself."
        }
        if (fits.queued > 0) form(action = "./stopSubtitleFit", method = FormMethod.post) {
            button(type = ButtonType.submit) { +"Stop" }
            +" Forgets what waits, the results are kept."
        }
    }

    private fun FlowContent.results(verdict: Verdict, records: List<SubtitleFitRecord>) {
        h4 { +"${heading(verdict)} [${records.size}]" }
        p {
            +explanation(verdict)
            if (verdict == Verdict.POOR) +" Poor is below ${percent(fits.minimumFit)} % (SUBTITLE_SYNC_MIN_FIT_PERCENT)."
            if (records.size > ROWS) +" The first $ROWS are shown."
        }
        table {
            tr { th { +"Subtitle" }; th { +"Fit" }; th { +(if (verdict == Verdict.FAILED) "Why" else "Best when moved") }; th { } }
            records.take(ROWS).forEach { record ->
                tr {
                    td { +record.id }
                    td { style = "text-align:right"; record.fit?.let { +"${percent(it)} %" } }
                    td { +(record.problem ?: change(record)) }
                    td { folderLink(parentPath(record.id)) }
                }
            }
        }
    }

    /** Queues the subtitles in and below [folder]. */
    @PostMapping("/checkSubtitleFit")
    fun checkSubtitleFit(@RequestParam("folder") folder: String): ResponseEntity<Void> {
        val chosen = normalizeLibraryPath(folder)?.takeIf { it.isNotEmpty() } ?: return seeOther(page("", "invalid folder"))
        return seeOther(page(chosen, if (fits.check(chosen)) null else "$chosen can't be checked: is it a folder, or is another one being listed?"))
    }

    @PostMapping("/stopSubtitleFit")
    fun stopSubtitleFit(): ResponseEntity<Void> {
        fits.stop()
        return seeOther("./subtitleFit")
    }
}
