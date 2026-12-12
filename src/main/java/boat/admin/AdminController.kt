package boat.admin

import boat.config.Caches
import boat.admin.AdminPages.PAGE
import boat.admin.AdminPages.TIME_FORMAT
import boat.admin.AdminPages.durationText
import boat.admin.AdminPages.redirectToAdmin
import boat.info.MediaCache
import boat.info.MediaProxyService
import boat.library.LibraryIndex
import boat.model.User
import boat.repositories.UserRepository
import boat.security.CachedAuthenticationProvider
import boat.torrent.TorrentSearchEngineService
import boat.utilities.LoggerDelegate
import org.springframework.http.ResponseEntity
import org.springframework.security.core.Authentication
import org.springframework.security.crypto.password.PasswordEncoder
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.util.HtmlUtils
import java.time.Duration
import java.time.Instant

/**
 * The admin page (only for users with the role ADMIN, see [boat.SecurityConfiguration]): the users, the status of the
 * search engines and caches, and the links to the other admin pages ([FileBrowserController],
 * [LibraryCleanupController], [DuplicateController], [RenameRunController]).
 */
@RestController
@RequestMapping("/boat/admin")
class AdminController(
    private val userRepository: UserRepository,
    private val passwordEncoder: PasswordEncoder,
    private val cachedAuthenticationProvider: CachedAuthenticationProvider,
    private val mediaProxyService: MediaProxyService,
    private val libraryIndex: LibraryIndex,
    private val torrentSearchEngineService: TorrentSearchEngineService,
) {
    companion object {
        private val logger by LoggerDelegate()
        const val ADMIN_ROLE = "ADMIN"
        const val MIN_PASSWORD_LENGTH = 8
        // no ':' (separator of the htpasswd file) and no whitespace
        private val USERNAME_PATTERN = Regex("[A-Za-z0-9._@-]{1,64}")

        fun isAdmin(authentication: Authentication?): Boolean =
            authentication?.authorities?.any { it.authority == "ROLE_$ADMIN_ROLE" } == true

        /** Null until the user logged in the first time after the last login was introduced. */
        internal fun lastLoginText(lastLogin: Instant?): String = lastLogin?.let { TIME_FORMAT.format(it) } ?: "unknown"

        /** What each cache keeps how long, see [Caches]. */
        internal fun cachesHtml(): String = Caches.ALL.joinToString("") { "${it.name}: ${durationText(it.ttl)}<br/>" }

        internal fun cacheStatisticsHtml(stats: MediaCache.Statistics): String =
            "entries: ${stats.entries} of ${stats.maxEntries} (${stats.expiredEntries} expired)<br/>" +
                    "media items: ${stats.items}<br/>" +
                    "oldest entry: ${stats.oldestCachedAt?.let { TIME_FORMAT.format(Instant.ofEpochMilli(it)) } ?: "none"}<br/>"

        /**
         * When the search cache (the listings of the letter folders of the library) was built last and how long that took,
         * and since when a build is running.
         */
        internal fun searchCacheHtml(last: LibraryIndex.Refresh?, runningSince: Instant?, now: Instant): String =
            (last?.let {
                "last build: ${TIME_FORMAT.format(it.finishedAt)}, took ${durationText(it.duration)} for ${it.folders} folders" +
                        (if (it.folders > 0) " (${durationText(it.duration.dividedBy(it.folders.toLong()))} per folder)" else "") + "<br/>"
            } ?: "not built yet since the start<br/>") +
                    (runningSince?.let { "building since ${TIME_FORMAT.format(it)} (${durationText(Duration.between(it, now))})<br/>" } ?: "")

        internal fun userStatisticsHtml(users: List<User>, now: Instant): String {
            fun loggedInWithin(days: Long) = users.count { user -> user.lastLogin?.let { it >= now.minus(Duration.ofDays(days)) } == true }
            return "admins: ${users.count { ADMIN_ROLE in it.roles }}<br/>" +
                    "logged in within 24 hours: ${loggedInWithin(1)}, 7 days: ${loggedInWithin(7)}, 30 days: ${loggedInWithin(30)}<br/>" +
                    "no login known: ${users.count { it.lastLogin == null }}<br/>"
        }

        internal fun searchEngineTimesHtml(times: TorrentSearchEngineService.ResponseTimes?): String {
            if (times == null) return "not measured yet<br/>"
            return "checked: ${TIME_FORMAT.format(times.measuredAt)}<br/>" +
                    times.engines.joinToString("") { "${HtmlUtils.htmlEscape(it.engine)}: ${it.millis} ms<br/>" }
        }
    }

    @GetMapping("")
    fun admin(@RequestParam(value = "message", required = false) message: String?): String {
        val users = userRepository.findAll().sortedBy { it.username }
        return PAGE +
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
                "<h3>Search cache</h3>" + searchCacheHtml(libraryIndex.lastRefresh, libraryIndex.refreshStartedAt, Instant.now()) +
                "<h3>Media cache</h3>" + cacheStatisticsHtml(mediaProxyService.cacheStatistics()) +
                "<h3>Caches</h3>" + cachesHtml() +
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
        if (error != null) return redirectToAdmin(error)
        if (userRepository.findByUsername(name) != null) return redirectToAdmin("user [$name] already exists")
        userRepository.save(User(username = name, password = passwordEncoder.encode(password)!!))
        logger.info("added user [{}]", name)
        return redirectToAdmin("added user [$name]")
    }

    @PostMapping("/resetPassword")
    fun resetPassword(
        @RequestParam("username") username: String,
        @RequestParam("password") password: String,
    ): ResponseEntity<Void> {
        val name = username.trim()
        validatePassword(password)?.let { return redirectToAdmin(it) }
        val user = userRepository.findByUsername(name) ?: return redirectToAdmin("user [$name] not found")
        user.password = passwordEncoder.encode(password)!!
        userRepository.save(user)
        // logins accepted with the old password are valid for 10 minutes otherwise
        cachedAuthenticationProvider.clearAuthenticationCache()
        logger.info("reset the password of user [{}]", name)
        return redirectToAdmin("reset the password of [$name]")
    }

    @PostMapping("/deleteUser")
    fun deleteUser(@RequestParam("username") username: String, authentication: Authentication?): ResponseEntity<Void> {
        val name = username.trim()
        if (name == authentication?.name) return redirectToAdmin("you can't delete yourself")
        val user = userRepository.findByUsername(name) ?: return redirectToAdmin("user [$name] not found")
        if (ADMIN_ROLE in user.roles && userRepository.findAll().count { ADMIN_ROLE in it.roles } <= 1) {
            return redirectToAdmin("the last admin can't be deleted")
        }
        userRepository.delete(user)
        // logins accepted before are valid for 10 minutes otherwise
        cachedAuthenticationProvider.clearAuthenticationCache()
        logger.info("deleted user [{}]", name)
        return redirectToAdmin("deleted user [$name]")
    }

    @PostMapping("/clearMediaCache")
    fun clearMediaCache(): ResponseEntity<Void> {
        logger.info("clear media cache request received (admin)")
        return redirectToAdmin("cleared media cache, removed ${mediaProxyService.clearCache()} entries")
    }

    private fun validateUsername(username: String): String? =
        if (USERNAME_PATTERN.matches(username)) null
        else "invalid username, use 1-64 letters, digits or . _ @ -"

    private fun validatePassword(password: String): String? =
        if (password.length >= MIN_PASSWORD_LENGTH) null else "the password needs at least $MIN_PASSWORD_LENGTH characters"
}
