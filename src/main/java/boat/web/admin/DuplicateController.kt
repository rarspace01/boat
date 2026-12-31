package boat.web.admin

import boat.web.admin.AdminPages.CONFIRM_CLEAN_DUPLICATES_SCRIPT
import boat.web.admin.AdminPages.CONFIRM_DELETE_IDENTICAL_SUBTITLES_SCRIPT
import boat.web.admin.AdminPages.CONFIRM_DELETE_LEFTOVER_SUBTITLES_SCRIPT
import boat.web.admin.AdminPages.CONFIRM_SOLVE_DUPLICATES_SCRIPT
import boat.web.admin.AdminPages.SELECT_ALL_DUPLICATES_SCRIPT
import boat.web.admin.AdminPages.adminPage
import boat.web.admin.AdminPages.TIME_FORMAT
import boat.web.admin.AdminPages.deleteFileForm
import boat.web.admin.AdminPages.folderLink
import boat.web.admin.AdminPages.forgetListingOf
import boat.web.admin.AdminPages.localLibrary
import boat.web.admin.AdminPages.parentPath
import boat.web.admin.AdminPages.seeOther
import boat.core.BoatSettings
import boat.library.LibraryIndex
import boat.rename.DuplicateCleaner
import boat.rename.DuplicateCleanupService
import boat.rename.IdenticalSubtitles
import boat.rename.LeftoverSubtitles
import boat.releases.QualityLevel
import boat.rename.SpaceSaving
import boat.rename.SubtitleDuplicates
import boat.core.LoggerDelegate
import org.springframework.http.ResponseEntity
import org.springframework.security.core.Authentication
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import kotlinx.html.ButtonType
import kotlinx.html.FlowContent
import kotlinx.html.FormMethod
import kotlinx.html.b
import kotlinx.html.br
import kotlinx.html.button
import kotlinx.html.checkBoxInput
import kotlinx.html.div
import kotlinx.html.form
import kotlinx.html.h3
import kotlinx.html.hiddenInput
import kotlinx.html.label
import kotlinx.html.meta
import kotlinx.html.onChange
import kotlinx.html.onSubmit
import kotlinx.html.option
import kotlinx.html.select
import kotlinx.html.p
import kotlinx.html.pre
import kotlinx.html.style
import java.io.File
import java.util.Locale

/**
 * The duplicates of the library, which has to be a local folder: analyse which versions are worse and delete them after
 * a confirmation.
 */
@RestController
@RequestMapping("/boat/admin")
class DuplicateController(
    private val libraryIndex: LibraryIndex,
    private val duplicateCleanup: DuplicateCleanupService,
    private val settings: BoatSettings,
) {
    companion object {
        private val logger by LoggerDelegate()

        private val lastSpacePattern = " (?=[^ ]*$)".toRegex()
        private const val NBSP = "\u00A0"
        private const val NOTHING_ANALYSED = "Nothing analysed yet."

        /** The heights a small version needs at least, to choose from. */
        internal val MINIMUM_HEIGHTS = listOf(720, 1080, 2160)
    }

    /** Which version is kept, the first one is the default. */
    internal enum class Keep(val label: String) {
        QUALITY("the best quality"),
        SMALL_EPISODES("the smallest good enough version of the series, the best quality of the movies"),
        SMALL_ALL("the smallest good enough version of the series and movies"),
    }

    private fun ruleOf(keep: String?, minimum: Int?, level: String?): SpaceSaving? {
        val chosen = Keep.entries.firstOrNull { it.name == keep } ?: Keep.QUALITY
        if (chosen == Keep.QUALITY) return null
        return SpaceSaving(
            minimum?.takeIf { it in MINIMUM_HEIGHTS } ?: SpaceSaving.DEFAULT_MINIMUM_HEIGHT,
            QualityLevel.entries.firstOrNull { it.name == level } ?: QualityLevel.BALANCED,
            includesMovies = chosen == Keep.SMALL_ALL,
        )
    }

    /**
     * The progress of the analysis, what it found with the button which deletes the worse versions, or what was deleted.
     * [keep], [minimum] and [level] preselect the rule of the next analysis, else it is the one of the last.
     */
    @GetMapping("/duplicates")
    fun duplicates(
        @RequestParam(value = "keep", required = false) keep: String? = null,
        @RequestParam(value = "minimum", required = false) minimum: Int? = null,
        @RequestParam(value = "level", required = false) level: String? = null,
    ): String = adminPage {
        h3 { +"Duplicates" }
        val root = settings.rcloneDir?.takeIf { it.isNotBlank() } ?: return@adminPage run { +"RCLONEDIR is not set" }
        val library = localLibrary(root)
        val state = duplicateCleanup.state
        if (state is DuplicateCleanupService.State.Running) {
            meta { httpEquiv = "refresh"; content = "10" }
            +"${state.task} since ${TIME_FORMAT.format(state.since)}, this page reloads itself."
            return@adminPage
        }
        cleanupStart(library != null, if (keep != null) ruleOf(keep, minimum, level) else (state as? DuplicateCleanupService.State.Analysed)?.spaceSaving)
        when (state) {
            is DuplicateCleanupService.State.Failed -> +state.message
            is DuplicateCleanupService.State.Cleaned -> {
                freedSpace()
                pre { style = "white-space:pre-wrap"; +state.report }
            }
            // an analysis of another library says nothing about this one
            is DuplicateCleanupService.State.Analysed ->
                if (library != null && state.libraryFolder == library) {
                    freedSpace()
                    cleanupPreview(state, library)
                } else +NOTHING_ANALYSED
            else -> +NOTHING_ANALYSED
        }
    }

    /** How much space the last deletion freed, and all of them since the analysis if there were more. */
    private fun FlowContent.freedSpace() {
        val freed = duplicateCleanup.freed ?: return
        p {
            b { +"The last deletion freed: ${freed.last}" }
            if (freed.total != freed.last) +" (since the analysis: ${freed.total})"
        }
    }

    /** A paragraph which may hold the forms of the buttons, a browser ends a p in front of a form. */
    private fun FlowContent.block(content: FlowContent.() -> Unit) = div { style = "margin:1em 0"; content() }

    /** The subtitles which are there more than once, their names don't say which one fits, and those of another release. */
    private fun FlowContent.subtitleDuplicates(id: String, result: SubtitleDuplicates.Result) {
        fun FlowContent.row(path: String, note: String = "") {
            +"$path$note "
            folderLink(parentPath(path))
            +" "
            deleteFileForm(path, "_blank")
            br()
        }
        h3 { +"Duplicate subtitles [${result.duplicates.size}]" }
        if (result.duplicates.isNotEmpty()) +"More than one subtitle of the same language for a video. Their timing may differ, check which one fits."
        result.duplicates.forEach { duplicate ->
            block {
                b { +"${duplicate.video} (${duplicate.variant.tags.joinToString(", ")})" }
                br()
                duplicate.subtitles.forEach { row(it) }
            }
        }
        if (result.leftovers.isEmpty()) return
        h3 { +"Subtitles of another release [${result.leftovers.size}]" }
        +"The movie or episode is there, but no video next to them has their name, so Plex and VLC don't show them."
        val (replaced, others) = result.leftovers.partition { it.sameAs != null }
        if (replaced.isNotEmpty()) {
            block {
                b { +"The video has another one of the same language [${replaced.size}]" }
                br()
                leftoverForm(id, LeftoverSubtitles.Action.DELETE_REPLACED, "Delete these ${replaced.size}")
                br()
                replaced.forEach { row(it.subtitle, " (the same language as ${it.sameAs!!.substringAfterLast('/')})") }
            }
        }
        if (others.isNotEmpty()) {
            val renamed = LeftoverSubtitles.affected(LeftoverSubtitles.Action.RENAME_OTHERS, others)
            block {
                b { +"The video has none of this language [${others.size}]" }
                br()
                if (renamed.isNotEmpty()) {
                    leftoverForm(id, LeftoverSubtitles.Action.RENAME_OTHERS, "Name ${renamed.size} like their video")
                    +" "
                }
                leftoverForm(id, LeftoverSubtitles.Action.DELETE_OTHERS, "Delete these ${others.size}")
                br()
                if (renamed.isNotEmpty()) +"With the name of the video the players show them. They were made for another release, so their timing may be off."
                br()
                others.forEach { row(it.subtitle, it.renameTo?.let { target -> " → ${target.substringAfterLast('/')}" }.orEmpty()) }
            }
        }
    }

    /** The button which does the [action] with the subtitles of another release, only a rename needs no confirmation. */
    private fun FlowContent.leftoverForm(id: String, action: LeftoverSubtitles.Action, text: String) {
        form(action = "./leftoverSubtitles", method = FormMethod.post) {
            style = "display:inline"
            if (action != LeftoverSubtitles.Action.RENAME_OTHERS) onSubmit = CONFIRM_DELETE_LEFTOVER_SUBTITLES_SCRIPT
            hiddenInput(name = "id") { value = id }
            hiddenInput(name = "action") { value = action.name }
            button(type = ButtonType.submit) { +text }
        }
    }

    private fun FlowContent.cleanupStart(isLocal: Boolean, rule: SpaceSaving?) {
        form(action = "./analyseDuplicates", method = FormMethod.post) {
            val current = if (rule == null) Keep.QUALITY else if (rule.includesMovies) Keep.SMALL_ALL else Keep.SMALL_EPISODES
            val shown = rule ?: SpaceSaving()
            label {
                +"keep "
                select { name = "keep"; Keep.entries.forEach { option { value = it.name; selected = it == current; +it.label } } }
            }
            br()
            label {
                +"good enough is at least "
                select { name = "minimum"; MINIMUM_HEIGHTS.forEach { option { value = "$it"; selected = it == shown.minimumHeight; +"${it}p" } } }
            }
            label {
                +" in the quality "
                select { name = "level"; QualityLevel.entries.forEach { option { value = it.name; selected = it == shown.level; +it.label } } }
            }
            br()
            button(type = ButtonType.submit) { disabled = !isLocal; +"Analyse for cleanup" }
        }
        +(if (isLocal) "Reads the videos to find the better versions and lists the subtitles, you confirm before anything is deleted."
        else "Cleanup needs RCLONEDIR to be a local folder, e.g. a mounted library.")
        br(); br()
    }

    /** Starts reading the videos of the duplicates, nothing is deleted. */
    @PostMapping("/analyseDuplicates")
    fun analyseDuplicates(
        @RequestParam(value = "keep", required = false) keep: String? = null,
        @RequestParam(value = "minimum", required = false) minimum: Int? = null,
        @RequestParam(value = "level", required = false) level: String? = null,
    ): ResponseEntity<Void> {
        settings.rcloneDir?.let { localLibrary(it) }?.let { duplicateCleanup.analyse(it, ruleOf(keep, minimum, level)) }
        return redirectToDuplicates()
    }

    /** What the analysis of the library at [root] found, with the button which deletes the worse versions. */
    private fun FlowContent.cleanupPreview(analysis: DuplicateCleanupService.State.Analysed, root: File) {
        fun name(file: File) = file.path.removePrefix(root.path + "/")
        fun levelFor(key: String) = analysis.spaceSaving?.takeIf { it.appliesTo(key) }?.level ?: QualityLevel.SMALL
        +"Analysed ${TIME_FORMAT.format(analysis.finishedAt)}."
        analysis.spaceSaving?.let { rule ->
            +(" The smallest version of at least ${rule.minimumHeight}p in the quality \"${rule.level.label}\" is kept, " +
                (if (rule.includesMovies) "without one the best." else "without one and for movies the best."))
        }
        br()
        if (analysis.groups.isEmpty()) {
            +"No clear cases."
            br()
        } else {
            +"${analysis.groups.size} clear case(s). The audio language is not compared, untick what you want to keep."
            br()
            form(action = "./cleanDuplicates", method = FormMethod.post) {
                onSubmit = CONFIRM_CLEAN_DUPLICATES_SCRIPT
                hiddenInput(name = "id") { value = analysis.id }
                button(type = ButtonType.submit) { +"Delete the worse versions" }
                val warnings = analysis.groups.count { it.warning != null }
                label {
                    +" "
                    checkBoxInput { checked = warnings == 0; onChange = SELECT_ALL_DUPLICATES_SCRIPT }
                    +(" select all" + if (warnings == 0) "" else ", also the $warnings with a ⚠ warning")
                }
                analysis.groups.forEachIndexed { index, group ->
                    p {
                        label {
                            checkBoxInput(name = "group") { value = "$index"; checked = group.warning == null }
                            +" "
                            b { +group.key }
                        }
                        br()
                        group.warning?.let { b { +"⚠ $it" }; br() }
                        group.kept.forEach { kept ->
                            +"KEEP ${name(kept.file)} (${kept.description()})"
                            lowQualityMark(kept, levelFor(group.key))
                            br()
                        }
                        group.remove.forEach { loser ->
                            +"DELETE ${name(loser.file)} (${loser.description()})"
                            lowQualityMark(loser, levelFor(group.key))
                            group.reasons[loser.file]?.let { +" - $it" }
                            br()
                        }
                    }
                }
            }
        }
        val open = analysis.openUnsureGroups()
        h3 { +"Not decided, nothing of these is deleted without your choice [${open.size}]" }
        val marked = DuplicateCleaner.UnsureGroup.markedOddOnes(open)
        open.groupBy { it.work }.forEach { (work, groups) ->
            undecidedWork(analysis.id, work, groups, marked, ::name, levelFor(groups.first().key))
        }
        // the ones deleted by their buttons since are left out
        identicalSubtitles(analysis.id, analysis.openIdenticalSubtitles())
        subtitleDuplicates(analysis.id, analysis.openSubtitles())
    }

    /** The undecided [groups] of a movie or show, with a button for each solution, which solves all of them it fits. */
    private fun FlowContent.undecidedWork(
        id: String, work: String, groups: List<DuplicateCleaner.UnsureGroup>, marked: Map<DuplicateCleaner.UnsureGroup, DuplicateCleaner.Version>,
        name: (File) -> String, level: QualityLevel,
    ) {
        // one of a group which changed since the analysis would be skipped
        val solutions = groups.flatMap { it.solutions }.filter { solution -> (solution.group.kept + solution.group.remove).all { it.file.isFile } }
            .groupBy({ it.label }, { it.group })
        val removedBy = solutions.values.map { those -> those.flatMap { it.remove }.map { it.file }.toSet() }
        block {
            b { +"$work ${name(groups.first().files.first()).split('/').drop(2).firstOrNull().orEmpty()} [${groups.size}]" }
            br()
            solutions.entries.forEachIndexed { index, (label, those) ->
                val files = those.flatMap { it.remove }
                form(action = "./solveDuplicates", method = FormMethod.post) {
                    onSubmit = CONFIRM_SOLVE_DUPLICATES_SCRIPT
                    hiddenInput(name = "id") { value = id }
                    hiddenInput(name = "work") { value = work }
                    hiddenInput(name = "solution") { value = label }
                    button(type = ButtonType.submit) { +"(${index + 1}) $label" }
                    +" %d file(s), %.2f GB".format(Locale.ROOT, files.size, files.sumOf { it.size } / 1024.0 / 1024.0 / 1024.0)
                }
            }
        }
        groups.forEach { group ->
            val odd = marked[group]
            block {
                b { +group.key }
                +": ${group.reason}"
                br()
                group.officialSeconds?.let { +"official runtime: ${DuplicateCleaner.formatDuration(it)}"; br() }
                group.files.filter { it.isFile }.forEach { file ->
                    +name(file)
                    // the runtime shows which file is the odd one, the button deletes it (in a new tab, this page stays)
                    // the button sticks to the last words, a line which is too long must not leave it alone in the next one
                    val version = group.versions.firstOrNull { it.file == file }
                    version?.description()?.let { +" (${it.replace(lastSpacePattern, NBSP)})" }
                    if (odd?.file == file) { +" "; b { +"⚠ differs most from the official runtime, delete this one?" } }
                    removedBy.forEachIndexed { index, files -> if (file in files) { +NBSP; b { +"(${index + 1})" } } }
                    +NBSP
                    deleteFileForm(name(file), target = "_blank")
                    version?.let { lowQualityMark(it, level) }
                    br()
                }
            }
        }
    }

    /** Marks a version whose bitrate is below the [level]: the one of the rule which decided it, else [QualityLevel.SMALL]. */
    private fun FlowContent.lowQualityMark(version: DuplicateCleaner.Version, level: QualityLevel) {
        val bitrates = SpaceSaving.Bitrates.of(version.info, level)?.takeUnless { it.isEnough } ?: return
        +" "
        b { +"⚠ below the quality \"%s\": video %.1f of %.1f Mbit/s".format(Locale.ROOT, level.label.substringBefore(','), bitrates.actual / 1e6, bitrates.needed / 1e6) }
    }

    /** The subtitles with the same content as another one, with the button which deletes all of them. */
    private fun FlowContent.identicalSubtitles(id: String, copies: List<IdenticalSubtitles.Copy>) {
        if (copies.isEmpty()) return
        h3 { +"Identical subtitles [${copies.size}]" }
        +"The text and the timing are the same as in the subtitle which is kept."
        form(action = "./deleteIdenticalSubtitles", method = FormMethod.post) {
            onSubmit = CONFIRM_DELETE_IDENTICAL_SUBTITLES_SCRIPT
            hiddenInput(name = "id") { value = id }
            button(type = ButtonType.submit) { +"Delete the identical subtitles" }
        }
        copies.forEach { copy ->
            p {
                +"KEEP ${copy.sameAs}"
                br()
                +"DELETE ${copy.subtitle}"
            }
        }
    }

    /** Deletes the worse versions of the groups ticked in the preview. */
    @PostMapping("/cleanDuplicates")
    fun cleanDuplicates(
        @RequestParam("id") id: String,
        @RequestParam(value = "group", required = false) selected: List<Int>?,
        authentication: Authentication?,
    ): ResponseEntity<Void> {
        val root = settings.rcloneDir?.takeIf { localLibrary(it) != null } ?: return redirectToDuplicates()
        if (!selected.isNullOrEmpty()) {
            logger.info("cleanup of {} duplicates (admin {})", selected.size, authentication?.name)
            duplicateCleanup.clean(id, selected.toSet()) { forgetListingsOf(root, it) }
        }
        return redirectToDuplicates()
    }

    private fun forgetListingsOf(root: String, groups: List<DuplicateCleaner.DuplicateGroup>) =
        groups.flatMap { it.remove }.forEach { libraryIndex.forgetListingOf(root, it.file.path.removePrefix(File(root).path + "/")) }

    /** Deletes what the [solution] says for all undecided episodes of the show [work]. */
    @PostMapping("/solveDuplicates")
    fun solveDuplicates(
        @RequestParam("id") id: String,
        @RequestParam("work") work: String,
        @RequestParam("solution") solution: String,
        authentication: Authentication?,
    ): ResponseEntity<Void> {
        val root = settings.rcloneDir?.takeIf { localLibrary(it) != null } ?: return redirectToDuplicates()
        logger.info("cleanup of undecided duplicates (admin {})", authentication?.name)
        duplicateCleanup.solve(id, work, solution) { forgetListingsOf(root, it) }
        return redirectToDuplicates()
    }

    /** Deletes or renames the subtitles of another release. */
    @PostMapping("/leftoverSubtitles")
    fun leftoverSubtitles(
        @RequestParam("id") id: String,
        @RequestParam("action") action: LeftoverSubtitles.Action,
        authentication: Authentication?,
    ): ResponseEntity<Void> {
        val root = settings.rcloneDir?.takeIf { localLibrary(it) != null } ?: return redirectToDuplicates()
        logger.info("{} of the subtitles of another release (admin {})", action, authentication?.name)
        duplicateCleanup.changeLeftovers(id, action) { paths -> paths.forEach { libraryIndex.forgetListingOf(root, it) } }
        return redirectToDuplicates()
    }

    /** Deletes the subtitles which the analysis [id] found to be the same as another one. */
    @PostMapping("/deleteIdenticalSubtitles")
    fun deleteIdenticalSubtitles(@RequestParam("id") id: String, authentication: Authentication?): ResponseEntity<Void> {
        val root = settings.rcloneDir?.takeIf { localLibrary(it) != null } ?: return redirectToDuplicates()
        logger.info("cleanup of the identical subtitles (admin {})", authentication?.name)
        duplicateCleanup.deleteIdenticalSubtitles(id) { copies ->
            copies.forEach { libraryIndex.forgetListingOf(root, it.subtitle) }
        }
        return redirectToDuplicates()
    }

    private fun redirectToDuplicates(): ResponseEntity<Void> =
        seeOther("./duplicates")
}
