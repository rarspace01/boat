package boat.web.admin

import boat.core.BoatSettings
import boat.core.LoggerDelegate
import boat.reencode.AnalysedFile
import boat.reencode.MissingSubtitles
import boat.reencode.ReencodeAnalysisService
import boat.web.admin.AdminPages.TIME_FORMAT
import boat.web.admin.AdminPages.adminPage
import boat.web.admin.AdminPages.folderLink
import boat.web.admin.AdminPages.localLibrary
import boat.web.admin.AdminPages.seeOther
import boat.web.admin.AdminPages.urlEncode
import kotlinx.html.ButtonType
import kotlinx.html.FlowContent
import kotlinx.html.FormMethod
import kotlinx.html.b
import kotlinx.html.br
import kotlinx.html.button
import kotlinx.html.checkBoxInput
import kotlinx.html.details
import kotlinx.html.form
import kotlinx.html.h3
import kotlinx.html.h4
import kotlinx.html.hiddenInput
import kotlinx.html.label
import kotlinx.html.meta
import kotlinx.html.option
import kotlinx.html.p
import kotlinx.html.select
import kotlinx.html.summary
import org.springframework.http.ResponseEntity
import org.springframework.security.core.Authentication
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController

/**
 * The videos of a local library without subtitles ([MissingSubtitles]), in any language or in the one chosen. It shows
 * what the re-encode analysis ([ReencodeAnalysisService]) read with ffprobe, one run of it serves both pages, and starts
 * it. Nothing in the library changes.
 */
@RestController
@RequestMapping("/boat/admin")
class SubtitleCheckController(
    private val analysis: ReencodeAnalysisService,
    private val settings: BoatSettings,
) {
    companion object {
        private val logger by LoggerDelegate()

        /** The shows of a category listed while it runs, the page reloads every 10 seconds. */
        internal const val RUNNING_ROWS = 100

        internal fun page(language: String?): String = "./subtitles" + (language?.let { "?language=" + urlEncode(it) } ?: "")
    }

    @GetMapping("/subtitles")
    fun subtitlesPage(@RequestParam(value = "language", required = false) language: String? = null): String = adminPage {
        val chosen = MissingSubtitles.language(language)
        h3 { +"Missing subtitles" }
        val root = settings.rcloneDir?.takeIf { it.isNotBlank() } ?: return@adminPage run { +"RCLONEDIR is not set" }
        val isLocal = localLibrary(root) != null
        val state = analysis.state
        val isRunning = state is ReencodeAnalysisService.State.Running
        form(action = "./analyseSubtitles", method = FormMethod.post) {
            chosen?.let { hiddenInput(name = "language") { value = it } }
            label { checkBoxInput(name = "includeMovies") { value = "true" }; +" the movies as well" }
            +" "
            button(type = ButtonType.submit) { disabled = !isLocal || isRunning; +"Read the videos" }
        }
        if (isRunning) {
            form(action = "./stopSubtitleCheck", method = FormMethod.post) {
                chosen?.let { hiddenInput(name = "language") { value = it } }
                button(type = ButtonType.submit) { +"Stop" }
            }
        }
        +(if (isLocal) "Reads the subtitle tracks of each video with ffprobe and looks for subtitle files of the same name " +
                "next to it, nothing is changed. It is the same run as the re-encode estimate: a file read before is only " +
                "read again if it changed. Forced subtitles don't count."
        else "The subtitle check needs RCLONEDIR to be a local folder, e.g. a mounted library.")
        br(); br()
        when (state) {
            ReencodeAnalysisService.State.Idle -> +"Nothing read yet."
            is ReencodeAnalysisService.State.Failed -> +state.message
            is ReencodeAnalysisService.State.Running -> {
                meta { httpEquiv = "refresh"; content = "10" }
                val read = state.files.toList()
                val total = state.total?.let { "of $it videos" } ?: "of ${state.found} videos found so far, still listing"
                p { +"read ${read.size} $total since ${TIME_FORMAT.format(state.since)}, this page reloads itself. The videos read so far:" }
                missing(read, state.subtitleFiles.toList(), chosen, maxRows = RUNNING_ROWS)
            }
            is ReencodeAnalysisService.State.Analysed -> {
                p {
                    +("${state.files.size} videos read at ${TIME_FORMAT.format(state.finishedAt)}" +
                            (if (state.includesMovies) ", movies included" else ", without the movies") + ".")
                    if (state.stopped) { +" "; b { +"Stopped before the end, only the videos read so far are checked." } }
                }
                missing(state.files, state.subtitleFiles, chosen)
            }
        }
    }

    private fun FlowContent.missing(files: List<AnalysedFile>, subtitleFiles: List<String>, language: String?, maxRows: Int = Int.MAX_VALUE) {
        if (files.isEmpty()) return
        val videos = MissingSubtitles.videos(files, subtitleFiles)
        form(action = "./subtitles", method = FormMethod.get) {
            label {
                +"without subtitles in "
                select {
                    name = "language"
                    option { value = ""; selected = language == null; +"any language" }
                    (MissingSubtitles.languages(videos) + listOfNotNull(language)).distinct().forEach { code ->
                        option { value = code; selected = code == language; +"${MissingSubtitles.languageName(code)} ($code)" }
                    }
                }
            }
            +" "
            button(type = ButtonType.submit) { +"Show" }
        }
        val groups = MissingSubtitles.groups(videos, language)
        val missing = groups.sumOf { it.missing.size }
        val unknown = groups.sumOf { it.unknown.size }
        val inLanguage = language?.let { " in ${MissingSubtitles.languageName(it)}" } ?: ""
        p {
            b { +"$missing of ${videos.size} videos have no subtitles$inLanguage" }
            if (language != null) +" (a subtitle of unknown language counts for any language)"
            if (unknown > 0) +", $unknown couldn't be read by ffprobe and have no subtitle file"
            +"."
        }
        if (groups.isEmpty()) return
        groups.groupBy { it.category }.forEach { (category, categoryGroups) ->
            h4 { +"$category: ${categoryGroups.sumOf { it.missing.size }} videos in ${categoryGroups.count { it.missing.isNotEmpty() }} folders" }
            categoryGroups.take(maxRows).forEach { group ->
                details {
                    summary {
                        +"${group.name}: "
                        +(if (group.missing.size == group.videos) "all ${group.videos} videos" else "${group.missing.size} of ${group.videos} videos")
                        if (group.unknown.isNotEmpty()) +", ${group.unknown.size} unread"
                        +" "
                        folderLink(group.folder)
                    }
                    group.missing.forEach { +it.substringAfterLast('/'); br() }
                    group.unknown.forEach { +"${it.substringAfterLast('/')} (ffprobe couldn't read it)"; br() }
                }
            }
            if (categoryGroups.size > maxRows) p { +"… and ${categoryGroups.size - maxRows} more, all are listed when it is done." }
        }
    }

    /** Starts reading the videos (the re-encode analysis), nothing changes. */
    @PostMapping("/analyseSubtitles")
    fun analyseSubtitles(
        @RequestParam(value = "includeMovies", required = false) includeMovies: Boolean?,
        @RequestParam(value = "language", required = false) language: String? = null,
        authentication: Authentication? = null,
    ): ResponseEntity<Void> {
        settings.rcloneDir?.let { localLibrary(it) }?.let { library ->
            if (analysis.analyse(library, includeMovies == true)) logger.info("subtitle check started (admin {})", authentication?.name)
        }
        return seeOther(page(MissingSubtitles.language(language)))
    }

    /** Stops the running analysis, what was read so far is shown. */
    @PostMapping("/stopSubtitleCheck")
    fun stopSubtitleCheck(@RequestParam(value = "language", required = false) language: String? = null): ResponseEntity<Void> {
        analysis.stop()
        return seeOther(page(MissingSubtitles.language(language)))
    }
}
