package boat.web.admin

import boat.core.BoatSettings
import boat.core.LoggerDelegate
import boat.core.Workers
import boat.library.CloudFileService
import boat.library.LibraryIndex
import boat.media.MediaType
import boat.queue.QueueService
import boat.releases.TorrentType
import boat.rename.LibraryBackup
import boat.rename.LibraryBackup.Entry
import boat.transfer.TransferService
import boat.web.admin.AdminPages.adminPage
import boat.web.admin.AdminPages.remotePath
import boat.web.admin.AdminPages.seeOther
import boat.web.admin.AdminPages.urlEncode
import jakarta.servlet.http.HttpServletResponse
import kotlinx.html.ButtonType
import kotlinx.html.FormEncType
import kotlinx.html.FormMethod
import kotlinx.html.MAIN
import kotlinx.html.b
import kotlinx.html.br
import kotlinx.html.button
import kotlinx.html.fileInput
import kotlinx.html.form
import kotlinx.html.h3
import kotlinx.html.hiddenInput
import kotlinx.html.label
import kotlinx.html.li
import kotlinx.html.p
import kotlinx.html.ul
import org.springframework.http.ContentDisposition
import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType as HttpMediaType
import org.springframework.http.ResponseEntity
import org.springframework.security.core.Authentication
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.multipart.MultipartFile
import java.io.PrintWriter
import java.time.LocalDate

/** The backup of the titles of the library as a text file ([LibraryBackup]), and its import into the queue. */
@RestController
@RequestMapping("/boat/admin")
class BackupController(
    private val cloudFileService: CloudFileService,
    private val libraryIndex: LibraryIndex,
    private val queueService: QueueService,
    private val transferService: TransferService,
    private val settings: BoatSettings,
) {
    companion object {
        private val logger by LoggerDelegate()

        private val LIBRARY_TYPES = listOf(TorrentType.MOVIES, TorrentType.SERIES_SHOWS)

        /** As many as [boat.core.Workers.libraryListings] lists at a time, the page shows something after each of them. */
        private const val FOLDERS_PER_STEP = Workers.LIBRARY_LISTINGS

        private const val MAX_UNREADABLE_SHOWN = 20

        private fun countText(entries: List<Entry>): String {
            val (movies, series) = entries.partition { it.type == MediaType.Movie }
            return "${movies.size} movie(s), ${series.size} season(s)"
        }
    }

    @GetMapping("/backup")
    fun backupPage(@RequestParam(value = "message", required = false) message: String? = null): String = adminPage(message = message) {
        h3 { +"Backup" }
        p {
            +("A text file with the titles of the library and their TMDB/TVDB ids, to queue them again if the library is lost: " +
                    "one line for each movie and each series with its seasons. Titles without an id are left out. " +
                    "The library is read for it, which can take some minutes, then the file can be downloaded.")
        }
        form(action = "./exportLibrary", method = FormMethod.get) {
            button(type = ButtonType.submit) { +"read the library" }
        }
        h3 { +"Import a backup" }
        p {
            +("Compares the file with the library, which is listed again for it, and shows what is missing. " +
                    "Nothing is queued before you confirm it. To leave out a title delete its line from the file, or a season from its line.")
        }
        form(action = "./importLibrary", method = FormMethod.post, encType = FormEncType.multipartFormData) {
            label { +"Backup file "; fileInput(name = "file") { accept = ".txt,text/plain"; required = true } }
            +" "
            button(type = ButtonType.submit) { +"check the file" }
        }
    }

    /** The backup as text, written on [date]. */
    private class Export(val text: String, val date: LocalDate)

    /** The backup [exportLibrary] read last, for its download: sent along in a form it could be too big for the proxy. */
    @Volatile
    private var lastExport: Export? = null

    /**
     * Reads the titles of the library and offers them as a download once it is done. The page is written folder by
     * folder, a download which is silent that long would be cut off by a proxy. Every folder is listed and not only the
     * letter folders of the index, and one which can't be listed ends it: a backup is complete or there is none.
     */
    @GetMapping("/exportLibrary")
    fun exportLibrary(response: HttpServletResponse) {
        val output = streamedPage(response)
        output.adminPage {
            h3 { +"Backup" }
            val root = settings.rcloneDir?.takeIf { it.isNotBlank() } ?: return@adminPage run { +"RCLONEDIR is not set" }
            val files = mutableListOf<String>()
            var failed: String? = null
            p(classes = "muted") {
                +"Reading the library "
                failed = listTitles(root, files) {
                    +"·"
                    !output.checkError()
                }
            }
            if (output.checkError()) return@adminPage
            failed?.let { return@adminPage run { +"$it can't be listed, no backup written. Try it again later." } }
            val entries = LibraryBackup.entriesOf(files)
            if (entries.isEmpty()) return@adminPage run { +"The library has no titles with an id, no backup written." }
            val today = LocalDate.now()
            lastExport = Export(LibraryBackup.textOf(entries, today), today)
            logger.info("exported the titles of the library: {}", countText(entries))
            p { b { +"${countText(entries)} of ${entries.filter { it.type == MediaType.Series }.distinctBy { it.mediaId }.size} series" } }
            form(action = "./downloadBackup", method = FormMethod.get) {
                button(type = ButtonType.submit) { +"download the titles" }
            }
        }
    }

    /**
     * Adds the files of the movies and series to [files], relative to the library. [step] is called before each folder
     * and ends it with false. Returns the folder which can't be listed, null if all were.
     */
    private fun listTitles(root: String, files: MutableList<String>, step: () -> Boolean): String? {
        val categories = cloudFileService.listDirectory(root) ?: return "the library"
        for (category in LIBRARY_TYPES.map { it.type }.filter { type -> categories.any { it.isDirectory && it.name == type } }) {
            for (entry in cloudFileService.listDirectory(remotePath(root, category)) ?: return category) {
                val path = "$category/${entry.name}"
                if (!entry.isDirectory) {
                    files += path
                    continue
                }
                if (!step()) return null
                files += cloudFileService.listFilesRecursively(remotePath(root, path))?.map { "$path/$it" } ?: return path
            }
        }
        return null
    }

    /** The backup [exportLibrary] read. */
    @GetMapping("/downloadBackup")
    fun downloadBackup(): ResponseEntity<*> {
        // gone after a restart
        val export = lastExport ?: return seeOther("./backup?message=" + urlEncode("read the library first"))
        return ResponseEntity.ok()
            .contentType(HttpMediaType("text", "plain", Charsets.UTF_8))
            .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment().filename("boat-library-${export.date}.txt").build().toString())
            .body(export.text)
    }

    /** The answer for a page which is written while it is built. */
    private fun streamedPage(response: HttpServletResponse): PrintWriter {
        response.contentType = "text/html;charset=UTF-8"
        // nginx collects an answer before it passes it on unless told otherwise
        response.setHeader("X-Accel-Buffering", "no")
        return response.writer
    }

    /**
     * What the library lacks of a backup, with the buttons to queue it. The letter folders are listed again first: the
     * queue drops what the index has, after a loss that would still be everything. That takes a while, so the page is
     * written meanwhile, a silent connection would be closed by a proxy.
     */
    @PostMapping("/importLibrary")
    fun importLibrary(@RequestParam(value = "file", required = false) file: MultipartFile?, response: HttpServletResponse) {
        val output = streamedPage(response)
        output.adminPage {
            h3 { +"Import a backup" }
            val root = settings.rcloneDir?.takeIf { it.isNotBlank() } ?: return@adminPage run { +"RCLONEDIR is not set" }
            val backup = LibraryBackup.parse(file?.bytes?.toString(Charsets.UTF_8).orEmpty())
            if (backup.entries.isEmpty()) return@adminPage run { +"The file has no titles, is it a backup of boat?" }
            // a missing letter folder counts as empty, a library which isn't mounted would lack every title
            if (cloudFileService.listDirectory(root) == null) return@adminPage run { +"the library can't be listed, nothing was compared" }
            val files = readLibrary(root, output) ?: return@adminPage

            val present = LibraryBackup.entriesOf(files)
            val (there, notThere) = split(backup.entries, present)
            val (pending, missing) = split(notThere, pending())
            ul {
                li { +"in the file: ${countText(backup.entries)}" }
                li { +"in the library already: ${countText(there)}" }
                li { +"queued or downloading already: ${countText(pending)}" }
                li { b { +"missing: ${countText(missing)}" } }
            }
            if (backup.unreadable.isNotEmpty()) {
                p {
                    +"${backup.unreadable.size} line(s) are no titles and are left out:"
                    backup.unreadable.take(MAX_UNREADABLE_SHOWN).forEach { br(); +it.take(200) }
                    if (backup.unreadable.size > MAX_UNREADABLE_SHOWN) { br(); +"…" }
                }
            }
            if (missing.isEmpty()) return@adminPage run { +"Nothing to queue." }
            queueForm(missing)
        }
    }

    /** The files of the movies and series, relative to the library, null if the browser is gone or not all can be listed. */
    private fun MAIN.readLibrary(root: String, output: PrintWriter): List<String>? {
        val folders = libraryIndex.letterFolders(LIBRARY_TYPES).distinct()
        var listed = 0
        p(classes = "muted") {
            +"Reading the library "
            for (step in folders.chunked(FOLDERS_PER_STEP)) {
                if (output.checkError()) break
                listed += libraryIndex.refresh(step)
                +"·"
            }
        }
        if (output.checkError()) return null
        if (listed < folders.size) {
            +"${folders.size - listed} folder(s) of the library can't be listed, nothing was compared. Try it again later."
            return null
        }
        return folders.flatMap { libraryIndex.listing(it).orEmpty() }.map { it.removePrefix("$root/") }
    }

    /** The missing entries go along in the form, as multipart since that doesn't blow up names in other scripts. */
    private fun MAIN.queueForm(missing: List<Entry>) {
        form(action = "./queueBackup", method = FormMethod.post, encType = FormEncType.multipartFormData) {
            hiddenInput(name = "titles") { value = LibraryBackup.textOf(missing, LocalDate.now()) }
            fun choice(type: String, text: String) {
                button(type = ButtonType.submit) { name = "type"; value = type; +text }
                +" "
            }
            choice("", "queue all ${missing.size}")
            val (movies, series) = missing.partition { it.type == MediaType.Movie }
            if (movies.isNotEmpty() && series.isNotEmpty()) {
                choice(MediaType.Movie.name, "only the ${movies.size} movie(s)")
                choice(MediaType.Series.name, "only the ${series.size} season(s)")
            }
        }
    }

    /** Queues the missing titles of the preview, of one [type] if it is given, except what was queued meanwhile. */
    @PostMapping("/queueBackup")
    fun queueBackup(
        @RequestParam(value = "titles", required = false) titles: String?,
        @RequestParam(value = "type", required = false) type: String? = null,
        authentication: Authentication? = null,
    ): ResponseEntity<Void> {
        val chosen = LibraryBackup.parse(titles.orEmpty()).entries.filter { type.isNullOrEmpty() || it.type.name == type }
        val missing = split(chosen, pending()).second
        queueService.addAll(missing.map { it.toMediaItem() })
        val queued = "queued ${countText(missing)}"
        logger.info("{} of a backup (admin {})", queued, authentication?.name)
        return seeOther("./backup?message=" + urlEncode(queued))
    }

    /** What is queued or downloaded because it is missing, single episodes stand for their season. */
    private fun pending(): List<Entry> {
        fun entry(type: MediaType?, id: String?, season: Int?) = if (type == null || id == null) null else Entry(type, id.lowercase(), "", season)
        return queueService.getQueue().filter { it.minimumHeight == null }.mapNotNull { entry(it.type, it.id, it.season) } +
            transferService.getAll().filter { it.upgrade == null && it.transferStatus !in LowQualityController.FAILED }
                .mapNotNull { entry(it.mediaType, it.remoteMediaId, it.season) }
    }

    /** The [entries] which overlap with the [others], and the rest. */
    private fun split(entries: List<Entry>, others: List<Entry>): Pair<List<Entry>, List<Entry>> {
        val byId = others.groupBy { it.mediaId }
        return entries.partition { entry -> byId[entry.mediaId].orEmpty().any(entry::overlaps) }
    }
}
