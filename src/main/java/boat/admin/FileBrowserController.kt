package boat.admin

import boat.admin.AdminPages.PAGE
import boat.admin.AdminPages.deleteFileFormHtml
import boat.admin.AdminPages.filesLink
import boat.admin.AdminPages.forgetListingOf
import boat.admin.AdminPages.normalizeLibraryPath
import boat.admin.AdminPages.parentPath
import boat.admin.AdminPages.redirectToFiles
import boat.admin.AdminPages.remotePath
import boat.admin.AdminPages.urlEncode
import boat.config.BoatSettings
import boat.library.CloudFileService
import boat.library.LibraryIndex
import boat.rename.ContentRenamer
import boat.rename.LibraryFolders
import boat.rename.remoteMediaIdPattern
import boat.torrent.TorrentHelper.humanReadableByteCountBinary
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
import java.io.PrintWriter

/**
 * The file browser of the library (`RCLONEDIR`): list a folder, delete a file, identify a file again and rename it,
 * and list what has no TMDB or TVDB id.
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
        internal fun breadcrumbHtml(relativePath: String): String {
            val segments = relativePath.split('/').filter { it.isNotEmpty() }
            val root = if (segments.isEmpty()) "<b>library</b>" else "<a href=\"${filesLink("")}\">library</a>"
            return root + segments.mapIndexed { index, segment ->
                val name = HtmlUtils.htmlEscape(segment)
                if (index == segments.lastIndex) " / <b>$name</b>"
                else " / <a href=\"${HtmlUtils.htmlEscape(filesLink(segments.take(index + 1).joinToString("/")))}\">$name</a>"
            }.joinToString("")
        }

        private fun hasMediaId(path: String) = remoteMediaIdPattern.containsMatchIn(path)

        internal fun fileEntriesHtml(relativePath: String, entries: List<CloudFileService.RemoteEntry>): String {
            if (entries.isEmpty()) return "<i>empty folder</i>"
            return "<table>" + entries.joinToString("") { entry ->
                val childPath = if (relativePath.isEmpty()) entry.name else "$relativePath/${entry.name}"
                val name = HtmlUtils.htmlEscape(entry.name)
                val modified = HtmlUtils.htmlEscape(entry.modTime?.take(16)?.replace('T', ' ') ?: "")
                if (entry.isDirectory) {
                    "<tr><td>📁 <a href=\"${HtmlUtils.htmlEscape(filesLink(childPath))}\">$name/</a></td><td></td><td>$modified</td><td></td></tr>"
                } else {
                    val size = if (entry.size >= 0) humanReadableByteCountBinary(entry.size) else ""
                    "<tr><td>📄 $name</td><td style=\"text-align:right\">$size</td><td>$modified</td><td>" +
                            deleteFileFormHtml(childPath) + " " +
                            """<form method="get" action="./reidentify" style="display:inline">""" +
                            """<input type="hidden" name="path" value="${HtmlUtils.htmlEscape(childPath)}">""" +
                            """<button type="submit" title="reidentify">🔍</button></form></td></tr>"""
                }
            } + "</table>"
        }
    }

    /** The file browser of the library: the folders and files of [path] below `RCLONEDIR`. */
    @GetMapping("/files")
    fun files(
        @RequestParam(value = "path", required = false) path: String?,
        @RequestParam(value = "message", required = false) message: String?,
    ): String {
        val header = PAGE +
                (message?.takeIf { it.isNotBlank() }?.let { "<b>" + HtmlUtils.htmlEscape(it) + "</b><br/>" } ?: "") +
                "<a href=\"../admin\">Back to admin</a>"
        val root = settings.rcloneDir?.takeIf { it.isNotBlank() } ?: return header + "<h3>Library</h3>RCLONEDIR is not set</body>\n</html>\n"
        val relativePath = normalizeLibraryPath(path) ?: return header + "<h3>Library</h3>invalid path</body>\n</html>\n"
        val entries = cloudFileService.listDirectory(remotePath(root, relativePath))
        return header + "<h3>" + breadcrumbHtml(relativePath) + "</h3>" +
                (if (relativePath.isNotEmpty()) "<a href=\"${HtmlUtils.htmlEscape(filesLink(parentPath(relativePath)))}\">⬆ up</a><br/>" else "") +
                (entries?.let { fileEntriesHtml(relativePath, it) } ?: "the folder can't be listed") +
                "</body>\n</html>\n"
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
        output.write(PAGE + "<a href=\"../admin\">Back to admin</a>")
        val root = settings.rcloneDir?.takeIf { it.isNotBlank() }
        if (root == null) {
            output.write("<h3>Missing IDs</h3>RCLONEDIR is not set</body>\n</html>\n")
            return
        }
        if (writeMoviesWithoutId(output, root) && writeSeriesWithoutId(output, root)) {
            output.write("<br/>Done.</body>\n</html>\n")
        }
    }

    /** False if the browser is gone, the rest doesn't have to be listed then. */
    private fun writeMoviesWithoutId(output: PrintWriter, root: String): Boolean {
        val movies = TorrentType.MOVIES.type
        output.write("<h3>Movie files without ID</h3>\n")
        if (output.checkError()) return false
        val entries = cloudFileService.listDirectory(remotePath(root, movies))
        if (entries == null) {
            output.write("$movies can't be listed<br/>\n")
            return true
        }
        var count = 0
        var failed = 0
        fun write(path: String) {
            if (hasMediaId(path)) return
            count++
            output.write(fileWithoutIdHtml(movies, path))
        }
        for (entry in entries) {
            if (!entry.isDirectory) {
                write(entry.name)
                continue
            }
            val files = cloudFileService.listFilesRecursively(remotePath(root, "$movies/${entry.name}"))
            if (files == null) {
                failed++
                output.write("<b>${HtmlUtils.htmlEscape(entry.name)} can't be listed</b><br/>\n")
            } else {
                files.forEach { write("${entry.name}/$it") }
            }
            if (output.checkError()) return false
        }
        output.write("<b>$count file(s)</b>" + (if (failed > 0) ", $failed folder(s) not checked" else "") + "<br/>\n")
        return true
    }

    /** A file with the buttons to identify and to delete it, both open a new tab so the list stays. */
    private fun fileWithoutIdHtml(topFolder: String, path: String): String =
        HtmlUtils.htmlEscape(path) + " <a href=\"./reidentify?path=${urlEncode("$topFolder/$path")}\" " +
                "target=\"_blank\" title=\"reidentify\">🔍</a> " +
                deleteFileFormHtml("$topFolder/$path", target = "_blank") + "<br/>\n"

    /**
     * The show folders are in the letter folders, some directly in the series folder. A file next to them is loose, it
     * belongs to no show.
     */
    private fun writeSeriesWithoutId(output: PrintWriter, root: String): Boolean {
        val series = TorrentType.SERIES_SHOWS.type
        output.write("<h3>Series folders and loose files without ID</h3>\n")
        if (output.checkError()) return false
        val entries = cloudFileService.listDirectory(remotePath(root, series))
        if (entries == null) {
            output.write("$series can't be listed<br/>\n")
            return true
        }
        var folderCount = 0
        var fileCount = 0
        var failed = 0
        fun write(path: String, isDirectory: Boolean) {
            if (hasMediaId(path)) return
            if (isDirectory) {
                folderCount++
                output.write("<a href=\"${HtmlUtils.htmlEscape(filesLink("$series/$path"))}\" target=\"_blank\">" +
                        "${HtmlUtils.htmlEscape(path)}/</a><br/>\n")
            } else {
                fileCount++
                output.write(fileWithoutIdHtml(series, path))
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
                output.write("<b>${HtmlUtils.htmlEscape(entry.name)} can't be listed</b><br/>\n")
            } else {
                shows.forEach { write("${entry.name}/${it.name}", it.isDirectory) }
            }
            if (output.checkError()) return false
        }
        output.write("<b>$folderCount folder(s), $fileCount loose file(s)</b>" + (if (failed > 0) ", $failed letter folder(s) not checked" else "") + "<br/>\n")
        return true
    }

    /** Deletes one file of the library, folders can't be deleted. */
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

    /** Identifies a file of the library again and offers to rename it to the result, nothing changes yet. */
    @GetMapping("/reidentify")
    fun reidentify(@RequestParam("path") path: String): String {
        val header = PAGE + "<a href=\"../admin\">Back to admin</a>"
        val footer = "</body>\n</html>\n"
        val root = settings.rcloneDir?.takeIf { it.isNotBlank() } ?: return header + "<h3>Reidentify</h3>RCLONEDIR is not set" + footer
        val relativePath = normalizeLibraryPath(path)?.takeIf { it.isNotEmpty() } ?: return header + "<h3>Reidentify</h3>invalid path" + footer
        val parent = parentPath(relativePath)
        val back = "<a href=\"${HtmlUtils.htmlEscape(filesLink(parent))}\">Back to the folder</a>"
        val title = "<h3>Reidentify</h3>current: ${HtmlUtils.htmlEscape(relativePath)}<br/>"
        // the other files tell e.g. whether numbered files are episodes
        val entries = cloudFileService.listDirectory(remotePath(root, parent))
            ?: return header + title + "the folder can't be listed<br/>" + back + footer
        if (entries.none { !it.isDirectory && it.name == relativePath.substringAfterLast('/') }) {
            return header + title + "the file doesn't exist<br/>" + back + footer
        }
        val suggestion = contentRenamer.suggestRename(relativePath, entries.filterNot { it.isDirectory }.map { it.name })
        return header + title + suggestionHtml(relativePath, suggestion) + back + footer
    }

    private fun suggestionHtml(relativePath: String, suggestion: ContentRenamer.RenameSuggestion): String {
        val match = suggestion.mediaItem?.let { item ->
            "found: " + HtmlUtils.htmlEscape(item.title) + (item.year?.let { " ($it)" } ?: "") + (item.type?.let { " [$it]" } ?: "") +
                    (item.id?.let { " " + HtmlUtils.htmlEscape(it) } ?: "") +
                    (item.databaseUrl()?.let {
                        " <a href=\"${HtmlUtils.htmlEscape(it)}\" target=\"_blank\" rel=\"noopener noreferrer\">check</a>"
                    } ?: "") + "<br/>"
        } ?: ""
        val target = suggestion.targetPath ?: return match + HtmlUtils.htmlEscape(suggestion.problem ?: "no suggestion") + "<br/>"
        if (target == relativePath) return match + "the file already has the suggested name<br/>"
        return match + (if (suggestion.isUnsure) "<b>unsure, the title differs</b><br/>" else "") +
                "suggested: <b>${HtmlUtils.htmlEscape(target)}</b><br/>" +
                """<form method="post" action="./renameFile">""" +
                """<input type="hidden" name="path" value="${HtmlUtils.htmlEscape(relativePath)}">""" +
                """<input type="hidden" name="target" value="${HtmlUtils.htmlEscape(target)}">""" +
                """<button type="submit">rename</button></form>"""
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
