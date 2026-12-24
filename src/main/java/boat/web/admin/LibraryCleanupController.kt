package boat.web.admin

import boat.web.admin.AdminPages.CONFIRM_DELETE_AND_QUEUE_SCRIPT
import boat.web.admin.AdminPages.CONFIRM_DELETE_UNCLEAR_SUBTITLES_SCRIPT
import boat.web.admin.AdminPages.CONFIRM_DELETE_UNWANTED_FILES_SCRIPT
import boat.web.admin.AdminPages.adminPage
import boat.web.admin.AdminPages.deleteFileForm
import boat.web.admin.AdminPages.folderLink
import boat.web.admin.AdminPages.forgetListingOf
import boat.web.admin.AdminPages.normalizeLibraryPath
import boat.web.admin.AdminPages.parentPath
import boat.web.admin.AdminPages.redirectToAdmin
import boat.web.admin.AdminPages.redirectToFiles
import boat.web.admin.AdminPages.remotePath
import boat.core.BoatSettings
import boat.media.MediaItem
import boat.media.MediaProxyService
import boat.media.MediaType
import boat.queue.QueueService
import boat.library.CloudFileService
import boat.library.LibraryIndex
import boat.rename.MovieNameParser
import boat.rename.OrphanSubtitles
import boat.rename.UnwantedFiles
import boat.rename.remoteMediaIdPattern
import boat.search.TorrentComparator
import boat.core.LoggerDelegate
import jakarta.servlet.http.HttpServletResponse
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
import kotlinx.html.details
import kotlinx.html.form
import kotlinx.html.h3
import kotlinx.html.h4
import kotlinx.html.hiddenInput
import kotlinx.html.label
import kotlinx.html.onSubmit
import kotlinx.html.p
import kotlinx.html.style
import kotlinx.html.summary
import kotlinx.html.title

/** Cleaning up the library: empty folders, subtitles without a video, files which are no media and files above 40 GB (delete, or delete and queue again). */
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
    fun emptyFoldersPage(): String = adminPage {
        h3 { +"Empty folders" }
        val root = settings.rcloneDir?.takeIf { it.isNotBlank() } ?: return@adminPage run { +"RCLONEDIR is not set" }
        val empty = findEmptyFolders(root) ?: return@adminPage run { +"the library can't be listed" }
        if (empty.isEmpty()) return@adminPage run { +"No empty folders found." }
        form(action = "./deleteEmptyFolders", method = FormMethod.post) {
            button(type = ButtonType.submit) { +"delete ${empty.size} empty folder(s)" }
        }
        p {
            empty.sortedWith(String.CASE_INSENSITIVE_ORDER).forEachIndexed { index, folder ->
                if (index > 0) br()
                +"$folder "
                folderLink(folder)
            }
        }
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

    /** The files of the [MEDIA_FOLDERS], relative to the library, and the folders which can't be listed. */
    private fun listMediaFolders(root: String): Pair<List<String>, List<String>> {
        val files = mutableListOf<String>()
        val failed = mutableListOf<String>()
        MEDIA_FOLDERS.forEach { folder ->
            cloudFileService.listFilesRecursively(remotePath(root, folder))?.let { listing -> files += listing.map { "$folder/$it" } }
                ?: failed.add(folder)
        }
        return files to failed
    }

    /** The orphans of the listed folders and the folders which can't be listed. */
    private fun findOrphanSubtitles(root: String): Pair<List<OrphanSubtitles.Orphan>, List<String>> =
        listMediaFolders(root).let { (files, failed) -> OrphanSubtitles.find(files) to failed }

    /** The files which are neither videos nor subtitles, by their type. Nothing is deleted before the button is pressed. */
    @GetMapping("/unwantedFiles")
    fun unwantedFilesPage(): String = adminPage {
        h3 { +"Unwanted files" }
        val root = settings.rcloneDir?.takeIf { it.isNotBlank() } ?: return@adminPage run { +"RCLONEDIR is not set" }
        val (files, failed) = listMediaFolders(root)
        failed.forEach { b { +"$it can't be listed, not checked" }; br() }
        val unwanted = UnwantedFiles.find(files)
        if (unwanted.isEmpty()) return@adminPage run { +"No unwanted files found." }
        +"What is left of discs, images, texts, archives and the like. Untick the types to keep."
        form(action = "./deleteUnwantedFiles", method = FormMethod.post) {
            onSubmit = CONFIRM_DELETE_UNWANTED_FILES_SCRIPT
            p { button(type = ButtonType.submit) { +"delete the ticked types (${unwanted.size} file(s) in all)" } }
            unwanted.groupBy { it.kind }.toSortedMap().forEach { (kind, filesOfKind) ->
                label {
                    checkBoxInput(name = "kind") { value = kind; checked = true }
                    +" "
                    b { +"$kind [${filesOfKind.size}]" }
                }
                details {
                    // what is deleted is seen before the button is pressed, it can be folded
                    open = true
                    summary { +"files" }
                    filesOfKind.forEach { +it.path; br() }
                }
            }
        }
    }

    /**
     * Deletes the unwanted files of the ticked types ([kinds]), searched again. There can be thousands of them, so the
     * page is written while they are deleted, else a proxy gives up on it. It stops when the browser is gone.
     */
    @PostMapping("/deleteUnwantedFiles")
    fun deleteUnwantedFiles(
        response: HttpServletResponse,
        authentication: Authentication?,
        @RequestParam(value = "kind", required = false) kinds: List<String>? = null,
    ) {
        response.contentType = "text/html;charset=UTF-8"
        // nginx collects an answer before it passes it on unless told otherwise
        response.setHeader("X-Accel-Buffering", "no")
        val output = response.writer
        output.adminPage {
            h3 { +"Deleting unwanted files" }
            val root = settings.rcloneDir?.takeIf { it.isNotBlank() } ?: return@adminPage run { +"RCLONEDIR is not set" }
            if (output.checkError()) return@adminPage
            val (files, unlisted) = listMediaFolders(root)
            unlisted.forEach { b { +"$it can't be listed, not checked" }; br() }
            var deleted = 0
            var failed = 0
            for (file in UnwantedFiles.find(files).filter { it.kind in kinds.orEmpty() }) {
                if (output.checkError()) {
                    logger.info("the browser is gone, stopped after {} deleted unwanted files", deleted)
                    break
                }
                val remote = remotePath(root, file.path)
                val error = cloudFileService.deleteFile(remote)
                if (error == null) {
                    logger.info("deleted the unwanted file [{}] (admin {})", remote, authentication?.name)
                    libraryIndex.forgetListingOf(root, file.path)
                    deleted++
                    +"deleted ${file.path}"
                } else {
                    logger.warn("deleting the unwanted file [{}] failed: {}", remote, error)
                    failed++
                    b { +"could not delete ${file.path}: $error" }
                }
                br()
            }
            b { +("Done, deleted $deleted file(s)" + if (failed > 0) ", $failed failed" else "") }
        }
    }

    /**
     * The subtitles whose movie or episode isn't in the library anymore. Those with a library name or an episode are
     * known to miss their video, the others (e.g. "3_English.srt") are left to be deleted one by one.
     */
    @GetMapping("/orphanSubtitles")
    fun orphanSubtitlesPage(): String = adminPage {
        h3 { +"Subtitles without a video" }
        val root = settings.rcloneDir?.takeIf { it.isNotBlank() } ?: return@adminPage run { +"RCLONEDIR is not set" }
        val (orphans, failed) = findOrphanSubtitles(root)
        failed.forEach { b { +"$it can't be listed, not checked" }; br() }
        if (orphans.isEmpty()) return@adminPage run { +"No subtitles without a video found." }
        fun FlowContent.rows(list: List<OrphanSubtitles.Orphan>) = p {
            list.forEachIndexed { index, orphan ->
                if (index > 0) br()
                +"${orphan.path} "
                folderLink(parentPath(orphan.path))
                +" "
                deleteFileForm(orphan.path, "_blank")
            }
        }
        val (certain, unclear) = orphans.partition { it.certain }
        if (certain.isNotEmpty()) {
            h4 { +"Their movie or episode is gone [${certain.size}]" }
            form(action = "./deleteOrphanSubtitles", method = FormMethod.post) {
                button(type = ButtonType.submit) { +"delete these ${certain.size} subtitle(s)" }
            }
            rows(certain)
        }
        if (unclear.isNotEmpty()) {
            h4 { +"Dead weight, no video of the same name [${unclear.size}]" }
            +("Plex and VLC only use a subtitle which is named like its video, these aren't, so they are never shown. " +
                    "They may still be worth a look before they are deleted.")
            br()
            form(action = "./deleteOrphanSubtitles", method = FormMethod.post) {
                onSubmit = CONFIRM_DELETE_UNCLEAR_SUBTITLES_SCRIPT
                hiddenInput(name = "includeUnclear") { value = "true" }
                button(type = ButtonType.submit) { +"delete these ${unclear.size} subtitle(s)" }
            }
            rows(unclear)
        }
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
    fun largeFilesPage(): String = adminPage {
        val heading = "Files above $HUGE_SIZE_IN_GB GB"
        val root = settings.rcloneDir?.takeIf { it.isNotBlank() } ?: return@adminPage run { h3 { +heading }; +"RCLONEDIR is not set" }
        val files = cloudFileService.listFilesWithSizeRecursively(root) ?: return@adminPage run { h3 { +heading }; +"the library can't be listed" }
        val large = largeFiles(files)
        // the count only once the library is listed, without a listing it isn't known
        h3 { +"$heading [${large.size}]" }
        if (large.isEmpty()) return@adminPage run { +"No files above $HUGE_SIZE_IN_GB GB found." }
        +("Delete and queue deletes the file and queues the title, so the queue looks for another release. " +
                "The buttons open in a new tab, this list stays.")
        br(); br()
        large.forEachIndexed { index, file ->
            if (index > 0) br()
            +("%.1f GB ".format(java.util.Locale.ROOT, file.size / BYTES_PER_GB) + file.path + " ")
            folderLink(parentPath(file.path))
            +" "
            deleteFileForm(file.path, "_blank")
            +" "
            form(action = "./deleteAndQueue", method = FormMethod.post) {
                target = "_blank"
                style = "display:inline"
                onSubmit = CONFIRM_DELETE_AND_QUEUE_SCRIPT
                hiddenInput(name = "path") { value = file.path }
                button(type = ButtonType.submit) { title = "delete and queue"; +"🗑 + queue" }
            }
        }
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
