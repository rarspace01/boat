package boat.web.admin

import boat.core.Caches
import boat.web.admin.AdminPages.adminPage
import boat.web.admin.AdminPages.TIME_FORMAT
import boat.web.admin.AdminPages.durationText
import boat.web.admin.AdminPages.redirectToAdmin
import boat.media.MediaCache
import boat.media.MediaProxyService
import boat.library.LibraryIndex
import boat.security.User
import boat.security.UserRepository
import boat.security.CachedAuthenticationProvider
import boat.search.TorrentSearchEngineService
import boat.core.LoggerDelegate
import org.springframework.http.ResponseEntity
import org.springframework.security.core.Authentication
import org.springframework.security.crypto.password.PasswordEncoder
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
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
import kotlinx.html.passwordInput
import kotlinx.html.style
import kotlinx.html.textInput
import kotlinx.html.title
import java.time.Duration
import java.time.Instant

/**
 * The admin page (only for users with the role ADMIN, see [boat.SecurityConfiguration]): the users, the status of the
 * search engines and caches, and the links to the other admin pages ([FileBrowserController],
 * [LibraryCleanupController], [DuplicateController], [RenameRunController], [EpisodeCheckController], [ReencodeController]).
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
        internal fun FlowContent.caches() {
            Caches.ALL.forEach { +"${it.name}: ${durationText(it.ttl)}"; br() }
        }

        internal fun FlowContent.cacheStatistics(stats: MediaCache.Statistics) {
            +"entries: ${stats.entries} of ${stats.maxEntries} (${stats.expiredEntries} expired)"; br()
            +"media items: ${stats.items}"; br()
            +"oldest entry: ${stats.oldestCachedAt?.let { TIME_FORMAT.format(Instant.ofEpochMilli(it)) } ?: "none"}"; br()
        }

        /**
         * When the search cache (the listings of the letter folders of the library) was built last and how long that took,
         * and since when a build is running.
         */
        internal fun FlowContent.searchCache(last: LibraryIndex.Refresh?, runningSince: Instant?, now: Instant) {
            if (last == null) {
                +"not built yet since the start"
            } else {
                +("last build: ${TIME_FORMAT.format(last.finishedAt)}, took ${durationText(last.duration)} for ${last.folders} folders" +
                        if (last.folders > 0) " (${durationText(last.duration.dividedBy(last.folders.toLong()))} per folder)" else "")
            }
            br()
            runningSince?.let { +"building since ${TIME_FORMAT.format(it)} (${durationText(Duration.between(it, now))})"; br() }
        }

        internal fun FlowContent.userStatistics(users: List<User>, now: Instant) {
            fun loggedInWithin(days: Long) = users.count { user -> user.lastLogin?.let { it >= now.minus(Duration.ofDays(days)) } == true }
            +"admins: ${users.count { ADMIN_ROLE in it.roles }}"; br()
            +"logged in within 24 hours: ${loggedInWithin(1)}, 7 days: ${loggedInWithin(7)}, 30 days: ${loggedInWithin(30)}"; br()
            +"no login known: ${users.count { it.lastLogin == null }}"; br()
        }

        internal fun FlowContent.searchEngineTimes(times: TorrentSearchEngineService.ResponseTimes?) {
            if (times == null) {
                +"not measured yet"; br()
                return
            }
            +"checked: ${TIME_FORMAT.format(times.measuredAt)}"; br()
            times.engines.forEach { +"${it.engine}: ${it.millis} ms"; br() }
        }

        private val ADMIN_PAGES = listOf(
            "./admin/status" to "System status",
            "./admin/files" to "Browse library",
            "./admin/missingIds" to "Check for missing IDs",
            "./admin/duplicates" to "Check for duplicates",
            "./admin/renameRun" to "Rename run",
            "./admin/episodeCheck" to "Missing episodes",
            "./admin/emptyFolders" to "Empty folders",
            "./admin/largeFiles" to "Large files",
            "./admin/orphanSubtitles" to "Orphan subtitles",
            "./admin/reencode" to "Re-encode estimate",
            "./admin/hosterLimit" to "Hoster transfer limit",
            "./admin/fakeReleases" to "Blocked releases",
        )
    }

    @GetMapping("")
    fun admin(@RequestParam(value = "message", required = false) message: String?): String {
        val users = userRepository.findAll().sortedBy { it.username }
        return adminPage {
            message?.takeIf { it.isNotBlank() }?.let { b { +it }; br() }
            a(href = "./progress") { +"Back to progress" }
            ADMIN_PAGES.forEach { (href, text) -> +" "; a(href = href) { +text } }
            h3 { +"Add user" }
            userForm("./admin/addUser", "password", "add")
            h3 { +"Reset password" }
            userForm("./admin/resetPassword", "new password", "reset")
            h3 { +"Active search engines" }
            searchEngineTimes(torrentSearchEngineService.responseTimes)
            h3 { +"Search cache" }
            searchCache(libraryIndex.lastRefresh, libraryIndex.refreshStartedAt, Instant.now())
            h3 { +"Media cache" }
            cacheStatistics(mediaProxyService.cacheStatistics())
            h3 { +"Caches" }
            caches()
            form(action = "./admin/clearMediaCache", method = FormMethod.post) {
                button(type = ButtonType.submit) { +"clear media cache" }
            }
            h3 { +"Users [${users.size}]" }
            userStatistics(users, Instant.now())
            users.forEachIndexed { index, user ->
                if (index > 0) br()
                +"${user.username} (${user.roles.joinToString()}), last login: ${lastLoginText(user.lastLogin)} "
                form(action = "./admin/deleteUser", method = FormMethod.post) {
                    style = "display:inline"
                    hiddenInput(name = "username") { value = user.username }
                    button(type = ButtonType.submit) { title = "delete"; +"🗑" }
                }
            }
        }
    }

    private fun FlowContent.userForm(action: String, passwordPlaceholder: String, buttonText: String) {
        form(action = action, method = FormMethod.post) {
            textInput(name = "username") { placeholder = "username"; required = true; maxLength = "64" }
            +" "
            passwordInput(name = "password") {
                placeholder = passwordPlaceholder; required = true
                minLength = "$MIN_PASSWORD_LENGTH"; autoComplete = "new-password"
            }
            +" "
            button(type = ButtonType.submit) { +buttonText }
        }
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
