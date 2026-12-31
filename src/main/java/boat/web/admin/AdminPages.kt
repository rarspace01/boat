package boat.web.admin

import boat.library.LibraryIndex
import kotlinx.html.MAIN
import boat.web.html.Section
import boat.web.html.layoutPage
import kotlinx.html.ButtonType
import kotlinx.html.FlowContent
import kotlinx.html.FormMethod
import kotlinx.html.a
import kotlinx.html.button
import kotlinx.html.form
import kotlinx.html.hiddenInput
import kotlinx.html.onSubmit
import kotlinx.html.style
import kotlinx.html.title
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import java.io.File
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.time.Duration
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

/** What the admin pages share: the page frame, the scripts, the paths in the library and the redirects. */
object AdminPages {
    internal val TIME_FORMAT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm 'UTC'").withZone(ZoneOffset.UTC)

    /** "850 ms", "12.3 s", "4 min 05 s", "1 h 02 min". */
    internal fun durationText(duration: Duration): String {
        val millis = duration.toMillis().coerceAtLeast(0)
        return when {
            millis < 1_000 -> "$millis ms"
            millis < 60_000 -> String.format(java.util.Locale.ROOT, "%.1f s", millis / 1000.0)
            millis < 3_600_000 -> String.format(java.util.Locale.ROOT, "%d min %02d s", millis / 60_000, millis / 1000 % 60)
            else -> String.format(java.util.Locale.ROOT, "%d h %02d min", millis / 3_600_000, millis / 60_000 % 60)
        }
    }

    internal fun urlEncode(value: String) = URLEncoder.encode(value, StandardCharsets.UTF_8)

    // the scripts of the admin pages, allowed by their hashes in boat.SecurityConfiguration.CONTENT_SECURITY_POLICY
    /** On the forced restart of the admin page, a running upload starts again from the beginning. */
    const val CONFIRM_RESTART_NOW_SCRIPT = "return confirm('Restart now? A running upload is cut off and starts again from the beginning.')"
    const val CONFIRM_DELETE_FILE_SCRIPT = "return confirm('Delete this file from the library?')"
    /** Names the folder: the script stays the same for the hash, the path is only data of the form. */
    const val CONFIRM_DELETE_FOLDER_SCRIPT =
        "return confirm('Delete this folder and everything in it from the library?\\n\\n'+this.elements.path.value)"
    const val CONFIRM_DELETE_AND_QUEUE_SCRIPT = "return confirm('Delete this file from the library and queue the title again?')"
    const val CONFIRM_DELETE_UNCLEAR_SUBTITLES_SCRIPT = "return confirm('Delete these subtitles? They have no video of the same name, so Plex and VLC don\\'t use them.')"
    const val CONFIRM_DELETE_UNWANTED_FILES_SCRIPT = "return confirm('Delete all files of the ticked types from the library?')"
    const val CONFIRM_CLEAN_DUPLICATES_SCRIPT = "return confirm('Delete the worse versions of the selected duplicates?')"
    const val CONFIRM_DELETE_IDENTICAL_SUBTITLES_SCRIPT = "return confirm('Delete the subtitles which are the same as another one?')"
    const val CONFIRM_SOLVE_DUPLICATES_SCRIPT = "return confirm('Delete the files marked with the number of this button?')"
    const val CONFIRM_DELETE_LEFTOVER_SUBTITLES_SCRIPT = "return confirm('Delete all subtitles of this list?')"
    const val CONFIRM_RENAME_SCRIPT = "return confirm('Rename the selected files?')"
    const val CONFIRM_RENAME_ALL_SCRIPT = "return confirm('Rename all files of the preview?')"

    /** On the checkbox above the duplicates: ticks or unticks all of them, also those with a warning. */
    const val SELECT_ALL_DUPLICATES_SCRIPT = "for(const box of this.form.querySelectorAll('[name=group]'))box.checked=this.checked"

    /**
     * Shows the progress of the rename run which the hidden element in front of the script carries: the script is
     * always the same, so the Content Security Policy allows it by its hash, the text is only data.
     */
    const val RENAME_PROGRESS_SCRIPT =
        "document.getElementById('progress').textContent=document.currentScript.previousElementSibling.dataset.progress"

    /** The library as a local folder, e.g. a mount, null for an rclone remote like "remote:Library". */
    internal fun localLibrary(root: String): File? = File(root).takeIf { it.isAbsolute && it.isDirectory }

    /**
     * A path below the library root as the file browser takes it, e.g. "Movies/A", without leading or trailing
     * slashes. Null if it would leave the root ("..") or has control characters.
     */
    internal fun normalizeLibraryPath(path: String?): String? {
        val segments = path.orEmpty().split('/').filter { it.isNotEmpty() }
        if (segments.any { it == "." || it == ".." || it.any(Char::isISOControl) }) return null
        return segments.joinToString("/")
    }

    /** The rclone path of [relativePath] in the library at [root], "remote:" and "remote:Library" both work. */
    internal fun remotePath(root: String, relativePath: String): String = when {
        relativePath.isEmpty() -> root
        root.endsWith(":") || root.endsWith("/") -> root + relativePath
        else -> "$root/$relativePath"
    }

    /** The folder above [relativePath], "" for the root. */
    internal fun parentPath(relativePath: String): String = relativePath.substringBeforeLast('/', "")

    internal fun filesLink(relativePath: String): String =
        if (relativePath.isEmpty()) "./files" else "./files?path=" + urlEncode(relativePath)

    /** The button which deletes a file after a confirmation, [target] "_blank" keeps the page it is on. */
    internal fun FlowContent.deleteFileForm(relativePath: String, target: String? = null) {
        form(action = "./deleteFile", method = FormMethod.post) {
            style = "display:inline"
            onSubmit = CONFIRM_DELETE_FILE_SCRIPT
            target?.let { this.target = it }
            hiddenInput(name = "path") { value = relativePath }
            button(type = ButtonType.submit) { title = "delete"; +"🗑" }
        }
    }

    /** The button which deletes a folder with everything in it after a confirmation, [target] "_blank" keeps the page it is on. */
    internal fun FlowContent.deleteFolderForm(relativePath: String, target: String? = null) {
        form(action = "./deleteFolder", method = FormMethod.post) {
            style = "display:inline"
            onSubmit = CONFIRM_DELETE_FOLDER_SCRIPT
            target?.let { this.target = it }
            hiddenInput(name = "path") { value = relativePath }
            button(type = ButtonType.submit) { title = "delete the folder"; +"🗑" }
        }
    }

    /** The folder [relativePath] in the file browser, in a new tab. */
    internal fun FlowContent.folderLink(relativePath: String) {
        a(href = filesLink(relativePath), target = "_blank") { title = "open the folder"; +"📁" }
    }

    /**
     * An admin page, laid out like the other pages with the admin section marked. [base] is the way to `/boat/`: the
     * admin pages are below `/boat/admin/`, only the start page (`/boat/admin`) is next to the others.
     */
    internal fun adminPage(title: String = "Admin", message: String? = null, base: String = "../", content: MAIN.() -> Unit): String =
        layoutPage(title, Section.ADMIN, message, isAdmin = true, base = base, content = content)

    /** An admin page written while it is built, see [adminPage]. */
    internal fun Appendable.adminPage(title: String = "Admin", content: MAIN.() -> Unit) =
        layoutPage(title, Section.ADMIN, isAdmin = true, base = "../", content = content)

    // 303, so reloading the page doesn't send the form again
    internal fun seeOther(location: String): ResponseEntity<Void> =
        ResponseEntity.status(HttpStatus.SEE_OTHER).header(HttpHeaders.LOCATION, location).build()

    /** Back to the admin page, which shows [message]. */
    internal fun redirectToAdmin(message: String): ResponseEntity<Void> = seeOther("../admin?message=" + urlEncode(message))

    /** To the file browser at [relativePath], which shows [message]. */
    internal fun redirectToFiles(relativePath: String, message: String): ResponseEntity<Void> =
        seeOther("./files?" + (if (relativePath.isEmpty()) "" else "path=" + urlEncode(relativePath) + "&") + "message=" + urlEncode(message))

    /** The search shows the existing files of the library from its index, the changed letter folder is listed again when it is asked for. */
    internal fun LibraryIndex.forgetListingOf(root: String, relativePath: String) {
        letterFolderOfPath(root, relativePath)?.let(::forget)
    }
}
