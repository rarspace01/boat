package boat.web.admin

import boat.core.BoatSettings
import boat.core.Formatting.humanReadableByteCountBinary
import boat.core.LoggerDelegate
import boat.reencode.AnalysedFile
import boat.reencode.AudioTarget
import boat.reencode.EncodingMachine
import boat.reencode.ReencodeAnalysisService
import boat.reencode.ReencodeEstimate
import boat.reencode.ReencodeOptions
import boat.reencode.TargetCodec
import boat.reencode.TargetQuality
import boat.web.admin.AdminPages.TIME_FORMAT
import boat.web.admin.AdminPages.adminPage
import boat.web.admin.AdminPages.backToAdmin
import boat.web.admin.AdminPages.durationText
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
import kotlinx.html.unsafe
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
        // once for the table, not on each of its cells: a library has thousands of shows
        private const val TABLE_CSS = "table.estimate td, table.estimate th { padding: 0 0.6em 0 0; vertical-align: top; } " +
                "table.estimate td.number { text-align: right; white-space: nowrap; }"

        /** The shows of a category listed while it runs, the page reloads every 10 seconds. */
        internal const val RUNNING_ROWS = 100

        internal fun progress(running: ReencodeAnalysisService.State.Running, read: Int, now: Instant): String {
            val total = running.total
            val count = if (total == null) "read $read of ${running.found} videos found so far, still listing"
            else "read $read of $total videos"
            val rate = running.probeRate(now)?.let { String.format(Locale.ROOT, ", %.1f files/s", it) } ?: ""
            val remaining = running.remaining(now)?.let { ", about ${durationText(it)} to go" } ?: ""
            return "$count (${running.fromCache} from the cache$rate$remaining) since ${TIME_FORMAT.format(running.since)}, " +
                    "this page reloads itself. The estimate of the videos read so far:"
        }

        internal fun options(codec: String?, quality: String?, maxHeight: Int?, audio: String?, minSaving: Int?, machine: String? = null): ReencodeOptions {
            val defaults = ReencodeOptions()
            return ReencodeOptions(
                codec = TargetCodec.entries.firstOrNull { it.name == codec } ?: defaults.codec,
                quality = TargetQuality.entries.firstOrNull { it.name == quality } ?: defaults.quality,
                maxHeight = maxHeight?.takeIf { height -> MAX_HEIGHTS.any { it.first == height } && height > 0 },
                audio = AudioTarget.entries.firstOrNull { it.name == audio } ?: defaults.audio,
                minSavingPercent = minSaving?.takeIf { it in MIN_SAVINGS } ?: defaults.minSavingPercent,
                machine = EncodingMachine.entries.firstOrNull { it.name == machine } ?: defaults.machine,
            )
        }

        internal fun query(options: ReencodeOptions): String =
            "codec=${options.codec.name}&quality=${options.quality.name}&maxHeight=${options.maxHeight ?: 0}" +
                    "&audio=${options.audio.name}&minSaving=${options.minSavingPercent}&machine=${options.machine.name}"

        /** "40 min", "7 h", "12 days": an estimate this rough needs no more digits. */
        internal fun encodeTime(seconds: Double): String {
            val hours = seconds / 3600
            return when {
                seconds <= 0 -> "-"
                hours < 1 -> "${(seconds / 60).toLong().coerceAtLeast(1)} min"
                hours < 48 -> String.format(Locale.ROOT, "%.0f h", hours)
                else -> String.format(Locale.ROOT, "%.0f days", hours / 24)
            }
        }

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
        @RequestParam(value = "machine", required = false) machine: String? = null,
    ): String = adminPage {
        val options = options(codec, quality, maxHeight, audio, minSaving, machine)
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
                p { +progress(state, read.size, Instant.now()) }
                estimate(read, options, maxRows = RUNNING_ROWS)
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
        hiddenInput(name = "machine") { value = options.machine.name }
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
            label {
                +"encoded on "
                select { name = "machine"; EncodingMachine.entries.forEach { option { value = it.name; selected = it == options.machine; +it.label } } }
            }
            +" "
            button(type = ButtonType.submit) { +"Estimate" }
        }
    }

    private fun FlowContent.estimate(files: List<AnalysedFile>, options: ReencodeOptions, maxRows: Int = Int.MAX_VALUE) {
        if (files.isEmpty()) return
        val groups = ReencodeEstimate.groups(files, options)
        val size = groups.sumOf { it.sizeBytes }
        val after = groups.sumOf { it.bytesAfter }
        val worthIt = groups.sumOf { it.worthIt }
        val encodeSeconds = groups.sumOf { it.encodeSeconds }
        p {
            b { +"${size(size)} now, about ${size(after)} after, saves about ${size(size - after)} (${percent(size - after, size)})" }
            br()
            b { +"Re-encoding the $worthIt videos takes about ${encodeTime(encodeSeconds)} of encoding on ${options.machine.label}" }
            +(" (${options.codec.label} at about ${options.codec.framesPerSecond1080p.toInt()} frames/s at 1080p on an 8-core CPU, " +
                    "quality \"${options.quality.label}\", at 25 frames/s of video; a 4K frame takes four times as long). " +
                    "A GPU encoder is several times faster but needs a higher bitrate for the same quality.")
            br()
            +("$worthIt of ${files.size} videos would get at least ${options.minSavingPercent}% smaller, the others are counted as they are. " +
                    "A rough guess from codec, resolution and bitrate: grainy film needs more, animation far less. " +
                    "Try a few episodes before re-encoding a whole show.")
        }
        style { unsafe { raw(TABLE_CSS) } }
        groups.groupBy { it.category }.forEach { (category, categoryGroups) ->
            val categorySize = categoryGroups.sumOf { it.sizeBytes }
            val categoryAfter = categoryGroups.sumOf { it.bytesAfter }
            h4 {
                +("$category: saves about ${size(categorySize - categoryAfter)} of ${size(categorySize)}, " +
                        "about ${encodeTime(categoryGroups.sumOf { it.encodeSeconds })} of encoding")
            }
            table(classes = "estimate") {
                tr {
                    listOf("show / movie", "videos", "now", "after", "saves", "encoding", "video now", "audio now").forEach { th { +it } }
                }
                categoryGroups.take(maxRows).forEach { group ->
                    tr {
                        td { +"${group.name} "; folderLink(group.folder) }
                        td(classes = "number") {
                            +"${group.worthIt}/${group.files}"
                            if (group.unread > 0) +" (${group.unread} unread)"
                        }
                        td(classes = "number") { +size(group.sizeBytes) }
                        td(classes = "number") { +size(group.bytesAfter) }
                        td(classes = "number") { +"${size(group.savedBytes)} (${percent(group.savedBytes, group.sizeBytes)})" }
                        td(classes = "number") { +encodeTime(group.encodeSeconds) }
                        td { +group.video }
                        td { +group.audio }
                    }
                }
            }
            if (categoryGroups.size > maxRows) p { +"… and ${categoryGroups.size - maxRows} more, all are listed when it is done." }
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
        @RequestParam(value = "machine", required = false) machine: String? = null,
        authentication: Authentication? = null,
    ): ResponseEntity<Void> {
        settings.rcloneDir?.let { localLibrary(it) }?.let { library ->
            if (analysis.analyse(library, includeMovies == true)) logger.info("re-encode analysis started (admin {})", authentication?.name)
        }
        return redirect(options(codec, quality, maxHeight, audio, minSaving, machine))
    }

    /** Stops the running analysis, what was read so far is shown. */
    @PostMapping("/stopReencodeAnalysis")
    fun stopReencodeAnalysis(
        @RequestParam(value = "codec", required = false) codec: String? = null,
        @RequestParam(value = "quality", required = false) quality: String? = null,
        @RequestParam(value = "maxHeight", required = false) maxHeight: Int? = null,
        @RequestParam(value = "audio", required = false) audio: String? = null,
        @RequestParam(value = "minSaving", required = false) minSaving: Int? = null,
        @RequestParam(value = "machine", required = false) machine: String? = null,
    ): ResponseEntity<Void> {
        analysis.stop()
        return redirect(options(codec, quality, maxHeight, audio, minSaving, machine))
    }

    private fun redirect(options: ReencodeOptions): ResponseEntity<Void> = seeOther("./reencode?" + query(options))
}
