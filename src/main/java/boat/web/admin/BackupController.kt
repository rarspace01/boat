package boat.web.admin

import boat.core.BoatSettings
import boat.core.LoggerDelegate
import boat.library.CloudFileService
import boat.rename.LibraryBackup
import boat.web.admin.AdminPages.adminPage
import boat.web.admin.AdminPages.seeOther
import boat.web.admin.AdminPages.urlEncode
import kotlinx.html.ButtonType
import kotlinx.html.FormMethod
import kotlinx.html.button
import kotlinx.html.form
import kotlinx.html.h3
import kotlinx.html.p
import org.springframework.http.ContentDisposition
import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import java.time.LocalDate

/** The backup of the titles of the library as a text file ([LibraryBackup]). */
@RestController
@RequestMapping("/boat/admin")
class BackupController(private val cloudFileService: CloudFileService, private val settings: BoatSettings) {
    companion object {
        private val logger by LoggerDelegate()
    }

    @GetMapping("/backup")
    fun backupPage(@RequestParam(value = "message", required = false) message: String? = null): String = adminPage(message = message) {
        h3 { +"Backup" }
        p {
            +("A text file with the titles of the library and their TMDB/TVDB ids, to queue them again if the library is lost: " +
                    "one line for each movie and each season. Titles without an id are left out. " +
                    "The library is listed for it, which can take some minutes.")
        }
        form(action = "./exportLibrary", method = FormMethod.get) {
            button(type = ButtonType.submit) { +"download the titles" }
        }
    }

    /**
     * The backup as a download. The library is listed for it and not taken from the index, which leaves out a folder it
     * couldn't list: a backup is complete or there is none.
     */
    @GetMapping("/exportLibrary")
    fun exportLibrary(): ResponseEntity<*> {
        fun failed(message: String) = seeOther("./backup?message=" + urlEncode(message))
        val root = settings.rcloneDir?.takeIf { it.isNotBlank() } ?: return failed("RCLONEDIR is not set")
        val files = cloudFileService.listFilesRecursively(root) ?: return failed("the library can't be listed, no backup written")
        val entries = LibraryBackup.entriesOf(files)
        if (entries.isEmpty()) return failed("the library has no titles with an id, no backup written")
        val today = LocalDate.now()
        logger.info("exported the titles of the library, {} entries", entries.size)
        return ResponseEntity.ok()
            .contentType(MediaType("text", "plain", Charsets.UTF_8))
            .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment().filename("boat-library-$today.txt").build().toString())
            .body(LibraryBackup.textOf(entries, today))
    }
}
