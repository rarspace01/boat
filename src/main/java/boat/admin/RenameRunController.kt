package boat.admin

import boat.admin.AdminPages.CONFIRM_RENAME_ALL_SCRIPT
import boat.admin.AdminPages.CONFIRM_RENAME_SCRIPT
import boat.admin.AdminPages.PAGE
import boat.admin.AdminPages.TIME_FORMAT
import boat.admin.AdminPages.forgetListingOf
import boat.admin.AdminPages.localLibrary
import boat.admin.AdminPages.seeOther
import boat.config.BoatSettings
import boat.library.LibraryIndex
import boat.rename.ContentRenamer
import boat.services.RenameRunService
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
import java.io.PrintWriter

/** The rename run of a local library: a preview of what would be renamed, then the rename of the files ticked in it. */
@RestController
@RequestMapping("/boat/admin")
class RenameRunController(
    private val libraryIndex: LibraryIndex,
    private val renameRun: RenameRunService,
    private val settings: BoatSettings,
) {
    companion object {
        private val logger by LoggerDelegate()
    }

    /** How often the page of a running preview looks for the files found meanwhile. */
    internal var renameProgressPollMillis: Long = 1000

    /**
     * The rename run: the button which starts its preview, the preview with the button which renames, or what was
     * renamed. A running preview is written file by file as it finds them, like the preview of a search list, the button
     * which renames comes when it is done.
     */
    @GetMapping("/renameRun")
    fun renameRunPage(response: HttpServletResponse) {
        response.contentType = "text/html;charset=UTF-8"
        // nginx collects an answer before it passes it on unless told otherwise
        response.setHeader("X-Accel-Buffering", "no")
        val output = response.writer
        output.write(PAGE + "<a href=\"../admin\">Back to admin</a><h3>Rename run</h3>")
        val root = settings.rcloneDir?.takeIf { it.isNotBlank() }
        if (root == null) {
            output.write("RCLONEDIR is not set</body>\n</html>\n")
            return
        }
        val isLocal = localLibrary(root) != null
        val isRunning = renameRun.state is RenameRunService.State.Running
        output.write(
            """<form method="post" action="./previewRename">""" +
                    """<label><input type="checkbox" name="checkRenamed" value="true"> also check the files which already have an id (slower)</label> """ +
                    """<label><input type="checkbox" name="includeTransfer" value="true"> also sort the downloads in transfer (more guesses, check them)</label> """ +
                    """<button type="submit"${if (isLocal && !isRunning) "" else " disabled"}>Preview</button></form>""" +
                    (if (isLocal) "Identifies the movies and series again, you confirm before anything is renamed."
                    else "The rename run needs RCLONEDIR to be a local folder, e.g. a mounted library.") + "<br/><br/>\n"
        )
        when (val state = renameRun.state) {
            RenameRunService.State.Idle -> output.write("Nothing previewed yet.")
            is RenameRunService.State.Running -> if (state.preview != null) writeRunningPreview(output, state, state.preview) else output.write(
                "<meta http-equiv=\"refresh\" content=\"10\">${state.task} since ${TIME_FORMAT.format(state.since)}, this page reloads itself."
            )
            is RenameRunService.State.Failed -> output.write(HtmlUtils.htmlEscape(state.message))
            is RenameRunService.State.Renamed -> output.write("<pre style=\"white-space:pre-wrap\">${HtmlUtils.htmlEscape(state.report)}</pre>")
            is RenameRunService.State.Previewed -> {
                output.write(renamePreviewStartHtml(state) + renamePreviewSummaryHtml(state))
                RenamePreviewWriter(state).writeNew(output)
                output.write(renamePreviewSummaryHtml(state) + "</form>")
            }
        }
        output.write("</body>\n</html>\n")
    }

    /** Writes the files of the running [preview] as it finds them, until it is done or the browser is gone. */
    private fun writeRunningPreview(output: PrintWriter, running: RenameRunService.State.Running, preview: RenameRunService.State.Previewed) {
        output.write(renamePreviewStartHtml(preview))
        output.write("<p id=\"progress\">${running.task} since ${TIME_FORMAT.format(running.since)}</p>\n")
        val writer = RenamePreviewWriter(preview)
        while (true) {
            writer.writeNew(output)
            val state = renameRun.state
            if (state !is RenameRunService.State.Running || state.preview?.id != preview.id) {
                // the files found after the last look
                writer.writeNew(output)
                output.write(progressScript("done, checked ${preview.result.filesChecked} files"))
                when {
                    state is RenameRunService.State.Previewed && state.id == preview.id -> output.write(renamePreviewSummaryHtml(preview) + "</form>")
                    state is RenameRunService.State.Failed -> output.write("</form><b>${HtmlUtils.htmlEscape(state.message)}</b>")
                    else -> output.write("</form><a href=\"./renameRun\">reload</a>")
                }
                return
            }
            val folder = preview.result.currentFolder?.path?.removePrefix(preview.libraryFolder.path + "/") ?: ""
            output.write(progressScript("${running.task}: checked ${preview.result.filesChecked} files, in $folder (since ${TIME_FORMAT.format(running.since)})"))
            output.flush()
            if (output.checkError()) return
            Thread.sleep(renameProgressPollMillis)
        }
    }

    private fun progressScript(text: String): String =
        "<script>document.getElementById('progress').textContent=${org.springframework.web.util.JavaScriptUtils.javaScriptEscape(text).let { "'$it'" }}</script>\n"

    // "rename all" has a form of its own which only posts the id, its buttons are in the form of the preview
    // (form="renameAll"): a ticked file is one parameter and Tomcat takes no more than 1000
    private fun renamePreviewStartHtml(preview: RenameRunService.State.Previewed): String =
        """<form id="renameAll" method="post" action="./renameAllFiles" onsubmit="$CONFIRM_RENAME_ALL_SCRIPT">""" +
                """<input type="hidden" name="id" value="${preview.id}"></form>""" + "\n" +
                """<form method="post" action="./renameFiles" onsubmit="$CONFIRM_RENAME_SCRIPT">""" +
                """<input type="hidden" name="id" value="${preview.id}">""" + "\n"

    private fun renamePreviewSummaryHtml(preview: RenameRunService.State.Previewed): String {
        val result = preview.result
        val scope = (if (preview.checkedRenamedFiles) "all files" else "the files without an id") +
                if (preview.includedTransfer) ", transfer included" else ""
        return "<p>${result.moves.size} file(s) to rename, ${result.collisions.size} not renamed as the target exists, " +
                "nothing found for ${result.unidentified.size}, checked $scope. Untick what should stay where it is.<br/>" +
                (if (result.moves.isEmpty()) "Nothing to rename."
                else """<button type="submit">Rename the selected files</button> <button type="submit" form="renameAll">Rename all ${result.moves.size} files</button>""") + "</p>\n"
    }

    /** Writes the entries of a preview which weren't written yet, in the order they were found within each kind. */
    private class RenamePreviewWriter(private val preview: RenameRunService.State.Previewed) {
        private var moves = 0
        private var collisions = 0
        private var unidentified = 0

        private fun name(file: File) = HtmlUtils.htmlEscape(file.path.removePrefix(preview.libraryFolder.path + "/"))

        fun writeNew(output: PrintWriter) {
            val result = preview.result
            while (moves < result.moves.size) {
                val move = result.moves[moves]
                output.write(
                    "<p><label><input type=\"checkbox\" name=\"move\" value=\"$moves\" checked> ${name(move.source)}</label><br/>" +
                            "&rarr; ${name(move.target)}</p>\n"
                )
                moves++
            }
            while (collisions < result.collisions.size) {
                val move = result.collisions[collisions++]
                output.write("<p>${name(move.source)}<br/>&rarr; ${name(move.target)} <i>(not renamed, the target exists)</i></p>\n")
            }
            while (unidentified < result.unidentified.size) {
                output.write("<p>${name(result.unidentified[unidentified++])} <i>(nothing found)</i></p>\n")
            }
        }
    }

    /** Starts the preview of the rename run, nothing is renamed. */
    @PostMapping("/previewRename")
    fun previewRename(
        @RequestParam(value = "checkRenamed", required = false) checkRenamed: Boolean?,
        @RequestParam(value = "includeTransfer", required = false) includeTransfer: Boolean? = null,
    ): ResponseEntity<Void> {
        settings.rcloneDir?.let { localLibrary(it) }?.let { renameRun.preview(it, checkRenamed == true, includeTransfer == true) }
        return redirectToRenameRun()
    }

    /** Renames the files ticked in the preview. */
    @PostMapping("/renameFiles")
    fun renameFiles(
        @RequestParam("id") id: String,
        @RequestParam(value = "move", required = false) selected: List<Int>?,
        authentication: Authentication?,
    ): ResponseEntity<Void> {
        val root = settings.rcloneDir?.takeIf { localLibrary(it) != null } ?: return redirectToRenameRun()
        if (!selected.isNullOrEmpty()) {
            logger.info("rename run of {} files (admin {})", selected.size, authentication?.name)
            renameRun.rename(id, selected.toSet(), forgetCachedListings(root))
        }
        return redirectToRenameRun()
    }

    /** Renames all files of the preview, without posting each of them like [renameFiles]. */
    @PostMapping("/renameAllFiles")
    fun renameAllFiles(@RequestParam("id") id: String, authentication: Authentication?): ResponseEntity<Void> {
        val root = settings.rcloneDir?.takeIf { localLibrary(it) != null } ?: return redirectToRenameRun()
        logger.info("rename run of all files (admin {})", authentication?.name)
        renameRun.renameAll(id, forgetCachedListings(root))
        return redirectToRenameRun()
    }

    private fun forgetCachedListings(root: String): (List<ContentRenamer.Move>) -> Unit {
        val libraryPath = File(root).path + "/"
        return { moves ->
            moves.forEach { move ->
                libraryIndex.forgetListingOf(root, move.source.path.removePrefix(libraryPath))
                libraryIndex.forgetListingOf(root, move.target.path.removePrefix(libraryPath))
            }
        }
    }

    private fun redirectToRenameRun(): ResponseEntity<Void> =
        seeOther("./renameRun")
}
