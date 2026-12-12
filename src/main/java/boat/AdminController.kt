package boat

import boat.info.CloudFileService
import boat.info.CloudService
import boat.info.MediaItem
import boat.info.MediaType
import boat.info.QueueService
import boat.rename.MovieNameParser
import boat.rename.OrphanSubtitles
import boat.torrent.TorrentComparator
import boat.info.MediaProxyService
import boat.model.User
import boat.rename.DuplicateCleaner
import boat.rename.LibraryFolders
import boat.rename.remoteMediaIdPattern
import boat.repositories.UserRepository
import boat.security.CachedAuthenticationProvider
import boat.services.DuplicateCleanupService
import boat.services.RenameRunService
import boat.torrent.TorrentSearchEngineService
import boat.torrent.TorrentHelper.humanReadableByteCountBinary
import boat.torrent.TorrentType
import boat.utilities.LoggerDelegate
import boat.utilities.PropertiesHelper
import jakarta.servlet.http.HttpServletResponse
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.cache.CacheManager
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.security.core.Authentication
import org.springframework.security.crypto.password.PasswordEncoder
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.util.HtmlUtils
import java.io.File
import java.io.PrintWriter
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import boat.rename.ContentRenamer

/**
 * Administration of boat, only for users with the role ADMIN (see [SecurityConfiguration]): add users, reset passwords,
 * clear the media cache, delete empty folders, browse the library (`RCLONEDIR`) to delete files or identify and rename them again, and list
 * duplicates and what has no TMDB or TVDB id. Duplicates can be cleaned up and the whole library renamed again if the
 * library is a local folder.
 */
@RestController
@RequestMapping("/boat/admin")
class AdminController internal constructor(
    private val userRepository: UserRepository,
    private val passwordEncoder: PasswordEncoder,
    private val cachedAuthenticationProvider: CachedAuthenticationProvider,
    private val mediaProxyService: MediaProxyService,
    private val cloudFileService: CloudFileService,
    private val cacheManager: CacheManager?,
    private val torrentSearchEngineService: TorrentSearchEngineService,
    private val contentRenamer: ContentRenamer,
    private val cloudService: CloudService,
    private val duplicateCleanup: DuplicateCleanupService,
    private val renameRun: RenameRunService,
    private val queueService: QueueService,
    /** The rclone path of the library, e.g. `remote:Library`. */
    private val libraryRoot: () -> String?,
) {
    @Autowired
    constructor(
        userRepository: UserRepository,
        passwordEncoder: PasswordEncoder,
        cachedAuthenticationProvider: CachedAuthenticationProvider,
        mediaProxyService: MediaProxyService,
        cloudFileService: CloudFileService,
        cacheManager: CacheManager,
        torrentSearchEngineService: TorrentSearchEngineService,
        contentRenamer: ContentRenamer,
        cloudService: CloudService,
        duplicateCleanup: DuplicateCleanupService,
        renameRun: RenameRunService,
        queueService: QueueService,
    ) : this(
        userRepository, passwordEncoder, cachedAuthenticationProvider, mediaProxyService, cloudFileService, cacheManager,
        torrentSearchEngineService, contentRenamer, cloudService, duplicateCleanup, renameRun, queueService,
        { PropertiesHelper.getProperty(CloudService.RCLONE_DIR) },
    )

    companion object {
        private val logger by LoggerDelegate()
        const val ADMIN_ROLE = "ADMIN"
        const val MIN_PASSWORD_LENGTH = 8
        // no ':' (separator of the htpasswd file) and no whitespace
        private val USERNAME_PATTERN = Regex("[A-Za-z0-9._@-]{1,64}")

        fun isAdmin(authentication: Authentication?): Boolean =
            authentication?.authorities?.any { it.authority == "ROLE_$ADMIN_ROLE" } == true

        private val LAST_LOGIN_FORMAT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm 'UTC'").withZone(ZoneOffset.UTC)

        /** Null until the user logged in the first time after the last login was introduced. */
        internal fun lastLoginText(lastLogin: Instant?): String = lastLogin?.let { LAST_LOGIN_FORMAT.format(it) } ?: "unknown"

        internal fun cacheStatisticsHtml(stats: MediaProxyService.CacheStatistics): String =
            "entries: ${stats.entries} of ${stats.maxEntries} (${stats.expiredEntries} expired)<br/>" +
                    "media items: ${stats.items}<br/>" +
                    "oldest entry: ${stats.oldestCachedAt?.let { LAST_LOGIN_FORMAT.format(Instant.ofEpochMilli(it)) } ?: "none"}<br/>"

        /**
         * When the search cache (the listings of the letter folders of the library) was built last and how long that took,
         * and since when a build is running.
         */
        internal fun searchCacheHtml(last: CloudFileService.CacheBuild?, runningSince: Instant?, now: Instant): String =
            (last?.let {
                "last build: ${LAST_LOGIN_FORMAT.format(it.finishedAt)}, took ${durationText(it.duration)} for ${it.folders} folders" +
                        (if (it.folders > 0) " (${durationText(it.duration.dividedBy(it.folders.toLong()))} per folder)" else "") + "<br/>"
            } ?: "not built yet since the start<br/>") +
                    (runningSince?.let { "building since ${LAST_LOGIN_FORMAT.format(it)} (${durationText(Duration.between(it, now))})<br/>" } ?: "")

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

        internal fun userStatisticsHtml(users: List<User>, now: Instant): String {
            fun loggedInWithin(days: Long) = users.count { user -> user.lastLogin?.let { it >= now.minus(Duration.ofDays(days)) } == true }
            return "admins: ${users.count { ADMIN_ROLE in it.roles }}<br/>" +
                    "logged in within 24 hours: ${loggedInWithin(1)}, 7 days: ${loggedInWithin(7)}, 30 days: ${loggedInWithin(30)}<br/>" +
                    "no login known: ${users.count { it.lastLogin == null }}<br/>"
        }

        internal fun searchEngineTimesHtml(times: TorrentSearchEngineService.ResponseTimes?): String {
            if (times == null) return "not measured yet<br/>"
            return "checked: ${LAST_LOGIN_FORMAT.format(times.measuredAt)}<br/>" +
                    times.engines.joinToString("") { "${HtmlUtils.htmlEscape(it.engine)}: ${it.millis} ms<br/>" }
        }

        private fun urlEncode(value: String) = URLEncoder.encode(value, StandardCharsets.UTF_8)

        /** The only script of the file browser, allowed by its hash in [SecurityConfiguration.CONTENT_SECURITY_POLICY]. */
        const val CONFIRM_DELETE_FILE_SCRIPT = "return confirm('Delete this file from the library?')"

        const val CONFIRM_DELETE_AND_QUEUE_SCRIPT = "return confirm('Delete this file from the library and queue the title again?')"
        const val CONFIRM_DELETE_UNCLEAR_SUBTITLES_SCRIPT = "return confirm('Delete these subtitles? They have no video of the same name, so Plex and VLC don\\'t use them.')"
        const val CONFIRM_CLEAN_DUPLICATES_SCRIPT = "return confirm('Delete the worse versions of the selected duplicates?')"
        const val CONFIRM_RENAME_SCRIPT = "return confirm('Rename the selected files?')"
        const val CONFIRM_RENAME_ALL_SCRIPT = "return confirm('Rename all files of the preview?')"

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

        /** The folder above [relativePath], "" for the root. */
        internal fun parentPath(relativePath: String): String = relativePath.substringBeforeLast('/', "")

        internal fun filesLink(relativePath: String): String =
            if (relativePath.isEmpty()) "./files" else "./files?path=" + urlEncode(relativePath)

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

        private val lastSpacePattern = " (?=[^ ]*$)".toRegex()

        /** The button which deletes a file after a confirmation, [target] "_blank" keeps the page it is on. */
        private fun deleteFileFormHtml(relativePath: String, target: String? = null): String =
            """<form method="post" action="./deleteFile" style="display:inline" onsubmit="$CONFIRM_DELETE_FILE_SCRIPT"""" +
                    (target?.let { """ target="$it"""" } ?: "") + ">" +
                    """<input type="hidden" name="path" value="${HtmlUtils.htmlEscape(relativePath)}">""" +
                    """<button type="submit" title="delete">🗑</button></form>"""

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

    private val page = """<!DOCTYPE html>
<html>
<head>
<meta name="viewport" content="width=device-width, initial-scale=1">
<style>
    body { font-size: 1.5em; overflow-wrap: break-word; word-wrap: break-word; }
    input[type="text"], input[type="password"] { font-size: 1em; box-sizing: border-box; }
    @media (min-width: 800px) { body { font-size: 1em; } }
</style>
</head>
<body>
"""

    @GetMapping("")
    fun admin(@RequestParam(value = "message", required = false) message: String?): String {
        val users = userRepository.findAll().sortedBy { it.username }
        return page +
                (message?.takeIf { it.isNotBlank() }?.let { "<b>" + HtmlUtils.htmlEscape(it) + "</b><br/>" } ?: "") +
                "<a href=\"./info\">Back to info</a> <a href=\"./admin/files\">Browse library</a>" +
                " <a href=\"./admin/missingIds\">Check for missing IDs</a>" +
                " <a href=\"./admin/duplicates\">Check for duplicates</a>" +
                " <a href=\"./admin/renameRun\">Rename run</a>" +
                " <a href=\"./admin/emptyFolders\">Empty folders</a>" +
                " <a href=\"./admin/largeFiles\">Large files</a>" +
                " <a href=\"./admin/orphanSubtitles\">Orphan subtitles</a>" +
                "<h3>Add user</h3>" +
                """<form method="post" action="./admin/addUser">""" +
                """<input type="text" name="username" placeholder="username" required maxlength="64"> """ +
                """<input type="password" name="password" placeholder="password" required minlength="$MIN_PASSWORD_LENGTH" autocomplete="new-password"> """ +
                """<button type="submit">add</button></form>""" +
                "<h3>Reset password</h3>" +
                """<form method="post" action="./admin/resetPassword">""" +
                """<input type="text" name="username" placeholder="username" required maxlength="64"> """ +
                """<input type="password" name="password" placeholder="new password" required minlength="$MIN_PASSWORD_LENGTH" autocomplete="new-password"> """ +
                """<button type="submit">reset</button></form>""" +
                "<h3>Active search engines</h3>" + searchEngineTimesHtml(torrentSearchEngineService.responseTimes) +
                "<h3>Search cache</h3>" + searchCacheHtml(cloudFileService.lastCacheBuild, cloudFileService.cacheBuildStartedAt, Instant.now()) +
                "<h3>Media cache</h3>" + cacheStatisticsHtml(mediaProxyService.cacheStatistics()) +
                """<form method="post" action="./admin/clearMediaCache"><button type="submit">clear media cache</button></form>""" +
                "<h3>Users [${users.size}]</h3>" + userStatisticsHtml(users, Instant.now()) +
                users.joinToString("<br/>") {
                    val name = HtmlUtils.htmlEscape(it.username)
                    name + " (" + HtmlUtils.htmlEscape(it.roles.joinToString()) + "), last login: " + lastLoginText(it.lastLogin) +
                            """ <form method="post" action="./admin/deleteUser" style="display:inline">""" +
                            """<input type="hidden" name="username" value="$name"><button type="submit" title="delete">🗑</button></form>"""
                } +
                "</body>\n</html>\n"
    }

    @PostMapping("/addUser")
    fun addUser(
        @RequestParam("username") username: String,
        @RequestParam("password") password: String,
    ): ResponseEntity<Void> {
        val name = username.trim()
        val error = validateUsername(name) ?: validatePassword(password)
        if (error != null) return redirect(error)
        if (userRepository.findByUsername(name) != null) return redirect("user [$name] already exists")
        userRepository.save(User(username = name, password = passwordEncoder.encode(password)!!))
        logger.info("added user [{}]", name)
        return redirect("added user [$name]")
    }

    @PostMapping("/resetPassword")
    fun resetPassword(
        @RequestParam("username") username: String,
        @RequestParam("password") password: String,
    ): ResponseEntity<Void> {
        val name = username.trim()
        validatePassword(password)?.let { return redirect(it) }
        val user = userRepository.findByUsername(name) ?: return redirect("user [$name] not found")
        user.password = passwordEncoder.encode(password)!!
        userRepository.save(user)
        // logins accepted with the old password are valid for 10 minutes otherwise
        cachedAuthenticationProvider.clearAuthenticationCache()
        logger.info("reset the password of user [{}]", name)
        return redirect("reset the password of [$name]")
    }

    @PostMapping("/deleteUser")
    fun deleteUser(@RequestParam("username") username: String, authentication: Authentication?): ResponseEntity<Void> {
        val name = username.trim()
        if (name == authentication?.name) return redirect("you can't delete yourself")
        val user = userRepository.findByUsername(name) ?: return redirect("user [$name] not found")
        if (ADMIN_ROLE in user.roles && userRepository.findAll().count { ADMIN_ROLE in it.roles } <= 1) {
            return redirect("the last admin can't be deleted")
        }
        userRepository.delete(user)
        // logins accepted before are valid for 10 minutes otherwise
        cachedAuthenticationProvider.clearAuthenticationCache()
        logger.info("deleted user [{}]", name)
        return redirect("deleted user [$name]")
    }

    @PostMapping("/clearMediaCache")
    fun clearMediaCache(): ResponseEntity<Void> {
        logger.info("clear media cache request received (admin)")
        return redirect("cleared media cache, removed ${mediaProxyService.clearCache()} entries")
    }

    /** The file browser of the library: the folders and files of [path] below `RCLONEDIR`. */
    @GetMapping("/files")
    fun files(
        @RequestParam(value = "path", required = false) path: String?,
        @RequestParam(value = "message", required = false) message: String?,
    ): String {
        val header = page +
                (message?.takeIf { it.isNotBlank() }?.let { "<b>" + HtmlUtils.htmlEscape(it) + "</b><br/>" } ?: "") +
                "<a href=\"../admin\">Back to admin</a>"
        val root = libraryRoot()?.takeIf { it.isNotBlank() } ?: return header + "<h3>Library</h3>RCLONEDIR is not set</body>\n</html>\n"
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
        output.write(page + "<a href=\"../admin\">Back to admin</a>")
        val root = libraryRoot()?.takeIf { it.isNotBlank() }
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
        output.write(page + "<a href=\"../admin\">Back to admin</a><h3>Duplicates</h3>")
        val root = libraryRoot()?.takeIf { it.isNotBlank() }
        if (root == null) {
            output.write("RCLONEDIR is not set</body>\n</html>\n")
            return
        }
        output.write(cleanupStartHtml(root))
                val files = mutableListOf<String>()
        for (folder in cloudService.letterFolders(listOf(TorrentType.MOVIES, TorrentType.SERIES_SHOWS))) {
            if (output.checkError()) return
            val listing = cloudFileService.getFilesInPathUncached(folder)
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
        libraryRoot()?.let { localLibrary(it) }?.let { duplicateCleanup.analyse(it) }
        return redirectToCleanup()
    }

    /** The progress of the cleanup, its preview with the button which deletes, or what was deleted. */
    @GetMapping("/duplicateCleanup")
    fun duplicateCleanupPage(): String {
        val header = page + "<a href=\"../admin\">Back to admin</a> <a href=\"./duplicates\">Duplicates</a><h3>Duplicate cleanup</h3>"
        val body = when (val state = duplicateCleanup.state) {
            DuplicateCleanupService.State.Idle -> "Nothing analysed yet."
            is DuplicateCleanupService.State.Running -> "<meta http-equiv=\"refresh\" content=\"10\">" +
                    "${state.task} since ${LAST_LOGIN_FORMAT.format(state.since)}, this page reloads itself."
            is DuplicateCleanupService.State.Failed -> HtmlUtils.htmlEscape(state.message)
            is DuplicateCleanupService.State.Cleaned -> "<pre style=\"white-space:pre-wrap\">${HtmlUtils.htmlEscape(state.report)}</pre>"
            is DuplicateCleanupService.State.Analysed -> cleanupPreviewHtml(state)
        }
        return header + body + "</body>\n</html>\n"
    }

    private fun cleanupPreviewHtml(analysis: DuplicateCleanupService.State.Analysed): String {
        val root = libraryRoot()?.let { localLibrary(it) }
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
        val root = libraryRoot()?.takeIf { localLibrary(it) != null } ?: return redirectToCleanup()
        if (!selected.isNullOrEmpty()) {
            logger.info("cleanup of {} duplicates (admin {})", selected.size, authentication?.name)
            duplicateCleanup.clean(id, selected.toSet()) { groups ->
                groups.flatMap { it.remove }.forEach { forgetCachedListing(root, it.file.path.removePrefix(File(root).path + "/")) }
            }
        }
        return redirectToCleanup()
    }

    // 303, so reloading the page doesn't send the form again
    private fun redirectToCleanup(): ResponseEntity<Void> =
        ResponseEntity.status(HttpStatus.SEE_OTHER).header(HttpHeaders.LOCATION, "./duplicateCleanup").build()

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
        output.write(page + "<a href=\"../admin\">Back to admin</a><h3>Rename run</h3>")
        val root = libraryRoot()?.takeIf { it.isNotBlank() }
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
                "<meta http-equiv=\"refresh\" content=\"10\">${state.task} since ${LAST_LOGIN_FORMAT.format(state.since)}, this page reloads itself."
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
    private fun writeRunningPreview(output: java.io.PrintWriter, running: RenameRunService.State.Running, preview: RenameRunService.State.Previewed) {
        output.write(renamePreviewStartHtml(preview))
        output.write("<p id=\"progress\">${running.task} since ${LAST_LOGIN_FORMAT.format(running.since)}</p>\n")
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
            output.write(progressScript("${running.task}: checked ${preview.result.filesChecked} files, in $folder (since ${LAST_LOGIN_FORMAT.format(running.since)})"))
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

        fun writeNew(output: java.io.PrintWriter) {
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
        libraryRoot()?.let { localLibrary(it) }?.let { renameRun.preview(it, checkRenamed == true, includeTransfer == true) }
        return redirectToRenameRun()
    }

    /** Renames the files ticked in the preview. */
    @PostMapping("/renameFiles")
    fun renameFiles(
        @RequestParam("id") id: String,
        @RequestParam(value = "move", required = false) selected: List<Int>?,
        authentication: Authentication?,
    ): ResponseEntity<Void> {
        val root = libraryRoot()?.takeIf { localLibrary(it) != null } ?: return redirectToRenameRun()
        if (!selected.isNullOrEmpty()) {
            logger.info("rename run of {} files (admin {})", selected.size, authentication?.name)
            renameRun.rename(id, selected.toSet(), forgetCachedListings(root))
        }
        return redirectToRenameRun()
    }

    /** Renames all files of the preview, without posting each of them like [renameFiles]. */
    @PostMapping("/renameAllFiles")
    fun renameAllFiles(@RequestParam("id") id: String, authentication: Authentication?): ResponseEntity<Void> {
        val root = libraryRoot()?.takeIf { localLibrary(it) != null } ?: return redirectToRenameRun()
        logger.info("rename run of all files (admin {})", authentication?.name)
        renameRun.renameAll(id, forgetCachedListings(root))
        return redirectToRenameRun()
    }

    private fun forgetCachedListings(root: String): (List<ContentRenamer.Move>) -> Unit {
        val libraryPath = File(root).path + "/"
        return { moves ->
            moves.forEach { move ->
                forgetCachedListing(root, move.source.path.removePrefix(libraryPath))
                forgetCachedListing(root, move.target.path.removePrefix(libraryPath))
            }
        }
    }

    private fun redirectToRenameRun(): ResponseEntity<Void> =
        ResponseEntity.status(HttpStatus.SEE_OTHER).header(HttpHeaders.LOCATION, "./renameRun").build()

    /** The empty folders of the library, nothing is deleted before the button is pressed. */
    @GetMapping("/emptyFolders")
    fun emptyFoldersPage(): String {
        val header = page + "<a href=\"../admin\">Back to admin</a><h3>Empty folders</h3>"
        val footer = "</body>\n</html>\n"
        val root = libraryRoot()?.takeIf { it.isNotBlank() } ?: return header + "RCLONEDIR is not set" + footer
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
        val root = libraryRoot()?.takeIf { it.isNotBlank() } ?: return redirect("RCLONEDIR is not set")
        val empty = findEmptyFolders(root) ?: return redirect("the library can't be listed, nothing deleted")
        var deleted = 0
        val failed = mutableListOf<String>()
        for (folder in empty) {
            val remote = remotePath(root, folder)
            val error = cloudFileService.deleteEmptyDirectory(remote)
            if (error == null) {
                logger.info("deleted the empty folder [{}] (admin {})", remote, authentication?.name)
                forgetCachedListing(root, folder)
                deleted++
            } else {
                logger.warn("deleting the empty folder [{}] failed: {}", remote, error)
                failed += folder
            }
        }
        return redirect("deleted $deleted empty folder(s)" + if (failed.isEmpty()) "" else ", ${failed.size} failed, first: [${failed.first()}]")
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
        val header = page + "<a href=\"../admin\">Back to admin</a><h3>Subtitles without a video</h3>"
        val footer = "</body>\n</html>\n"
        val root = libraryRoot()?.takeIf { it.isNotBlank() } ?: return header + "RCLONEDIR is not set" + footer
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
        val root = libraryRoot()?.takeIf { it.isNotBlank() } ?: return redirect("RCLONEDIR is not set")
        val certain = findOrphanSubtitles(root).first.filter { it.certain != (includeUnclear == true) }
        var deleted = 0
        val failed = mutableListOf<String>()
        for (orphan in certain) {
            val remote = remotePath(root, orphan.path)
            val error = cloudFileService.deleteFile(remote)
            if (error == null) {
                logger.info("deleted the subtitle [{}] without a video (admin {})", remote, authentication?.name)
                forgetCachedListing(root, orphan.path)
                deleted++
            } else {
                logger.warn("deleting the subtitle [{}] failed: {}", remote, error)
                failed += orphan.path
            }
        }
        return redirect("deleted $deleted subtitle(s) without a video" + if (failed.isEmpty()) "" else ", ${failed.size} failed, first: [${failed.first()}]")
    }

    /** The files above [TorrentComparator.HUGE_SIZE_IN_MB] (40 GB), largest first, with the buttons to delete them. */
    @GetMapping("/largeFiles")
    fun largeFilesPage(): String {
        val header = page + "<a href=\"../admin\">Back to admin</a><h3>Files above $HUGE_SIZE_IN_GB GB</h3>"
        val footer = "</body>\n</html>\n"
        val root = libraryRoot()?.takeIf { it.isNotBlank() } ?: return header + "RCLONEDIR is not set" + footer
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
        val root = libraryRoot()?.takeIf { it.isNotBlank() } ?: return redirectToFiles("", "RCLONEDIR is not set")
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
        forgetCachedListing(root, relativePath)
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

    /** Deletes one file of the library, folders can't be deleted. */
    @PostMapping("/deleteFile")
    fun deleteFile(@RequestParam("path") path: String, authentication: Authentication?): ResponseEntity<Void> {
        val root = libraryRoot()?.takeIf { it.isNotBlank() } ?: return redirectToFiles("", "RCLONEDIR is not set")
        val relativePath = normalizeLibraryPath(path)?.takeIf { it.isNotEmpty() } ?: return redirectToFiles("", "invalid path")
        val parent = parentPath(relativePath)
        val remote = remotePath(root, relativePath)
        cloudFileService.deleteFile(remote)?.let { error ->
            logger.warn("deleting [{}] failed: {}", remote, error)
            return redirectToFiles(parent, "could not delete [$relativePath]: $error")
        }
        logger.info("deleted [{}] (admin {})", remote, authentication?.name)
        forgetCachedListing(root, relativePath)
        return redirectToFiles(parent, "deleted [$relativePath]")
    }

    /** Identifies a file of the library again and offers to rename it to the result, nothing changes yet. */
    @GetMapping("/reidentify")
    fun reidentify(@RequestParam("path") path: String): String {
        val header = page + "<a href=\"../admin\">Back to admin</a>"
        val footer = "</body>\n</html>\n"
        val root = libraryRoot()?.takeIf { it.isNotBlank() } ?: return header + "<h3>Reidentify</h3>RCLONEDIR is not set" + footer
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
                    (BoatController.mediaDatabaseUrl(item)?.let {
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
        val root = libraryRoot()?.takeIf { it.isNotBlank() } ?: return redirectToFiles("", "RCLONEDIR is not set")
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
        forgetCachedListing(root, relativePath)
        forgetCachedListing(root, targetPath)
        return redirectToFiles(parentPath(targetPath), "renamed [$relativePath] to [$targetPath]")
    }

    /** The search shows the existing files of the library from this cache, keyed by the letter folders like "remote:Library/Movies/A/". */
    private fun forgetCachedListing(root: String, relativePath: String) {
        relativePath.split('/').takeIf { it.size > 2 }?.let { segments ->
            // the listings are keyed like the letter folders are built, "remote:/Movies/A/" for a root of "remote:"
            cacheManager?.getCache("filesCache")?.evictIfPresent(CloudService.letterFolder(root, segments[0], segments[1]))
        }
    }

    private fun redirectToFiles(relativePath: String, message: String): ResponseEntity<Void> =
        ResponseEntity.status(HttpStatus.SEE_OTHER)
            .header(
                HttpHeaders.LOCATION,
                "./files?" + (if (relativePath.isEmpty()) "" else "path=" + urlEncode(relativePath) + "&") + "message=" + urlEncode(message)
            )
            .build()

    private fun validateUsername(username: String): String? =
        if (USERNAME_PATTERN.matches(username)) null
        else "invalid username, use 1-64 letters, digits or . _ @ -"

    private fun validatePassword(password: String): String? =
        if (password.length >= MIN_PASSWORD_LENGTH) null else "the password needs at least $MIN_PASSWORD_LENGTH characters"

    // 303, so reloading the page doesn't send the form again
    private fun redirect(message: String): ResponseEntity<Void> =
        ResponseEntity.status(HttpStatus.SEE_OTHER)
            .header(HttpHeaders.LOCATION, "../admin?message=" + urlEncode(message))
            .build()
}
