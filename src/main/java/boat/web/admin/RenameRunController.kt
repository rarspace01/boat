package boat.web.admin

import boat.core.Workers
import boat.web.admin.AdminPages.CONFIRM_RENAME_ALL_SCRIPT
import boat.web.admin.AdminPages.CONFIRM_RENAME_SCRIPT
import boat.web.admin.AdminPages.RENAME_PROGRESS_SCRIPT
import boat.web.admin.AdminPages.adminPage
import boat.web.admin.AdminPages.backToAdmin
import boat.web.admin.AdminPages.TIME_FORMAT
import boat.web.admin.AdminPages.forgetListingOf
import boat.web.admin.AdminPages.localLibrary
import boat.web.admin.AdminPages.seeOther
import boat.core.BoatSettings
import boat.library.LibraryIndex
import boat.rename.ContentRenamer
import boat.rename.RenameRunService
import boat.core.LoggerDelegate
import jakarta.servlet.http.HttpServletResponse
import org.springframework.http.ResponseEntity
import org.springframework.security.core.Authentication
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import kotlinx.html.MAIN
import kotlinx.html.ButtonType
import kotlinx.html.FORM
import kotlinx.html.FlowContent
import kotlinx.html.FormMethod
import kotlinx.html.a
import kotlinx.html.b
import kotlinx.html.br
import kotlinx.html.button
import kotlinx.html.checkBoxInput
import kotlinx.html.form
import kotlinx.html.h3
import kotlinx.html.hiddenInput
import kotlinx.html.i
import kotlinx.html.id
import kotlinx.html.label
import kotlinx.html.meta
import kotlinx.html.onSubmit
import kotlinx.html.p
import kotlinx.html.pre
import kotlinx.html.script
import kotlinx.html.style
import kotlinx.html.unsafe
import kotlinx.html.span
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
        output.adminPage {
            backToAdmin()
            h3 { +"Rename run" }
            val root = settings.rcloneDir?.takeIf { it.isNotBlank() } ?: return@adminPage run { +"RCLONEDIR is not set" }
            val isLocal = localLibrary(root) != null
            val isRunning = renameRun.state is RenameRunService.State.Running
            form(action = "./previewRename", method = FormMethod.post) {
                label { checkBoxInput(name = "checkRenamed") { value = "true" }; +" also check the files which already have an id (slower)" }
                +" "
                label { checkBoxInput(name = "includeTransfer") { value = "true" }; +" also sort the downloads in transfer (more guesses, check them)" }
                +" "
                button(type = ButtonType.submit) { disabled = !isLocal || isRunning; +"Preview" }
            }
            +(if (isLocal) "Identifies the movies and series again, you confirm before anything is renamed."
            else "The rename run needs RCLONEDIR to be a local folder, e.g. a mounted library.")
            br(); br()
            when (val state = renameRun.state) {
                RenameRunService.State.Idle -> +"Nothing previewed yet."
                is RenameRunService.State.Running -> if (state.preview != null) runningPreview(output, state, state.preview) else {
                    meta { httpEquiv = "refresh"; content = "10" }
                    +"${state.task} since ${TIME_FORMAT.format(state.since)}, this page reloads itself."
                }
                is RenameRunService.State.Failed -> +state.message
                is RenameRunService.State.Renamed -> pre { style = "white-space:pre-wrap"; +state.report }
                is RenameRunService.State.Previewed -> {
                    renameAllForm(state)
                    renameForm(state) {
                        summary(state)
                        RenamePreviewWriter(state).writeNew(this)
                        summary(state)
                    }
                }
            }
        }
    }

    /** Writes the files of the running [preview] as it finds them, until it is done or the browser is gone. */
    private fun MAIN.runningPreview(output: PrintWriter, running: RenameRunService.State.Running, preview: RenameRunService.State.Previewed) {
        renameAllForm(preview)
        var end: RenameRunService.State? = null
        renameForm(preview) {
            p { id = "progress"; +"${running.task} since ${TIME_FORMAT.format(running.since)}" }
            val writer = RenamePreviewWriter(preview)
            while (true) {
                writer.writeNew(this)
                val state = renameRun.state
                if (state !is RenameRunService.State.Running || state.preview?.id != preview.id) {
                    // the files found after the last look
                    writer.writeNew(this)
                    progressScript("done, checked ${preview.result.filesChecked} files")
                    if (state is RenameRunService.State.Previewed && state.id == preview.id) summary(preview)
                    end = state
                    return@renameForm
                }
                val folder = preview.result.currentFolder?.path?.removePrefix(preview.libraryFolder.path + "/") ?: ""
                progressScript("${running.task}: checked ${preview.result.filesChecked} files, in $folder (since ${TIME_FORMAT.format(running.since)})")
                output.flush()
                if (output.checkError()) return@renameForm
                Thread.sleep(renameProgressPollMillis)
            }
        }
        when (val state = end) {
            null -> Unit // the browser is gone
            is RenameRunService.State.Previewed if state.id == preview.id -> Unit
            is RenameRunService.State.Failed -> b { +state.message }
            else -> a(href = "./renameRun") { +"reload" }
        }
    }

    // the text is an attribute of a hidden element, the script itself never changes (it is allowed by its hash)
    private fun FlowContent.progressScript(text: String) {
        span { attributes["hidden"] = "hidden"; attributes["data-progress"] = text }
        script { unsafe { raw(RENAME_PROGRESS_SCRIPT) } }
    }

    // "rename all" has a form of its own which only posts the id, its buttons are in the form of the preview
    // (form="renameAll"): a ticked file is one parameter and Tomcat takes no more than 1000
    private fun FlowContent.renameAllForm(preview: RenameRunService.State.Previewed) {
        form(action = "./renameAllFiles", method = FormMethod.post) {
            id = "renameAll"
            onSubmit = CONFIRM_RENAME_ALL_SCRIPT
            hiddenInput(name = "id") { value = preview.id }
        }
    }

    private fun FlowContent.renameForm(preview: RenameRunService.State.Previewed, content: FORM.() -> Unit) {
        form(action = "./renameFiles", method = FormMethod.post) {
            onSubmit = CONFIRM_RENAME_SCRIPT
            hiddenInput(name = "id") { value = preview.id }
            content()
        }
    }

    private fun FlowContent.summary(preview: RenameRunService.State.Previewed) {
        val result = preview.result
        val scope = (if (preview.checkedRenamedFiles) "all files" else "the files without an id") +
                if (preview.includedTransfer) ", transfer included" else ""
        p {
            +("${result.moves.size} file(s) to rename, ${result.collisions.size} not renamed as the target exists, " +
                    "nothing found for ${result.unidentified.size}, checked $scope. Untick what should stay where it is.")
            br()
            if (result.moves.isEmpty()) {
                +"Nothing to rename."
            } else {
                button(type = ButtonType.submit) { +"Rename the selected files" }
                +" "
                button(type = ButtonType.submit) { attributes["form"] = "renameAll"; +"Rename all ${result.moves.size} files" }
            }
        }
        timings(preview)
    }

    /** Where the time of the preview went, see [boat.rename.RenameTimings]. */
    private fun FlowContent.timings(preview: RenameRunService.State.Previewed) {
        val timings = preview.result.timings
        p {
            // the files are identified several at once, added up their times are more than the preview took
            +"Time, added up over the files (${Workers.RENAME_FILES} are identified at once): ${timings.summary()}."
            val slowest = timings.slowestFoldersSummary(preview.libraryFolder)
            if (slowest.isNotEmpty()) {
                br()
                +"Slowest folders: ${slowest.joinToString("; ")}"
            }
        }
    }

    /** Writes the entries of a preview which weren't written yet, in the order they were found within each kind. */
    private class RenamePreviewWriter(private val preview: RenameRunService.State.Previewed) {
        private var moves = 0
        private var collisions = 0
        private var unidentified = 0

        private fun name(file: File) = file.path.removePrefix(preview.libraryFolder.path + "/")

        fun writeNew(output: FlowContent) = with(output) {
            val result = preview.result
            while (moves < result.moves.size) {
                val move = result.moves[moves]
                p {
                    label { checkBoxInput(name = "move") { value = "$moves"; checked = true }; +" ${name(move.source)}" }
                    br()
                    +"→ ${name(move.target)}"
                }
                moves++
            }
            while (collisions < result.collisions.size) {
                val move = result.collisions[collisions++]
                p { +name(move.source); br(); +"→ ${name(move.target)} "; i { +"(not renamed, the target exists)" } }
            }
            while (unidentified < result.unidentified.size) {
                p { +"${name(result.unidentified[unidentified++])} "; i { +"(nothing found)" } }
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
