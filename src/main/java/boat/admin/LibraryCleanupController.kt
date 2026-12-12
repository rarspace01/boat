package boat.admin

import boat.admin.AdminPages.CONFIRM_DELETE_AND_QUEUE_SCRIPT
import boat.admin.AdminPages.CONFIRM_DELETE_UNCLEAR_SUBTITLES_SCRIPT
import boat.admin.AdminPages.PAGE
import boat.admin.AdminPages.deleteFileFormHtml
import boat.admin.AdminPages.filesLink
import boat.admin.AdminPages.forgetListingOf
import boat.admin.AdminPages.normalizeLibraryPath
import boat.admin.AdminPages.parentPath
import boat.admin.AdminPages.redirectToAdmin
import boat.admin.AdminPages.redirectToFiles
import boat.admin.AdminPages.remotePath
import boat.config.BoatSettings
import boat.info.MediaItem
import boat.info.MediaProxyService
import boat.info.MediaType
import boat.info.QueueService
import boat.library.CloudFileService
import boat.library.LibraryIndex
import boat.rename.MovieNameParser
import boat.rename.OrphanSubtitles
import boat.rename.remoteMediaIdPattern
import boat.torrent.TorrentComparator
import boat.utilities.LoggerDelegate
import org.springframework.http.ResponseEntity
import org.springframework.security.core.Authentication
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.util.HtmlUtils

/** Cleaning up the library: empty folders, subtitles without a video and files above 40 GB (delete, or delete and queue again). */
@RestController
@RequestMapping("/boat/admin")
class LibraryCleanupController(
    private val cloudFileService: CloudFileService,
    private val libraryIndex: LibraryIndex,
    private val mediaProxyService: MediaProxyService,
    private val queueService: QueueService,
    private val settings: BoatSettings,
) {
    companion object {
        private val logger by LoggerDelegate()

        /** The category and letter folders ("Movies/A") stay, even when empty, the library expects them. */
        private const val MIN_EMPTY_FOLDER_DEPTH = 3

        /**
         * The folders of [folders] with no file anywhere below them, deepest first so a folder is empty by the time its
         * turn comes once the empty folders in it are gone. Both lists are relative to the library root.
         */
        internal fun emptyFolders(folders: List<String>, files: List<String>): List<String> {
            val foldersWithFiles = HashSet<String>()
            files.forEach { file ->
                var parent = parentPath(file)
                while (parent.isNotEmpty() && foldersWithFiles.add(parent)) parent = parentPath(parent)
            }
            return folders.map { it.trim('/') }.distinct()
                .filter { it.count { c -> c == '/' } + 1 >= MIN_EMPTY_FOLDER_DEPTH && it !in foldersWithFiles }
                .sortedWith(compareByDescending<String> { it.count { c -> c == '/' } }.thenBy(String.CASE_INSENSITIVE_ORDER) { it })
        }

        /** The folders of the library with movies and episodes, what is below the others is not looked at. */
        private val MEDIA_FOLDERS = listOf("Movies", "Series-Shows")

        private const val HUGE_SIZE_IN_GB = (TorrentComparator.HUGE_SIZE_IN_MB / 1024).toInt()
        private const val BYTES_PER_GB = 1024.0 * 1024 * 1024

        /** The files above 40 GB, the largest first. */
        internal fun largeFiles(files: List<CloudFileService.RemoteFile>): List<CloudFileService.RemoteFile> =
            files.filter { it.size > TorrentComparator.HUGE_SIZE_IN_MB * 1024 * 1024 }.sortedByDescending { it.size }
    }

    /** The empty folders of the library, nothing is deleted before the button is pressed. */
    @GetMapping("/emptyFolders")
    fun emptyFoldersPage(): String {
        val header = PAGE + "<a href=\"../admin\">Back to admin</a><h3>Empty folders</h3>"
        val footer = "</body>\n</html>\n"
        val root = settings.rcloneDir?.takeIf { it.isNotBlank() } ?: return header + "RCLONEDIR is not set" + footer
        val empty = findEmptyFolders(root) ?: return header + "the library can't be listed" + footer
        if (empty.isEmpty()) return header + "No empty folders found." + footer
        return header + """<form method="post" action="./deleteEmptyFolders"><button type="submit">delete ${empty.size} empty folder(s)</button></form>""" +
                "<p>" + empty.sortedWith(String.CASE_INSENSITIVE_ORDER).joinToString("<br/>") {
                    HtmlUtils.htmlEscape(it) + " <a href=\"${HtmlUtils.htmlEscape(filesLink(it))}\" target=\"_blank\" title=\"open the folder\">📁</a>"
                } + "</p>" + footer
    }

    private fun findEmptyFolders(root: String): List<String>? {
        val folders = cloudFileService.listDirectoriesRecursively(root) ?: return null
        val files = cloudFileService.listFilesRecursively(root) ?: return null
        return emptyFolders(folders, files)
    }

    /**
     * Deletes the empty folders. They are searched again, not taken from the page, so a folder which got a file since
     * is kept, and the deletion refuses a folder which isn't empty.
     */
    @PostMapping("/deleteEmptyFolders")
    fun deleteEmptyFolders(authentication: Authentication?): ResponseEntity<Void> {
        val root = settings.rcloneDir?.takeIf { it.isNotBlank() } ?: return redirectToAdmin("RCLONEDIR is not set")
        val empty = findEmptyFolders(root) ?: return redirectToAdmin("the library can't be listed, nothing deleted")
        var deleted = 0
        val failed = mutableListOf<String>()
        for (folder in empty) {
            val remote = remotePath(root, folder)
            val error = cloudFileService.deleteEmptyDirectory(remote)
            if (error == null) {
                logger.info("deleted the empty folder [{}] (admin {})", remote, authentication?.name)
                libraryIndex.forgetListingOf(root, folder)
                deleted++
            } else {
                logger.warn("deleting the empty folder [{}] failed: {}", remote, error)
                failed += folder
            }
        }
        return redirectToAdmin("deleted $deleted empty folder(s)" + if (failed.isEmpty()) "" else ", ${failed.size} failed, first: [${failed.first()}]")
    }

    /** The orphans of the listed folders and the folders which can't be listed. */
    private fun findOrphanSubtitles(root: String): Pair<List<OrphanSubtitles.Orphan>, List<String>> {
        val files = mutableListOf<String>()
        val failed = mutableListOf<String>()
        MEDIA_FOLDERS.forEach { folder ->
            cloudFileService.listFilesRecursively(remotePath(root, folder))?.let { listing -> files += listing.map { "$folder/$it" } }
                ?: failed.add(folder)
        }
        return OrphanSubtitles.find(files) to failed
    }

    /**
     * The subtitles whose movie or episode isn't in the library anymore. Those with a library name or an episode are
     * known to miss their video, the others (e.g. "3_English.srt") are left to be deleted one by one.
     */
    @GetMapping("/orphanSubtitles")
    fun orphanSubtitlesPage(): String {
        val header = PAGE + "<a href=\"../admin\">Back to admin</a><h3>Subtitles without a video</h3>"
        val footer = "</body>\n</html>\n"
        val root = settings.rcloneDir?.takeIf { it.isNotBlank() } ?: return header + "RCLONEDIR is not set" + footer
        val (orphans, failed) = findOrphanSubtitles(root)
        val failedHtml = failed.joinToString("") { "<b>${HtmlUtils.htmlEscape(it)} can't be listed, not checked</b><br/>" }
        if (orphans.isEmpty()) return header + failedHtml + "No subtitles without a video found." + footer
        fun rows(list: List<OrphanSubtitles.Orphan>) = list.joinToString("<br/>") {
            HtmlUtils.htmlEscape(it.path) + " <a href=\"${HtmlUtils.htmlEscape(filesLink(parentPath(it.path)))}\" target=\"_blank\" title=\"open the folder\">📁</a> " +
                    deleteFileFormHtml(it.path, "_blank")
        }
        val (certain, unclear) = orphans.partition { it.certain }
        return header + failedHtml +
                (if (certain.isEmpty()) "" else
                    "<h4>Their movie or episode is gone [${certain.size}]</h4>" +
                            """<form method="post" action="./deleteOrphanSubtitles"><button type="submit">delete these ${certain.size} subtitle(s)</button></form><p>""" +
                            rows(certain) + "</p>") +
                (if (unclear.isEmpty()) "" else
                    "<h4>Dead weight, no video of the same name [${unclear.size}]</h4>" +
                            "Plex and VLC only use a subtitle which is named like its video, these aren't, so they are never shown. " +
                            "They may still be worth a look before they are deleted.<br/>" +
                            """<form method="post" action="./deleteOrphanSubtitles" onsubmit="$CONFIRM_DELETE_UNCLEAR_SUBTITLES_SCRIPT">""" +
                            """<input type="hidden" name="includeUnclear" value="true">""" +
                            """<button type="submit">delete these ${unclear.size} subtitle(s)</button></form><p>""" + rows(unclear) + "</p>") +
                footer
    }

    /**
     * Deletes the subtitles whose movie or episode is gone, searched again. The unclear ones, which no video is named
     * like, stay unless [includeUnclear] is set, which has its own button.
     */
    @PostMapping("/deleteOrphanSubtitles")
    fun deleteOrphanSubtitles(
        authentication: Authentication?,
        @RequestParam(value = "includeUnclear", required = false) includeUnclear: Boolean? = null,
    ): ResponseEntity<Void> {
        val root = settings.rcloneDir?.takeIf { it.isNotBlank() } ?: return redirectToAdmin("RCLONEDIR is not set")
        val certain = findOrphanSubtitles(root).first.filter { it.certain != (includeUnclear == true) }
        var deleted = 0
        val failed = mutableListOf<String>()
        for (orphan in certain) {
            val remote = remotePath(root, orphan.path)
            val error = cloudFileService.deleteFile(remote)
            if (error == null) {
                logger.info("deleted the subtitle [{}] without a video (admin {})", remote, authentication?.name)
                libraryIndex.forgetListingOf(root, orphan.path)
                deleted++
            } else {
                logger.warn("deleting the subtitle [{}] failed: {}", remote, error)
                failed += orphan.path
            }
        }
        return redirectToAdmin("deleted $deleted subtitle(s) without a video" + if (failed.isEmpty()) "" else ", ${failed.size} failed, first: [${failed.first()}]")
    }

    /** The files above [TorrentComparator.HUGE_SIZE_IN_MB] (40 GB), largest first, with the buttons to delete them. */
    @GetMapping("/largeFiles")
    fun largeFilesPage(): String {
        val header = PAGE + "<a href=\"../admin\">Back to admin</a><h3>Files above $HUGE_SIZE_IN_GB GB</h3>"
        val footer = "</body>\n</html>\n"
        val root = settings.rcloneDir?.takeIf { it.isNotBlank() } ?: return header + "RCLONEDIR is not set" + footer
        val files = cloudFileService.listFilesWithSizeRecursively(root) ?: return header + "the library can't be listed" + footer
        val large = largeFiles(files)
        if (large.isEmpty()) return header + "No files above $HUGE_SIZE_IN_GB GB found." + footer
        return header + "Delete and queue deletes the file and queues the title, so the queue looks for another release. " +
                "The buttons open in a new tab, this list stays.<br/><br/>" +
                large.joinToString("<br/>") { file ->
                    val path = HtmlUtils.htmlEscape(file.path)
                    "%.1f GB ".format(java.util.Locale.ROOT, file.size / BYTES_PER_GB) + path +
                            " <a href=\"${HtmlUtils.htmlEscape(filesLink(parentPath(file.path)))}\" target=\"_blank\" title=\"open the folder\">📁</a> " +
                            deleteFileFormHtml(file.path, "_blank") +
                            """ <form method="post" action="./deleteAndQueue" style="display:inline" target="_blank" onsubmit="$CONFIRM_DELETE_AND_QUEUE_SCRIPT">""" +
                            """<input type="hidden" name="path" value="$path"><button type="submit" title="delete and queue">🗑 + queue</button></form>"""
                } + footer
    }

    /**
     * Deletes a movie of the library and queues its title, so the queue looks for another release. The title is looked
     * up before anything is deleted: a file which can't be queued stays.
     */
    @PostMapping("/deleteAndQueue")
    fun deleteAndQueue(@RequestParam("path") path: String, authentication: Authentication?): ResponseEntity<Void> {
        val root = settings.rcloneDir?.takeIf { it.isNotBlank() } ?: return redirectToFiles("", "RCLONEDIR is not set")
        val relativePath = normalizeLibraryPath(path)?.takeIf { it.isNotEmpty() } ?: return redirectToFiles("", "invalid path")
        val parent = parentPath(relativePath)
        val mediaItem = movieToQueue(relativePath)
            ?: return redirectToFiles(parent, "could not queue [$relativePath], only movies can be queued, nothing deleted")
        val remote = remotePath(root, relativePath)
        cloudFileService.deleteFile(remote)?.let { error ->
            logger.warn("deleting [{}] failed: {}", remote, error)
            return redirectToFiles(parent, "could not delete [$relativePath]: $error, not queued")
        }
        logger.info("deleted [{}] and queued {} (admin {})", remote, mediaItem, authentication?.name)
        libraryIndex.forgetListingOf(root, relativePath)
        queueService.add(mediaItem)
        return redirectToFiles(parent, "deleted [$relativePath] and queued [${mediaItem.title}${mediaItem.year?.let { " ($it)" } ?: ""}]")
    }

    /** The movie of a file: by the id in its path, otherwise by the title and year of its name. Null for anything but a movie. */
    private fun movieToQueue(relativePath: String): MediaItem? {
        val name = relativePath.substringAfterLast('/').substringBeforeLast('.')
        val remoteId = remoteMediaIdPattern.findAll(relativePath).lastOrNull()?.value
        if (remoteId != null) {
            return mediaProxyService.findByRemoteMediaId(remoteId, name, null)?.takeIf { it.type == MediaType.Movie }
        }
        val (title, year) = MovieNameParser.parseMovieName(name)
        return title.takeIf { it.isNotBlank() }?.let { MediaItem(title = it, year = year, type = MediaType.Movie) }
    }
}
