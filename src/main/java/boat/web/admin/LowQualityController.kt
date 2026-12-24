package boat.web.admin

import boat.core.BoatSettings
import boat.core.LoggerDelegate
import boat.media.MediaItem
import boat.media.MediaType
import boat.queue.QueueService
import boat.reencode.AnalysedFile
import boat.reencode.LowQuality
import boat.reencode.ReencodeAnalysisService
import boat.releases.ReleaseResolution
import boat.transfer.TransferService
import boat.transfer.TransferStatus
import boat.web.admin.AdminPages.TIME_FORMAT
import boat.web.admin.AdminPages.adminPage
import boat.web.admin.AdminPages.folderLink
import boat.web.admin.AdminPages.localLibrary
import boat.web.admin.AdminPages.seeOther
import boat.web.admin.AdminPages.urlEncode
import kotlinx.html.ButtonType
import kotlinx.html.FlowContent
import kotlinx.html.FormMethod
import kotlinx.html.a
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
 * The movies and episodes the library only has below 1080p ([LowQuality]), to queue them again in a better quality. The
 * videos are read by the run of the re-encode estimate ([ReencodeAnalysisService]) with its cache. The queue takes only
 * releases of at least the chosen quality for them ([MediaItem.minimumHeight]), and the old files stay: the check for
 * duplicates deletes the worse version once the better one is there.
 */
@RestController
@RequestMapping("/boat/admin")
class LowQualityController(
    private val analysis: ReencodeAnalysisService,
    private val queueService: QueueService,
    private val transferService: TransferService,
    private val settings: BoatSettings,
) {
    companion object {
        private val logger by LoggerDelegate()

        /** The shows of a category listed while it runs, the page reloads every 10 seconds. */
        internal const val RUNNING_ROWS = 100

        /** What is read, the first one is the default. */
        internal enum class Scope(val label: String, val movies: Boolean, val series: Boolean) {
            ALL("movies and series", true, true),
            MOVIES("only movies", true, false),
            SERIES("only series", false, true),
        }

        /** Which of the found ones are selected at first: all series at once would be a lot to download again. */
        internal enum class Selection(val label: String, val movies: Boolean, val series: Boolean) {
            MOVIES("movies", true, false),
            SERIES("series", false, true),
            ALL("all", true, true),
            NONE("none", false, false);

            val parameter = name.lowercase()

            fun selects(wanted: LowQuality.Wanted) = if (wanted.isSeries) series else movies
        }

        /** The resolutions the list can be limited to be below of, the first one (everything of low quality) is the default. */
        internal val LIMITS = listOf(ReleaseResolution.FULL_HD, 720, 576, 480, 360)

        /** The qualities they can be downloaded in, the first one is the default. */
        internal val TARGETS = listOf(ReleaseResolution.FULL_HD, 720)

        private fun targetOf(target: Int?): Int = target?.takeIf { it in TARGETS } ?: TARGETS.first()

        /** What has the [target] already isn't downloaded in it again, so the limit is never above it. */
        private fun limitOf(below: Int?, target: Int): Int = minOf(below?.takeIf { it in LIMITS } ?: LIMITS.first(), target)

        private fun describeTarget(target: Int) = if (target < ReleaseResolution.FULL_HD) "${target}p, better only without it" else "${target}p or better"

        /** Transfers which don't bring their files any more unless they are restarted by hand. */
        internal val FAILED = setOf(TransferStatus.ERROR, TransferStatus.UPLOAD_TO_DRIVE_FAILED, TransferStatus.DELETED)

        internal fun mediaItemOf(wanted: LowQuality.Wanted, target: Int) = MediaItem(
            title = wanted.title, year = wanted.year, type = if (wanted.isSeries) MediaType.Series else MediaType.Movie, id = wanted.mediaId,
            season = wanted.season, episode = wanted.episode, minimumHeight = target,
        )

        internal fun describe(wanted: LowQuality.Wanted): String {
            val heights = if (wanted.heights.first == wanted.heights.last) "${wanted.heights.first}p" else "${wanted.heights.first}p-${wanted.heights.last}p"
            return when {
                !wanted.isSeries -> heights
                wanted.episode == null -> "Season ${wanted.season}, all ${wanted.videos} episodes in the library: $heights"
                else -> "S%02dE%02d: ".format(wanted.season, wanted.episode) + heights
            }
        }
    }

    /** What is queued or downloaded in a better quality already. A movie has no [season], [episodes] is null for a whole season. */
    private class Pending(val mediaId: String?, val type: MediaType?, val season: Int?, val episodes: List<Int>?, val text: String) {
        fun covers(wanted: LowQuality.Wanted): Boolean =
            mediaId.equals(wanted.mediaId, ignoreCase = true) && (type == MediaType.Series) == wanted.isSeries && season == wanted.season &&
                (episodes == null || wanted.episode == null || wanted.episode in episodes)
    }

    private fun pending(): List<Pending> =
        queueService.getQueue().filter { it.minimumHeight != null }
            .map { Pending(it.id, it.type, it.season, it.episode?.let(::listOf), "queued") } +
            transferService.getAll().filter { it.transferStatus !in FAILED }
                .mapNotNull { transfer -> transfer.upgrade?.let { Pending(transfer.remoteMediaId, transfer.mediaType, transfer.season, it.episodes, "downloading") } }

    @GetMapping("/lowQuality")
    fun lowQualityPage(
        @RequestParam(value = "message", required = false) message: String? = null,
        @RequestParam(value = "select", required = false) select: String? = null,
        @RequestParam(value = "below", required = false) below: Int? = null,
        @RequestParam(value = "target", required = false) target: Int? = null,
    ): String = adminPage(message = message) {
        h3 { +"Low quality videos" }
        val root = settings.rcloneDir?.takeIf { it.isNotBlank() } ?: return@adminPage run { +"RCLONEDIR is not set" }
        val isLocal = localLibrary(root) != null
        val state = analysis.state
        val isRunning = state is ReencodeAnalysisService.State.Running
        form(action = "./analyseLowQuality", method = FormMethod.post) {
            label {
                +"look at "
                select { name = "scope"; Scope.entries.forEach { option { value = it.name; +it.label } } }
            }
            +" "
            button(type = ButtonType.submit) { disabled = !isLocal || isRunning; +"Read the videos" }
        }
        if (isRunning) {
            form(action = "./stopLowQuality", method = FormMethod.post) { button(type = ButtonType.submit) { +"Stop" } }
        }
        +(if (isLocal) "Looks for movies and episodes below 1080p by the resolution ffprobe reads, nothing is changed. It is the same run " +
                "as the re-encode estimate: a file read before is only read again if it changed."
        else "The check needs RCLONEDIR to be a local folder, e.g. a mounted library.")
        br(); br()
        when (state) {
            ReencodeAnalysisService.State.Idle -> +"Nothing read yet."
            is ReencodeAnalysisService.State.Failed -> +state.message
            is ReencodeAnalysisService.State.Running -> {
                meta { httpEquiv = "refresh"; content = "10" }
                val read = state.files.toList()
                val total = state.total?.let { "of $it videos" } ?: "of ${state.found} videos found so far, still listing"
                p {
                    +("read ${read.size} $total since ${TIME_FORMAT.format(state.since)}, this page reloads itself. " +
                            "They can be selected and queued when it is done. Found so far:")
                }
                runningResult(LowQuality.of(read))
            }
            is ReencodeAnalysisService.State.Analysed -> {
                p {
                    +("${state.files.size} videos read at ${TIME_FORMAT.format(state.finishedAt)}" +
                            ", ${state.scopeText}.")
                    if (state.stopped) { +" "; b { +"Stopped before the end, only the videos read so far are checked." } }
                }
                result(state.files, Selection.entries.firstOrNull { it.parameter == select } ?: Selection.MOVIES, limitOf(below, targetOf(target)), targetOf(target))
            }
        }
    }

    private fun FlowContent.runningResult(result: LowQuality.Result) {
        summaryOf(result)
        result.groups.groupBy { it.category }.forEach { (category, groups) ->
            h4 { +category }
            groups.take(RUNNING_ROWS).forEach { group ->
                +"${group.name}: ${group.wanted.joinToString("; ", transform = ::describe)}"
                br()
            }
            if (groups.size > RUNNING_ROWS) p { +"… and ${groups.size - RUNNING_ROWS} more, all are listed when it is done." }
        }
    }

    private fun FlowContent.summaryOf(result: LowQuality.Result, below: Int = ReleaseResolution.FULL_HD) {
        val wanted = result.wanted
        p {
            b {
                +("${wanted.count { !it.isSeries }} movies and ${wanted.filter { it.isSeries }.sumOf { it.videos }} episodes are only there below ${below}p")
            }
            if (result.unread > 0) +", ${result.unread} videos tell no resolution and are left out"
            +"."
        }
    }

    private fun FlowContent.result(files: List<AnalysedFile>, selection: Selection, below: Int, target: Int) {
        val result = LowQuality.of(files, below)
        fun link(select: Selection = selection, limit: Int = below, quality: Int = target) =
            "./lowQuality?select=${select.parameter}&below=$limit&target=$quality"
        p {
            +"Download in: "
            choices(TARGETS, target, ::describeTarget) { link(limit = minOf(below, it), quality = it) }
            br()
            +"Show: "
            choices(LIMITS.filter { it <= target }, below, { "below ${it}p" }) { link(limit = it) }
        }
        summaryOf(result, below)
        if (result.groups.isNotEmpty()) {
            val pending = pending()
            p {
                +("The queue takes only releases of ${target}p or better for the selected ones" +
                        (if (target < ReleaseResolution.FULL_HD) ", a better one only if there is none of ${target}p" else "") +
                        ", without one the title leaves the queue. A season " +
                        "whose episodes in the library are all below ${below}p is queued as one season pack, which also brings the episodes " +
                        "the library doesn't have. The old files stay, ")
                a(href = "./duplicates") { +"Check for duplicates" }
                +" deletes the worse versions afterwards. Read the videos again to see what is left."
            }
            p {
                +"Select: "
                choices(Selection.entries, selection, { it.label }) { link(select = it) }
            }
            form(action = "./queueLowQuality", method = FormMethod.post) {
                hiddenInput(name = "below") { value = below.toString() }
                hiddenInput(name = "target") { value = target.toString() }
                p { button(type = ButtonType.submit) { +"Queue the selected in ${target}p or better" } }
                result.groups.groupBy { it.category }.forEach { (category, groups) ->
                    h4 { +"$category [${groups.size}]" }
                    groups.forEach { group -> group(group, pending, selection) }
                }
                p { button(type = ButtonType.submit) { +"Queue the selected in ${target}p or better" } }
            }
        }
        if (result.unidentified.isNotEmpty()) {
            details {
                summary { +"${result.unidentified.size} videos below ${below}p can't be queued, their names tell no id or no episode" }
                result.unidentified.forEach { +it; br() }
            }
        }
    }

    /** The [entries] as links, the [current] one is bold. */
    private fun <T> FlowContent.choices(entries: List<T>, current: T, label: (T) -> String, link: (T) -> String) {
        entries.forEachIndexed { index, it ->
            if (index > 0) +", "
            if (it == current) b { +label(it) } else a(href = link(it)) { +label(it) }
        }
    }

    private fun FlowContent.group(group: LowQuality.Group, pending: List<Pending>, selection: Selection) {
        p {
            b { +group.name }
            +" "
            folderLink(group.folder)
            group.wanted.forEach { wanted ->
                val covered = pending.firstOrNull { it.covers(wanted) }
                br()
                label {
                    checkBoxInput(name = "item") { value = wanted.key; checked = selection.selects(wanted) && covered == null; disabled = covered != null }
                    +" ${describe(wanted)}"
                    covered?.let { +" (${it.text} already)" }
                }
            }
        }
    }

    /**
     * Queues the [selected] ones ([LowQuality.Wanted.key]) in a better quality. They are looked up in the last analysis:
     * what isn't of low quality any more, or is queued or downloaded for it already, is left out. [below] is the limit of the
     * page they were selected on: it decides whether a season is one entry or its episodes are. [target] is the quality
     * they are wanted in ([MediaItem.minimumHeight]).
     */
    @PostMapping("/queueLowQuality")
    fun queueLowQuality(
        @RequestParam(value = "item", required = false) selected: List<String>?,
        @RequestParam(value = "below", required = false) below: Int? = null,
        @RequestParam(value = "target", required = false) target: Int? = null,
        authentication: Authentication? = null,
    ): ResponseEntity<Void> {
        val analysed = analysis.state as? ReencodeAnalysisService.State.Analysed
            ?: return redirect("the videos are not read or read again right now, nothing was queued")
        val quality = targetOf(target)
        val limit = limitOf(below, quality)
        val keys = selected.orEmpty().toSet()
        val pending = pending()
        val items = LowQuality.of(analysed.files, limit).wanted.filter { it.key in keys }
            .filter { wanted -> pending.none { it.covers(wanted) } }.map { mediaItemOf(it, quality) }
        queueService.addAll(items)
        val movies = items.count { it.type == MediaType.Movie }
        val seasons = items.count { it.season != null && it.episode == null }
        val queued = "$movies movie(s), $seasons season(s) and ${items.size - movies - seasons} episode(s) in ${quality}p or better"
        logger.info("queued {} (admin {})", queued, authentication?.name)
        return redirect("queued $queued", limit, quality)
    }

    private fun redirect(message: String, below: Int = LIMITS.first(), target: Int = TARGETS.first()): ResponseEntity<Void> =
        seeOther("./lowQuality?below=$below&target=$target&message=" + urlEncode(message))

    /** Starts reading the videos, nothing changes. */
    @PostMapping("/analyseLowQuality")
    fun analyseLowQuality(
        @RequestParam(value = "scope", required = false) scope: String?,
        authentication: Authentication? = null,
    ): ResponseEntity<Void> {
        settings.rcloneDir?.let { localLibrary(it) }?.let { library ->
            val chosen = Scope.entries.firstOrNull { it.name == scope } ?: Scope.ALL
            if (analysis.analyse(library, chosen.movies, chosen.series)) logger.info("low quality check of {} started (admin {})", chosen.label, authentication?.name)
        }
        return seeOther("./lowQuality")
    }

    /** Stops the running analysis, what was read so far is shown. */
    @PostMapping("/stopLowQuality")
    fun stopLowQuality(): ResponseEntity<Void> {
        analysis.stop()
        return seeOther("./lowQuality")
    }
}
