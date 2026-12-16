package boat.web.admin

import boat.core.BoatSettings
import boat.core.Formatting.humanReadableByteCountBinary
import boat.core.LoggerDelegate
import boat.reencode.AnalysedFile
import boat.reencode.AudioTarget
import boat.reencode.ReencodeAnalysisService
import boat.reencode.ReencodeEstimate
import boat.reencode.ReencodeOptions
import boat.reencode.TargetCodec
import boat.reencode.TargetQuality
import boat.web.admin.AdminPages.TIME_FORMAT
import boat.web.admin.AdminPages.adminPage
import boat.web.admin.AdminPages.backToAdmin
import boat.web.admin.AdminPages.folderLink
import boat.web.admin.AdminPages.localLibrary
import boat.web.admin.AdminPages.seeOther
import kotlinx.html.ButtonType
import kotlinx.html.FORM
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
import kotlinx.html.style
import kotlinx.html.summary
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
import java.util.Locale

/**
 * The re-encode estimate of a local library: reads the videos with ffprobe ([ReencodeAnalysisService]) and tells per
 * show roughly how much re-encoding them would save ([ReencodeEstimate]). The options of the estimate are parameters of
 * the page, changing them doesn't read the videos again. Nothing in the library changes.
 */
@RestController
@RequestMapping("/boat/admin")
class ReencodeController(
    private val analysis: ReencodeAnalysisService,
    private val settings: BoatSettings,
) {
    companion object {
        private val logger by LoggerDelegate()

        private val MAX_HEIGHTS = listOf(0 to "keep", 2160 to "2160p", 1080 to "1080p", 720 to "720p", 576 to "576p")
        private val MIN_SAVINGS = listOf(10, 25, 40, 60)
        private const val CELL_STYLE = "padding:0 0.6em 0 0;vertical-align:top"
        private const val NUMBER_STYLE = "$CELL_STYLE;text-align:right;white-space:nowrap"

        internal fun options(codec: String?, quality: String?, maxHeight: Int?, audio: String?, minSaving: Int?): ReencodeOptions {
            val defaults = ReencodeOptions()
            return ReencodeOptions(
                codec = TargetCodec.entries.firstOrNull { it.name == codec } ?: defaults.codec,
                quality = TargetQuality.entries.firstOrNull { it.name == quality } ?: defaults.quality,
                maxHeight = maxHeight?.takeIf { height -> MAX_HEIGHTS.any { it.first == height } && height > 0 },
                audio = AudioTarget.entries.firstOrNull { it.name == audio } ?: defaults.audio,
                minSavingPercent = minSaving?.takeIf { it in MIN_SAVINGS } ?: defaults.minSavingPercent,
            )
        }

        internal fun query(options: ReencodeOptions): String =
            "codec=${options.codec.name}&quality=${options.quality.name}&maxHeight=${options.maxHeight ?: 0}" +
                    "&audio=${options.audio.name}&minSaving=${options.minSavingPercent}"

        private fun size(bytes: Long): String = humanReadableByteCountBinary(bytes)

        private fun percent(part: Long, whole: Long): String =
            if (whole <= 0) "" else String.format(Locale.ROOT, "%.0f%%", part * 100.0 / whole)
    }

    @GetMapping("/reencode")
    fun reencodePage(
        @RequestParam(value = "codec", required = false) codec: String? = null,
        @RequestParam(value = "quality", required = false) quality: String? = null,
        @RequestParam(value = "maxHeight", required = false) maxHeight: Int? = null,
        @RequestParam(value = "audio", required = false) audio: String? = null,
        @RequestParam(value = "minSaving", required = false) minSaving: Int? = null,
    ): String = adminPage {
        val options = options(codec, quality, maxHeight, audio, minSaving)
        backToAdmin()
        h3 { +"Re-encode estimate" }
        val root = settings.rcloneDir?.takeIf { it.isNotBlank() } ?: return@adminPage run { +"RCLONEDIR is not set" }
        val isLocal = localLibrary(root) != null
        val state = analysis.state
        val isRunning = state is ReencodeAnalysisService.State.Running
        form(action = "./analyseReencode", method = FormMethod.post) {
            optionFields(options)
            label { checkBoxInput(name = "includeMovies") { value = "true" }; +" the movies as well" }
            +" "
            button(type = ButtonType.submit) { disabled = !isLocal || isRunning; +"Read the videos" }
        }
        if (isRunning) {
            form(action = "./stopReencodeAnalysis", method = FormMethod.post) {
                optionFields(options)
                button(type = ButtonType.submit) { +"Stop" }
            }
        }
        +(if (isLocal) "Reads the header of each video of the series with ffprobe, nothing is changed. A file read before " +
                "is only read again if it changed, so the next run is quick."
        else "The re-encode estimate needs RCLONEDIR to be a local folder, e.g. a mounted library.")
        br(); br()
        optionsForm(options)
        when (state) {
            ReencodeAnalysisService.State.Idle -> +"Nothing read yet."
            is ReencodeAnalysisService.State.Running -> {
                meta { httpEquiv = "refresh"; content = "10" }
                val read = state.files.toList()
                p {
                    +(state.total?.let { "read ${read.size} of $it videos (${state.fromCache} from the cache)" } ?: "listing the videos")
                    +" since ${TIME_FORMAT.format(state.since)}, this page reloads itself. The estimate of the videos read so far:"
                }
                estimate(read, options)
            }
            is ReencodeAnalysisService.State.Failed -> +state.message
            is ReencodeAnalysisService.State.Analysed -> {
                p {
                    +("${state.files.size} videos read at ${TIME_FORMAT.format(state.finishedAt)} (${state.fromCache} from the cache)" +
                            (if (state.includesMovies) ", movies included" else "") + ".")
                    if (state.stopped) { +" "; b { +"Stopped before the end, only the videos read so far are counted." } }
                }
                estimate(state.files, options)
            }
        }
    }

    // the options of the estimate go along with the buttons, the page after them shows the same estimate
    private fun FORM.optionFields(options: ReencodeOptions) {
        hiddenInput(name = "codec") { value = options.codec.name }
        hiddenInput(name = "quality") { value = options.quality.name }
        hiddenInput(name = "maxHeight") { value = "${options.maxHeight ?: 0}" }
        hiddenInput(name = "audio") { value = options.audio.name }
        hiddenInput(name = "minSaving") { value = "${options.minSavingPercent}" }
    }

    private fun FlowContent.optionsForm(options: ReencodeOptions) {
        form(action = "./reencode", method = FormMethod.get) {
            label {
                +"codec "
                select { name = "codec"; TargetCodec.entries.forEach { option { value = it.name; selected = it == options.codec; +it.label } } }
            }
            +" "
            label {
                +"quality "
                select { name = "quality"; TargetQuality.entries.forEach { option { value = it.name; selected = it == options.quality; +it.label } } }
            }
            +" "
            label {
                +"at most "
                select {
                    name = "maxHeight"
                    MAX_HEIGHTS.forEach { (height, text) -> option { value = "$height"; selected = height == (options.maxHeight ?: 0); +text } }
                }
            }
            +" "
            label {
                +"audio "
                select { name = "audio"; AudioTarget.entries.forEach { option { value = it.name; selected = it == options.audio; +it.label } } }
            }
            +" "
            label {
                +"only files which get at least "
                select { name = "minSaving"; MIN_SAVINGS.forEach { option { value = "$it"; selected = it == options.minSavingPercent; +"$it%" } } }
                +" smaller"
            }
            +" "
            button(type = ButtonType.submit) { +"Estimate" }
        }
    }

    private fun FlowContent.estimate(files: List<AnalysedFile>, options: ReencodeOptions) {
        if (files.isEmpty()) return
        val groups = ReencodeEstimate.groups(files, options)
        val size = groups.sumOf { it.sizeBytes }
        val after = groups.sumOf { it.bytesAfter }
        val worthIt = groups.sumOf { it.worthIt }
        p {
            b { +"${size(size)} now, about ${size(after)} after, saves about ${size(size - after)} (${percent(size - after, size)})" }
            br()
            +("$worthIt of ${files.size} videos would get at least ${options.minSavingPercent}% smaller, the others are counted as they are. " +
                    "A rough guess from codec, resolution and bitrate: grainy film needs more, animation far less. " +
                    "Try a few episodes before re-encoding a whole show.")
        }
        groups.groupBy { it.category }.forEach { (category, categoryGroups) ->
            val categorySize = categoryGroups.sumOf { it.sizeBytes }
            val categoryAfter = categoryGroups.sumOf { it.bytesAfter }
            h4 { +"$category: saves about ${size(categorySize - categoryAfter)} of ${size(categorySize)}" }
            table {
                tr {
                    listOf("show / movie", "videos", "now", "after", "saves", "video now", "audio now").forEach { th { style = CELL_STYLE; +it } }
                }
                categoryGroups.forEach { group ->
                    tr {
                        td { style = CELL_STYLE; +"${group.name} "; folderLink(group.folder) }
                        td {
                            style = NUMBER_STYLE
                            +"${group.worthIt}/${group.files}"
                            if (group.unread > 0) +" (${group.unread} unread)"
                        }
                        td { style = NUMBER_STYLE; +size(group.sizeBytes) }
                        td { style = NUMBER_STYLE; +size(group.bytesAfter) }
                        td { style = NUMBER_STYLE; +"${size(group.savedBytes)} (${percent(group.savedBytes, group.sizeBytes)})" }
                        td { style = CELL_STYLE; +group.video }
                        td { style = CELL_STYLE; +group.audio }
                    }
                }
            }
        }
        val unreadable = files.filter { it.streams == null }
        if (unreadable.isNotEmpty()) {
            details {
                summary { +"ffprobe could not read ${unreadable.size} videos, they are counted as they are" }
                unreadable.forEach { +"${it.relativePath} (${it.problem ?: "?"})"; br() }
            }
        }
    }

    /** Starts reading the videos, nothing changes. */
    @PostMapping("/analyseReencode")
    fun analyseReencode(
        @RequestParam(value = "includeMovies", required = false) includeMovies: Boolean?,
        @RequestParam(value = "codec", required = false) codec: String? = null,
        @RequestParam(value = "quality", required = false) quality: String? = null,
        @RequestParam(value = "maxHeight", required = false) maxHeight: Int? = null,
        @RequestParam(value = "audio", required = false) audio: String? = null,
        @RequestParam(value = "minSaving", required = false) minSaving: Int? = null,
        authentication: Authentication? = null,
    ): ResponseEntity<Void> {
        settings.rcloneDir?.let { localLibrary(it) }?.let { library ->
            if (analysis.analyse(library, includeMovies == true)) logger.info("re-encode analysis started (admin {})", authentication?.name)
        }
        return redirect(options(codec, quality, maxHeight, audio, minSaving))
    }

    /** Stops the running analysis, what was read so far is shown. */
    @PostMapping("/stopReencodeAnalysis")
    fun stopReencodeAnalysis(
        @RequestParam(value = "codec", required = false) codec: String? = null,
        @RequestParam(value = "quality", required = false) quality: String? = null,
        @RequestParam(value = "maxHeight", required = false) maxHeight: Int? = null,
        @RequestParam(value = "audio", required = false) audio: String? = null,
        @RequestParam(value = "minSaving", required = false) minSaving: Int? = null,
    ): ResponseEntity<Void> {
        analysis.stop()
        return redirect(options(codec, quality, maxHeight, audio, minSaving))
    }

    private fun redirect(options: ReencodeOptions): ResponseEntity<Void> = seeOther("./reencode?" + query(options))
}
