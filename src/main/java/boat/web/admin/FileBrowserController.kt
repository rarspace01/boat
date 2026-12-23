package boat.web.admin

import boat.web.admin.AdminPages.adminPage
import boat.web.admin.AdminPages.deleteFileForm
import boat.web.admin.AdminPages.deleteSeriesFolderForm
import boat.web.admin.AdminPages.filesLink
import boat.web.admin.AdminPages.forgetListingOf
import boat.web.admin.AdminPages.normalizeLibraryPath
import boat.web.admin.AdminPages.parentPath
import boat.web.admin.AdminPages.redirectToFiles
import boat.web.admin.AdminPages.remotePath
import boat.web.admin.AdminPages.urlEncode
import boat.core.BoatSettings
import boat.library.CloudFileService
import boat.library.LibraryIndex
import boat.rename.ContentRenamer
import boat.rename.LibraryFolders
import boat.rename.remoteMediaIdPattern
import boat.core.Formatting.humanReadableByteCountBinary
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
import kotlinx.html.MAIN
import kotlinx.html.ButtonType
import kotlinx.html.FlowContent
import kotlinx.html.FormMethod
import kotlinx.html.a
import kotlinx.html.b
import kotlinx.html.br
import kotlinx.html.button
import kotlinx.html.form
import kotlinx.html.h3
import kotlinx.html.hiddenInput
import kotlinx.html.i
import kotlinx.html.style
import kotlinx.html.table
import kotlinx.html.td
import kotlinx.html.title
import kotlinx.html.tr
import java.io.File
import java.io.PrintWriter

/**
 * The file browser of the library (`RCLONEDIR`): list a folder, delete a file, identify a file again and rename it,
 * list what has no TMDB or TVDB id and delete the series folders of that list.
 */
@RestController
@RequestMapping("/boat/admin")
class FileBrowserController(
    private val cloudFileService: CloudFileService,
    private val libraryIndex: LibraryIndex,
    private val contentRenamer: ContentRenamer,
    private val settings: BoatSettings,
) {
    companion object {
        private val logger by LoggerDelegate()

        /** Links to the root and every folder above, the current one as plain text. */
        internal fun FlowContent.breadcrumb(relativePath: String) {
            val segments = relativePath.split('/').filter { it.isNotEmpty() }
            if (segments.isEmpty()) b { +"library" } else a(href = filesLink("")) { +"library" }
            segments.forEachIndexed { index, segment ->
                +" / "
                if (index == segments.lastIndex) b { +segment }
                else a(href = filesLink(segments.take(index + 1).joinToString("/"))) { +segment }
            }
        }

        private fun hasMediaId(path: String) = remoteMediaIdPattern.containsMatchIn(path)

        /**
         * Whether [relativePath] is a show folder [missingIds] lists: without an id, in a letter folder of the series or
         * directly in the series folder. Not a letter folder itself, nor a folder of a show.
         */
        internal fun isSeriesFolderWithoutId(relativePath: String): Boolean {
            val segments = relativePath.split('/')
            if (segments.first() != TorrentType.SERIES_SHOWS.type || hasMediaId(relativePath)) return false
            return when (segments.size) {
                2 -> !LibraryFolders.isLibraryGroupFolder(File(segments[1]))
                3 -> LibraryFolders.isLibraryGroupFolder(File(segments[1]))
                else -> false
            }
        }

        internal fun FlowContent.fileEntries(relativePath: String, entries: List<CloudFileService.RemoteEntry>) {
            if (entries.isEmpty()) return i { +"empty folder" }
            table {
                entries.forEach { entry ->
                    val childPath = if (relativePath.isEmpty()) entry.name else "$relativePath/${entry.name}"
                    val modified = entry.modTime?.take(16)?.replace('T', ' ') ?: ""
                    tr {
                        if (entry.isDirectory) {
                            td { +"📁 "; a(href = filesLink(childPath)) { +"${entry.name}/" } }
                            td { }
                            td { +modified }
                            td { }
                        } else {
                            td { +"📄 ${entry.name}" }
                            td { style = "text-align:right"; if (entry.size >= 0) +humanReadableByteCountBinary(entry.size) }
                            td { +modified }
                            td {
                                deleteFileForm(childPath)
                                +" "
                                form(action = "./reidentify", method = FormMethod.get) {
                                    style = "display:inline"
                                    hiddenInput(name = "path") { value = childPath }
                                    button(type = ButtonType.submit) { title = "reidentify"; +"🔍" }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    /** The file browser of the library: the folders and files of [path] below `RCLONEDIR`. */
    @GetMapping("/files")
    fun files(
        @RequestParam(value = "path", required = false) path: String?,
        @RequestParam(value = "message", required = false) message: String?,
    ): String = adminPage {
        message?.takeIf { it.isNotBlank() }?.let { b { +it }; br() }
        val root = settings.rcloneDir?.takeIf { it.isNotBlank() } ?: return@adminPage run { h3 { +"Library" }; +"RCLONEDIR is not set" }
        val relativePath = normalizeLibraryPath(path) ?: return@adminPage run { h3 { +"Library" }; +"invalid path" }
        val entries = cloudFileService.listDirectory(remotePath(root, relativePath))
        h3 { breadcrumb(relativePath) }
        if (relativePath.isNotEmpty()) {
            a(href = filesLink(parentPath(relativePath))) { +"⬆ up" }
            br()
        }
        entries?.let { fileEntries(relativePath, it) } ?: +"the folder can't be listed"
    }

    /**
     * Lists the files of the movies, and the show folders and loose files of the series, without a TMDB or TVDB id,
     * nothing changes. A movie in a folder with an id has one. Listing the whole library takes a while, so the page is written folder by
     * folder, like the preview of a search list.
     */
    @GetMapping("/missingIds")
    fun missingIds(response: HttpServletResponse) {
        response.contentType = "text/html;charset=UTF-8"
        // nginx collects an answer before it passes it on unless told otherwise
        response.setHeader("X-Accel-Buffering", "no")
        val output = response.writer
        output.adminPage {
            val root = settings.rcloneDir?.takeIf { it.isNotBlank() } ?: return@adminPage run { h3 { +"Missing IDs" }; +"RCLONEDIR is not set" }
            if (moviesWithoutId(output, root) && seriesWithoutId(output, root)) {
                br()
                +"Done."
            }
        }
    }

    /** False if the browser is gone, the rest doesn't have to be listed then. */
    private fun MAIN.moviesWithoutId(output: PrintWriter, root: String): Boolean {
        val movies = TorrentType.MOVIES.type
        h3 { +"Movie files without ID" }
        if (output.checkError()) return false
        val entries = cloudFileService.listDirectory(remotePath(root, movies))
        if (entries == null) {
            +"$movies can't be listed"
            br()
            return true
        }
        var count = 0
        var failed = 0
        fun write(path: String) {
            if (hasMediaId(path)) return
            count++
            fileWithoutId(movies, path)
        }
        for (entry in entries) {
            if (!entry.isDirectory) {
                write(entry.name)
                continue
            }
            val files = cloudFileService.listFilesRecursively(remotePath(root, "$movies/${entry.name}"))
            if (files == null) {
                failed++
                b { +"${entry.name} can't be listed" }
                br()
            } else {
                files.forEach { write("${entry.name}/$it") }
            }
            if (output.checkError()) return false
        }
        b { +"$count file(s)" }
        if (failed > 0) +", $failed folder(s) not checked"
        br()
        return true
    }

    /** A file with the buttons to identify and to delete it, both open a new tab so the list stays. */
    private fun FlowContent.fileWithoutId(topFolder: String, path: String) {
        +"$path "
        a(href = "./reidentify?path=${urlEncode("$topFolder/$path")}", target = "_blank") { title = "reidentify"; +"🔍" }
        +" "
        deleteFileForm("$topFolder/$path", target = "_blank")
        br()
    }

    /**
     * The show folders are in the letter folders, some directly in the series folder. A file next to them is loose, it
     * belongs to no show.
     */
    private fun MAIN.seriesWithoutId(output: PrintWriter, root: String): Boolean {
        val series = TorrentType.SERIES_SHOWS.type
        h3 { +"Series folders and loose files without ID" }
        if (output.checkError()) return false
        val entries = cloudFileService.listDirectory(remotePath(root, series))
        if (entries == null) {
            +"$series can't be listed"
            br()
            return true
        }
        var folderCount = 0
        var fileCount = 0
        var failed = 0
        fun write(path: String, isDirectory: Boolean) {
            if (hasMediaId(path)) return
            if (isDirectory) {
                folderCount++
                a(href = filesLink("$series/$path"), target = "_blank") { +"$path/" }
                +" "
                deleteSeriesFolderForm("$series/$path")
                br()
            } else {
                fileCount++
                fileWithoutId(series, path)
            }
        }
        for (entry in entries) {
            if (!entry.isDirectory || !LibraryFolders.isLibraryGroupFolder(File(entry.name))) {
                write(entry.name, entry.isDirectory)
                continue
            }
            val shows = cloudFileService.listDirectory(remotePath(root, "$series/${entry.name}"))
            if (shows == null) {
                failed++
                b { +"${entry.name} can't be listed" }
                br()
            } else {
                shows.forEach { write("${entry.name}/${it.name}", it.isDirectory) }
            }
            if (output.checkError()) return false
        }
        b { +"$folderCount folder(s), $fileCount loose file(s)" }
        if (failed > 0) +", $failed letter folder(s) not checked"
        br()
        return true
    }

    /** Deletes one file of the library, folders are refused, see [deleteSeriesFolder]. */
    @PostMapping("/deleteFile")
    fun deleteFile(@RequestParam("path") path: String, authentication: Authentication?): ResponseEntity<Void> {
        val root = settings.rcloneDir?.takeIf { it.isNotBlank() } ?: return redirectToFiles("", "RCLONEDIR is not set")
        val relativePath = normalizeLibraryPath(path)?.takeIf { it.isNotEmpty() } ?: return redirectToFiles("", "invalid path")
        val parent = parentPath(relativePath)
        val remote = remotePath(root, relativePath)
        cloudFileService.deleteFile(remote)?.let { error ->
            logger.warn("deleting [{}] failed: {}", remote, error)
            return redirectToFiles(parent, "could not delete [$relativePath]: $error")
        }
        logger.info("deleted [{}] (admin {})", remote, authentication?.name)
        libraryIndex.forgetListingOf(root, relativePath)
        return redirectToFiles(parent, "deleted [$relativePath]")
    }

    /**
     * Deletes a show folder without an id with everything in it, as [missingIds] offers it. Any other folder is refused,
     * so a wrong path never takes a letter folder or an identified show with it.
     */
    @PostMapping("/deleteSeriesFolder")
    fun deleteSeriesFolder(@RequestParam("path") path: String, authentication: Authentication?): ResponseEntity<Void> {
        val root = settings.rcloneDir?.takeIf { it.isNotBlank() } ?: return redirectToFiles("", "RCLONEDIR is not set")
        val relativePath = normalizeLibraryPath(path)?.takeIf { it.isNotEmpty() } ?: return redirectToFiles("", "invalid path")
        val parent = parentPath(relativePath)
        if (!isSeriesFolderWithoutId(relativePath)) {
            return redirectToFiles(parent, "could not delete [$relativePath]: only series folders without ID can be deleted")
        }
        val remote = remotePath(root, relativePath)
        val error = cloudFileService.deleteDirectory(remote)
        // a failed deletion may have removed some of the files
        libraryIndex.forgetListingOf(root, relativePath)
        if (error != null) {
            logger.warn("deleting the folder [{}] failed: {}", remote, error)
            return redirectToFiles(parent, "could not delete [$relativePath] completely: $error")
        }
        logger.info("deleted the folder [{}] (admin {})", remote, authentication?.name)
        return redirectToFiles(parent, "deleted the folder [$relativePath]")
    }

    /** Identifies a file of the library again and offers to rename it to the result, nothing changes yet. */
    @GetMapping("/reidentify")
    fun reidentify(@RequestParam("path") path: String): String = adminPage {
        h3 { +"Reidentify" }
        val root = settings.rcloneDir?.takeIf { it.isNotBlank() } ?: return@adminPage run { +"RCLONEDIR is not set" }
        val relativePath = normalizeLibraryPath(path)?.takeIf { it.isNotEmpty() } ?: return@adminPage run { +"invalid path" }
        val parent = parentPath(relativePath)
        +"current: $relativePath"
        br()
        // the other files tell e.g. whether numbered files are episodes
        val entries = cloudFileService.listDirectory(remotePath(root, parent))
        when {
            entries == null -> { +"the folder can't be listed"; br() }
            entries.none { !it.isDirectory && it.name == relativePath.substringAfterLast('/') } -> { +"the file doesn't exist"; br() }
            else -> suggestion(relativePath, contentRenamer.suggestRename(relativePath, entries.filterNot { it.isDirectory }.map { it.name }, File(root, relativePath)))
        }
        a(href = filesLink(parent)) { +"Back to the folder" }
    }

    private fun FlowContent.suggestion(relativePath: String, suggestion: ContentRenamer.RenameSuggestion) {
        suggestion.mediaItem?.let { item ->
            +("found: " + item.title + (item.year?.let { " ($it)" } ?: "") + (item.type?.let { " [$it]" } ?: "") +
                    (item.id?.let { " $it" } ?: ""))
            item.databaseUrl()?.let { +" "; a(href = it, target = "_blank") { rel = "noopener noreferrer"; +"check" } }
            br()
        }
        val target = suggestion.targetPath ?: return run { +(suggestion.problem ?: "no suggestion"); br() }
        if (target == relativePath && suggestion.isExtra) return run { +"taken for an extra of the movie (a sample, trailer, ...), it keeps its name"; br() }
        if (target == relativePath && suggestion.isSubtitleWithoutLanguage) {
            return run { +"neither the name or folder of the subtitle (like \".en.srt\") nor its text tells its language, it keeps its name"; br() }
        }
        if (target == relativePath) return run { +"the file already has the suggested name"; br() }
        if (suggestion.isUnsure) { b { +"unsure, the title differs" }; br() }
        +"suggested: "
        b { +target }
        br()
        form(action = "./renameFile", method = FormMethod.post) {
            hiddenInput(name = "path") { value = relativePath }
            hiddenInput(name = "target") { value = target }
            button(type = ButtonType.submit) { +"rename" }
        }
    }

    /** Moves one file of the library to [target], an existing file is never overwritten. */
    @PostMapping("/renameFile")
    fun renameFile(
        @RequestParam("path") path: String,
        @RequestParam("target") target: String,
        authentication: Authentication?,
    ): ResponseEntity<Void> {
        val root = settings.rcloneDir?.takeIf { it.isNotBlank() } ?: return redirectToFiles("", "RCLONEDIR is not set")
        val relativePath = normalizeLibraryPath(path)?.takeIf { it.isNotEmpty() } ?: return redirectToFiles("", "invalid path")
        val targetPath = normalizeLibraryPath(target)?.takeIf { it.isNotEmpty() } ?: return redirectToFiles("", "invalid path")
        val parent = parentPath(relativePath)
        fun failed(reason: String) = redirectToFiles(parent, "could not rename [$relativePath]: $reason")
        if (targetPath == relativePath) return failed("it already has this name")
        val source = remotePath(root, relativePath)
        val destination = remotePath(root, targetPath)
        when (cloudFileService.exists(destination)) {
            true -> return failed("[$targetPath] already exists")
            null -> return failed("can't check whether [$targetPath] exists")
            false -> Unit
        }
        cloudFileService.moveFile(source, destination)?.let { error ->
            logger.warn("renaming [{}] to [{}] failed: {}", source, destination, error)
            return failed(error)
        }
        logger.info("renamed [{}] to [{}] (admin {})", source, destination, authentication?.name)
        libraryIndex.forgetListingOf(root, relativePath)
        libraryIndex.forgetListingOf(root, targetPath)
        return redirectToFiles(parentPath(targetPath), "renamed [$relativePath] to [$targetPath]")
    }
}
