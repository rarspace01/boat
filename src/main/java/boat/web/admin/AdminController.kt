package boat.web.admin

import boat.web.admin.AdminPages.adminPage
import boat.web.admin.AdminPages.TIME_FORMAT
import boat.web.admin.AdminPages.redirectToAdmin
import boat.media.MediaProxyService
import boat.security.User
import boat.security.UserRepository
import boat.security.CachedAuthenticationProvider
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
import kotlinx.html.br
import kotlinx.html.button
import kotlinx.html.form
import kotlinx.html.h3
import kotlinx.html.hiddenInput
import kotlinx.html.onSubmit
import kotlinx.html.passwordInput
import kotlinx.html.style
import kotlinx.html.textInput
import kotlinx.html.title
import java.time.Duration
import java.time.Instant

/**
 * The admin page (only for users with the role ADMIN, see [boat.SecurityConfiguration]): the users, clearing the media
 * cache, restarting boat ([RestartController]) and the links to the other admin pages ([FileBrowserController],
 * [LibraryCleanupController], [DuplicateController], [RenameRunController], [EpisodeCheckController], [ReencodeController]).
 */
@RestController
@RequestMapping("/boat/admin")
class AdminController(
    private val userRepository: UserRepository,
    private val passwordEncoder: PasswordEncoder,
    private val cachedAuthenticationProvider: CachedAuthenticationProvider,
    private val mediaProxyService: MediaProxyService,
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

        internal fun FlowContent.userStatistics(users: List<User>, now: Instant) {
            fun loggedInWithin(days: Long) = users.count { user -> user.lastLogin?.let { it >= now.minus(Duration.ofDays(days)) } == true }
            +"admins: ${users.count { ADMIN_ROLE in it.roles }}"; br()
            +"logged in within 24 hours: ${loggedInWithin(1)}, 7 days: ${loggedInWithin(7)}, 30 days: ${loggedInWithin(30)}"; br()
            +"no login known: ${users.count { it.lastLogin == null }}"; br()
        }

        private val ADMIN_PAGES = listOf(
            "./admin/files" to "Browse library",
            "./admin/missingIds" to "Check for missing IDs",
            "./admin/duplicates" to "Check for duplicates",
            "./admin/renameRun" to "Rename run",
            "./admin/episodeCheck" to "Missing episodes",
            "./admin/emptyFolders" to "Empty folders",
            "./admin/largeFiles" to "Large files",
            "./admin/orphanSubtitles" to "Orphan subtitles",
            "./admin/reencode" to "Re-encode estimate",
            "./admin/subtitles" to "Missing subtitles",
            "./admin/subtitleQueues" to "Subtitle queues",
            "./admin/subtitleFit" to "Subtitle fit",
            "./admin/hosterLimit" to "Hoster transfer limit",
            "./admin/fakeReleases" to "Blocked releases",
        )
    }

    @GetMapping("")
    fun admin(@RequestParam(value = "message", required = false) message: String?): String {
        val users = userRepository.findAll().sortedBy { it.username }
        return adminPage(message = message, base = "./") {
            ADMIN_PAGES.forEachIndexed { index, (href, text) -> if (index > 0) +" "; a(href = href) { +text } }
            h3 { +"Add user" }
            userForm("./admin/addUser", "password", "add")
            h3 { +"Add transcription client" }
            +("A user for the faster-whisper clients (see the missing subtitles): it may only take videos to transcribe, get their " +
                    "sound and send the subtitles back, none of the pages and not the webdav of the library.")
            userForm("./admin/addUser", "password", "add", role = User.TRANSCRIBER_ROLE)
            h3 { +"Reset password" }
            userForm("./admin/resetPassword", "new password", "reset")
            h3 { +"Media cache" }
            // what is in the caches is on the status page
            form(action = "./admin/clearMediaCache", method = FormMethod.post) {
                button(type = ButtonType.submit) { +"clear media cache" }
            }
            h3 { +"Server" }
            // the container starts boat again; the normal restart waits for a running upload (at most an hour)
            form(action = "./admin/restart", method = FormMethod.post) {
                style = "display:inline"
                button(type = ButtonType.submit) { +"restart" }
            }
            +" "
            form(action = "./admin/restartNow", method = FormMethod.post) {
                style = "display:inline"
                onSubmit = AdminPages.CONFIRM_RESTART_NOW_SCRIPT
                button(type = ButtonType.submit) { +"force restart" }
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

    private fun FlowContent.userForm(action: String, passwordPlaceholder: String, buttonText: String, role: String? = null) {
        form(action = action, method = FormMethod.post) {
            role?.let { hiddenInput(name = "role") { value = it } }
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
        @RequestParam(value = "role", required = false) role: String? = null,
    ): ResponseEntity<Void> {
        val name = username.trim()
        // only the role of the transcription clients can be chosen, admins are made by hand (README)
        val roles = when (role?.ifBlank { null }) {
            null -> listOf("USER")
            User.TRANSCRIBER_ROLE -> listOf(User.TRANSCRIBER_ROLE)
            else -> return redirectToAdmin("unknown role [$role]")
        }
        val error = validateUsername(name) ?: validatePassword(password)
        if (error != null) return redirectToAdmin(error)
        if (userRepository.findByUsername(name) != null) return redirectToAdmin("user [$name] already exists")
        userRepository.save(User(username = name, password = passwordEncoder.encode(password)!!, roles = roles))
        logger.info("added user [{}] ({})", name, roles.joinToString())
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
