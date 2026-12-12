package boat.admin

import boat.admin.AdminPages.CONFIRM_CLEAN_DUPLICATES_SCRIPT
import boat.admin.AdminPages.PAGE
import boat.admin.AdminPages.TIME_FORMAT
import boat.admin.AdminPages.deleteFileFormHtml
import boat.admin.AdminPages.filesLink
import boat.admin.AdminPages.forgetListingOf
import boat.admin.AdminPages.localLibrary
import boat.admin.AdminPages.parentPath
import boat.admin.AdminPages.seeOther
import boat.config.BoatSettings
import boat.library.CloudFileService
import boat.library.LibraryIndex
import boat.rename.DuplicateCleaner
import boat.services.DuplicateCleanupService
import boat.torrent.TorrentType
import boat.utilities.LoggerDelegate
import jakarta.servlet.http.HttpServletResponse
import org.springframework.http.ResponseEntity
import org.springframework.security.core.Authentication
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.util.HtmlUtils
import java.io.File

/**
 * The duplicates of the library: list them from the listings of the letter folders, and, if the library is a local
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
    }

    /**
     * Lists the movies and episodes which are there more than once, matched like [DuplicateCleaner] does it, nothing
     * changes. The files come from the cached listings of the letter folders, so the videos aren't read and it doesn't
     * say which version is better. A folder which isn't cached is listed first, so the page is written meanwhile.
     */
    @GetMapping("/duplicates")
    fun duplicates(response: HttpServletResponse) {
        response.contentType = "text/html;charset=UTF-8"
        response.setHeader("X-Accel-Buffering", "no")
        val output = response.writer
        output.write(PAGE + "<a href=\"../admin\">Back to admin</a><h3>Duplicates</h3>")
        val root = settings.rcloneDir?.takeIf { it.isNotBlank() }
        if (root == null) {
            output.write("RCLONEDIR is not set</body>\n</html>\n")
            return
        }
        output.write(cleanupStartHtml(root))
                val files = mutableListOf<String>()
        for (folder in libraryIndex.letterFolders(listOf(TorrentType.MOVIES, TorrentType.SERIES_SHOWS))) {
            if (output.checkError()) return
            val listing = cloudFileService.getFilesInPath(folder)
            if (listing == null) {
                output.write("<b>${HtmlUtils.htmlEscape(folder.removePrefix("$root/"))} can't be listed, not checked</b><br/>\n")
            } else {
                files += listing
            }
            // keeps the connection busy while the folders are listed
            output.write("<!-- listed -->\n")
        }
        val groups = files.distinct()
            .mapNotNull { path -> DuplicateCleaner.duplicateKey(File(path))?.let { key -> key to path } }
            .groupBy({ it.first }, { it.second })
            .filterValues { it.size > 1 }
            .map { (key, paths) -> key to paths.map { it.removePrefix("$root/") }.sorted() }
            .sortedBy { (_, paths) -> paths.first().lowercase() }
        groups.forEach { (key, paths) -> output.write(duplicateGroupHtml(key, paths)) }
        output.write("<br/><b>${groups.size} duplicate(s), ${groups.sumOf { it.second.size }} files</b></body>\n</html>\n")
    }

    private fun duplicateGroupHtml(key: String, paths: List<String>): String {
        val unsure = if (DuplicateCleaner.haveDifferentTitles(paths.map { File(it) })) " (different titles, may not be the same)" else ""
        return "<p><b>${HtmlUtils.htmlEscape(key)}</b>$unsure<br/>" + paths.joinToString("") {
            "${HtmlUtils.htmlEscape(it)} <a href=\"${HtmlUtils.htmlEscape(filesLink(parentPath(it)))}\" " +
                    "target=\"_blank\" title=\"open the folder\">📁</a><br/>"
        } + "</p>\n"
    }

    private fun cleanupStartHtml(root: String): String {
        val isLocal = localLibrary(root) != null
        return """<form method="post" action="./analyseDuplicates">""" +
                """<button type="submit"${if (isLocal) "" else " disabled"}>Analyse for cleanup</button></form>""" +
                (if (isLocal) "Reads the videos to find the better versions, you confirm before anything is deleted."
                else "Cleanup needs RCLONEDIR to be a local folder, e.g. a mounted library.") +
                (if (duplicateCleanup.state == DuplicateCleanupService.State.Idle) "" else " <a href=\"./duplicateCleanup\">Show the last analysis</a>") +
                "<br/><br/>\n"
    }

    /** Starts reading the videos of the duplicates, nothing is deleted. */
    @PostMapping("/analyseDuplicates")
    fun analyseDuplicates(): ResponseEntity<Void> {
        settings.rcloneDir?.let { localLibrary(it) }?.let { duplicateCleanup.analyse(it) }
        return redirectToCleanup()
    }

    /** The progress of the cleanup, its preview with the button which deletes, or what was deleted. */
    @GetMapping("/duplicateCleanup")
    fun duplicateCleanupPage(): String {
        val header = PAGE + "<a href=\"../admin\">Back to admin</a> <a href=\"./duplicates\">Duplicates</a><h3>Duplicate cleanup</h3>"
        val body = when (val state = duplicateCleanup.state) {
            DuplicateCleanupService.State.Idle -> "Nothing analysed yet."
            is DuplicateCleanupService.State.Running -> "<meta http-equiv=\"refresh\" content=\"10\">" +
                    "${state.task} since ${TIME_FORMAT.format(state.since)}, this page reloads itself."
            is DuplicateCleanupService.State.Failed -> HtmlUtils.htmlEscape(state.message)
            is DuplicateCleanupService.State.Cleaned -> "<pre style=\"white-space:pre-wrap\">${HtmlUtils.htmlEscape(state.report)}</pre>"
            is DuplicateCleanupService.State.Analysed -> cleanupPreviewHtml(state)
        }
        return header + body + "</body>\n</html>\n"
    }

    private fun cleanupPreviewHtml(analysis: DuplicateCleanupService.State.Analysed): String {
        val root = settings.rcloneDir?.let { localLibrary(it) }
        fun name(file: File) = HtmlUtils.htmlEscape(root?.let { file.path.removePrefix(it.path + "/") } ?: file.path)
        val groups = analysis.groups.mapIndexed { index, group ->
            "<p><label><input type=\"checkbox\" name=\"group\" value=\"$index\" checked> " +
                    "<b>${HtmlUtils.htmlEscape(group.key)}</b></label><br/>" +
                    "KEEP ${name(group.keep.file)} (${HtmlUtils.htmlEscape(group.keep.description())})<br/>" +
                    group.remove.joinToString("") { loser ->
                        "DELETE ${name(loser.file)} (${HtmlUtils.htmlEscape(loser.description())})" +
                                (group.reasons[loser.file]?.let { " - ${HtmlUtils.htmlEscape(it)}" } ?: "") + "<br/>"
                    } + "</p>\n"
        }.joinToString("")
        val clearCases = if (analysis.groups.isEmpty()) "No clear cases.<br/>\n" else
            "${analysis.groups.size} clear case(s). The audio language is not compared, untick what you want to keep.<br/>" +
                    """<form method="post" action="./cleanDuplicates" onsubmit="$CONFIRM_CLEAN_DUPLICATES_SCRIPT">""" +
                    """<input type="hidden" name="id" value="${analysis.id}">""" +
                    """<button type="submit">Delete the worse versions</button>$groups</form>"""
        val marked = DuplicateCleaner.UnsureGroup.markedOddOnes(analysis.unsureGroups)
        val unsure = analysis.unsureGroups.joinToString("") { group ->
            val odd = marked[group]
            "<p><b>${HtmlUtils.htmlEscape(group.key)}</b>: ${HtmlUtils.htmlEscape(group.reason)}<br/>" +
                    (group.officialSeconds?.let { "official runtime: ${DuplicateCleaner.formatDuration(it)}<br/>" } ?: "") +
                    group.files.joinToString("") { file ->
                        // the runtime shows which file is the odd one, the button deletes it (in a new tab, this page stays)
                        // the button sticks to the last words, a line which is too long must not leave it alone in the next one
                        val description = group.versions.firstOrNull { it.file == file }?.description()
                            ?.let { " (${HtmlUtils.htmlEscape(it).replace(lastSpacePattern, "&nbsp;")})" } ?: ""
                        val delete = root?.let { "&nbsp;" + deleteFileFormHtml(file.path.removePrefix(it.path + "/"), target = "_blank") } ?: ""
                        val mark = if (odd?.file == file) " <b>⚠ differs most from the official runtime, delete this one?</b>" else ""
                        "${name(file)}$description$mark$delete<br/>"
                    } + "</p>\n"
        }
        return clearCases + "<h3>Not decided, nothing of these is deleted [${analysis.unsureGroups.size}]</h3>" + unsure
    }

    /** Deletes the worse versions of the groups ticked in the preview. */
    @PostMapping("/cleanDuplicates")
    fun cleanDuplicates(
        @RequestParam("id") id: String,
        @RequestParam(value = "group", required = false) selected: List<Int>?,
        authentication: Authentication?,
    ): ResponseEntity<Void> {
        val root = settings.rcloneDir?.takeIf { localLibrary(it) != null } ?: return redirectToCleanup()
        if (!selected.isNullOrEmpty()) {
            logger.info("cleanup of {} duplicates (admin {})", selected.size, authentication?.name)
            duplicateCleanup.clean(id, selected.toSet()) { groups ->
                groups.flatMap { it.remove }.forEach { libraryIndex.forgetListingOf(root, it.file.path.removePrefix(File(root).path + "/")) }
            }
        }
        return redirectToCleanup()
    }

    private fun redirectToCleanup(): ResponseEntity<Void> =
        seeOther("./duplicateCleanup")
}
