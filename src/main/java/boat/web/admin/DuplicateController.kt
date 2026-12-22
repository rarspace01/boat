package boat.web.admin

import boat.web.admin.AdminPages.CONFIRM_CLEAN_DUPLICATES_SCRIPT
import boat.web.admin.AdminPages.adminPage
import boat.web.admin.AdminPages.TIME_FORMAT
import boat.web.admin.AdminPages.deleteFileForm
import boat.web.admin.AdminPages.folderLink
import boat.web.admin.AdminPages.forgetListingOf
import boat.web.admin.AdminPages.localLibrary
import boat.web.admin.AdminPages.parentPath
import boat.web.admin.AdminPages.seeOther
import boat.core.BoatSettings
import boat.library.CloudFileService
import boat.library.LibraryIndex
import boat.rename.DuplicateCleaner
import boat.rename.DuplicateCleanupService
import boat.rename.SubtitleDuplicates
import boat.releases.TorrentType
import boat.core.LoggerDelegate
import jakarta.servlet.http.HttpServletResponse
import org.springframework.http.ResponseEntity
import org.springframework.security.core.Authentication
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import boat.web.html.sourceComment
import kotlinx.html.ButtonType
import kotlinx.html.FlowContent
import kotlinx.html.FormMethod
import kotlinx.html.b
import kotlinx.html.br
import kotlinx.html.button
import kotlinx.html.checkBoxInput
import kotlinx.html.form
import kotlinx.html.h3
import kotlinx.html.hiddenInput
import kotlinx.html.label
import kotlinx.html.meta
import kotlinx.html.onSubmit
import kotlinx.html.p
import kotlinx.html.pre
import kotlinx.html.style
import java.io.File
import java.io.PrintWriter

/**
 * The duplicates of the library on one page: list them by the names of the files, and, if the library is a local
 * folder, analyse which versions are worse and delete them after a confirmation.
 */
@RestController
@RequestMapping("/boat/admin")
class DuplicateController(
    private val cloudFileService: CloudFileService,
    private val libraryIndex: LibraryIndex,
    private val duplicateCleanup: DuplicateCleanupService,
    private val settings: BoatSettings,
) {
    companion object {
        private val logger by LoggerDelegate()

        private val lastSpacePattern = " (?=[^ ]*$)".toRegex()
        private const val NBSP = "\u00A0"
    }

    /**
     * The duplicates, each of them once: the analysis of the library if there is one, otherwise the list by the names of
     * the files ([duplicatesByName]). Nothing changes.
     */
    @GetMapping("/duplicates")
    fun duplicates(response: HttpServletResponse) {
        response.contentType = "text/html;charset=UTF-8"
        response.setHeader("X-Accel-Buffering", "no")
        val output = response.writer
        output.adminPage {
            h3 { +"Duplicates" }
            val root = settings.rcloneDir?.takeIf { it.isNotBlank() } ?: return@adminPage run { +"RCLONEDIR is not set" }
            val library = localLibrary(root)
            val state = duplicateCleanup.state
            if (state is DuplicateCleanupService.State.Running) {
                meta { httpEquiv = "refresh"; content = "10" }
                +"${state.task} since ${TIME_FORMAT.format(state.since)}, this page reloads itself."
                return@adminPage
            }
            cleanupStart(library != null)
            // an analysis of another library says nothing about this one
            if (state is DuplicateCleanupService.State.Analysed && library != null && state.libraryFolder == library) {
                cleanupPreview(state, library)
                return@adminPage
            }
            when (state) {
                is DuplicateCleanupService.State.Failed -> p { +state.message }
                is DuplicateCleanupService.State.Cleaned -> pre { style = "white-space:pre-wrap"; +state.report }
                else -> {}
            }
            duplicatesByName(root, output)
        }
    }

    /**
     * Lists the movies and episodes which are there more than once, matched like [DuplicateCleaner] does it. The videos
     * aren't read, so it doesn't say which version is better. Listing the letter folders takes a while, the page is
     * written meanwhile.
     */
    private fun FlowContent.duplicatesByName(root: String, output: PrintWriter) {
        val files = mutableListOf<String>()
        for (folder in libraryIndex.letterFolders(listOf(TorrentType.MOVIES, TorrentType.SERIES_SHOWS))) {
            if (output.checkError()) return
            val listing = cloudFileService.getFilesInPath(folder)
            if (listing == null) {
                b { +"${folder.removePrefix("$root/")} can't be listed, not checked" }
                br()
            } else {
                files += listing
            }
            // keeps the connection busy while the folders are listed
            sourceComment(" listed ")
        }
        val keyed = files.distinct()
            .mapNotNull { path -> DuplicateCleaner.duplicateKey(File(path))?.let { key -> key to path } }
        // a movie there whole and in parts has other keys for them, the parts together are another version
        val groups = (keyed.groupBy({ it.first }, { it.second }).filterValues { it.size > 1 }.toList() +
                DuplicateCleaner.wholeAndInParts(keyed).map { it.key to it.files })
            .map { (key, paths) -> key to paths.map { it.removePrefix("$root/") }.sorted() }
            .sortedBy { (_, paths) -> paths.first().lowercase() }
        groups.forEach { (key, paths) -> duplicateGroup(key, paths) }
        br()
        b { +"${groups.size} duplicate(s), ${groups.sumOf { it.second.size }} files" }
        subtitleDuplicates(SubtitleDuplicates.find(files.distinct().map { it.removePrefix("$root/") }))
    }

    /** The subtitles which are there more than once, to be deleted one by one: their names don't say which one fits. */
    private fun FlowContent.subtitleDuplicates(result: SubtitleDuplicates.Result) {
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
            p {
                b { +"${duplicate.video} (${duplicate.variant.tags.joinToString(", ")})" }
                br()
                duplicate.subtitles.forEach { row(it) }
            }
        }
        if (result.leftovers.isEmpty()) return
        h3 { +"Subtitles of another release [${result.leftovers.size}]" }
        +"The movie or episode is there, but no video next to them has their name, so Plex and VLC don't show them."
        p {
            result.leftovers.forEach { leftover ->
                row(leftover.subtitle, leftover.sameAs?.let { " (the same language as ${it.substringAfterLast('/')})" }.orEmpty())
            }
        }
    }

    private fun FlowContent.duplicateGroup(key: String, paths: List<String>) {
        p {
            b { +key }
            if (DuplicateCleaner.haveDifferentTitles(paths.map { File(it) })) +" (different titles, may not be the same)"
            br()
            paths.forEach { +"$it "; folderLink(parentPath(it)); br() }
        }
    }

    private fun FlowContent.cleanupStart(isLocal: Boolean) {
        form(action = "./analyseDuplicates", method = FormMethod.post) {
            button(type = ButtonType.submit) { disabled = !isLocal; +"Analyse for cleanup" }
        }
        +(if (isLocal) "Reads the videos to find the better versions and lists the subtitles, you confirm before anything is deleted."
        else "Cleanup needs RCLONEDIR to be a local folder, e.g. a mounted library.")
        br(); br()
    }

    /** Starts reading the videos of the duplicates, nothing is deleted. */
    @PostMapping("/analyseDuplicates")
    fun analyseDuplicates(): ResponseEntity<Void> {
        settings.rcloneDir?.let { localLibrary(it) }?.let { duplicateCleanup.analyse(it) }
        return redirectToDuplicates()
    }

    /** What the analysis of the library at [root] found, with the button which deletes the worse versions. */
    private fun FlowContent.cleanupPreview(analysis: DuplicateCleanupService.State.Analysed, root: File) {
        fun name(file: File) = file.path.removePrefix(root.path + "/")
        +"Analysed ${TIME_FORMAT.format(analysis.finishedAt)}."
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
                analysis.groups.forEachIndexed { index, group ->
                    p {
                        label {
                            checkBoxInput(name = "group") { value = "$index"; checked = true }
                            +" "
                            b { +group.key }
                        }
                        br()
                        group.kept.forEach { kept ->
                            +"KEEP ${name(kept.file)} (${kept.description()})"
                            br()
                        }
                        group.remove.forEach { loser ->
                            +("DELETE ${name(loser.file)} (${loser.description()})" + (group.reasons[loser.file]?.let { " - $it" } ?: ""))
                            br()
                        }
                    }
                }
            }
        }
        h3 { +"Not decided, nothing of these is deleted [${analysis.unsureGroups.size}]" }
        val marked = DuplicateCleaner.UnsureGroup.markedOddOnes(analysis.unsureGroups)
        analysis.unsureGroups.forEach { group ->
            val odd = marked[group]
            p {
                b { +group.key }
                +": ${group.reason}"
                br()
                group.officialSeconds?.let { +"official runtime: ${DuplicateCleaner.formatDuration(it)}"; br() }
                group.files.forEach { file ->
                    +name(file)
                    // the runtime shows which file is the odd one, the button deletes it (in a new tab, this page stays)
                    // the button sticks to the last words, a line which is too long must not leave it alone in the next one
                    group.versions.firstOrNull { it.file == file }?.description()?.let { +" (${it.replace(lastSpacePattern, NBSP)})" }
                    if (odd?.file == file) { +" "; b { +"⚠ differs most from the official runtime, delete this one?" } }
                    +NBSP
                    deleteFileForm(name(file), target = "_blank")
                    br()
                }
            }
        }
        // the ones deleted by their buttons since are left out
        subtitleDuplicates(analysis.subtitles.stillThere { File(root, it).isFile })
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
            duplicateCleanup.clean(id, selected.toSet()) { groups ->
                groups.flatMap { it.remove }.forEach { libraryIndex.forgetListingOf(root, it.file.path.removePrefix(File(root).path + "/")) }
            }
        }
        return redirectToDuplicates()
    }

    private fun redirectToDuplicates(): ResponseEntity<Void> =
        seeOther("./duplicates")
}
