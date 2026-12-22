package boat.web.admin

import boat.web.admin.AdminController.Companion.ADMIN_ROLE
import boat.web.admin.AdminPages.TIME_FORMAT
import boat.web.admin.AdminPages.adminPage
import boat.web.admin.AdminPages.seeOther
import boat.web.admin.AdminPages.urlEncode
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
import kotlinx.html.br
import kotlinx.html.button
import kotlinx.html.details
import kotlinx.html.div
import kotlinx.html.form
import kotlinx.html.h1
import kotlinx.html.h2
import kotlinx.html.hiddenInput
import kotlinx.html.option
import kotlinx.html.p
import kotlinx.html.passwordInput
import kotlinx.html.select
import kotlinx.html.summary
import kotlinx.html.textInput
import kotlinx.html.title
import java.time.Duration
import java.time.Instant

/** The users of boat on the admin pages: who there is, adding and deleting them, and new passwords. */
@RestController
@RequestMapping("/boat/admin")
class UserAdminController(
    private val userRepository: UserRepository,
    private val passwordEncoder: PasswordEncoder,
    private val cachedAuthenticationProvider: CachedAuthenticationProvider,
) {
    companion object {
        private val logger by LoggerDelegate()
        private const val USER_ROLE = "USER"
        // the groups to choose from for a new user (the first is preselected), admins are made by hand in the database
        private val ADDABLE_ROLES = linkedMapOf(USER_ROLE to "User", User.TRANSCRIBER_ROLE to "Transcription client")
        const val MIN_PASSWORD_LENGTH = 8
        // no ':' (separator of the htpasswd file) and no whitespace
        private val USERNAME_PATTERN = Regex("[A-Za-z0-9._@-]{1,64}")

        /** Null until the user logged in the first time after the last login was introduced. */
        internal fun lastLoginText(lastLogin: Instant?): String = lastLogin?.let { TIME_FORMAT.format(it) } ?: "unknown"

        internal fun FlowContent.userStatistics(users: List<User>, now: Instant) {
            fun loggedInWithin(days: Long) = users.count { user -> user.lastLogin?.let { it >= now.minus(Duration.ofDays(days)) } == true }
            +"admins: ${users.count { ADMIN_ROLE in it.roles }}"; br()
            +"logged in within 24 hours: ${loggedInWithin(1)}, 7 days: ${loggedInWithin(7)}, 30 days: ${loggedInWithin(30)}"; br()
            +"no login known: ${users.count { it.lastLogin == null }}"; br()
        }

        /** Back to the users, with [message] on the page. */
        private fun redirectToUsers(message: String): ResponseEntity<Void> = seeOther("./users?message=" + urlEncode(message))
    }

    @GetMapping("/users")
    fun users(@RequestParam(value = "message", required = false) message: String? = null): String {
        val users = userRepository.findAll().sortedBy { it.username }
        return adminPage(title = "Users", message = message) {
            h1 { +"Users [${users.size}]" }
            p(classes = "meta") { userStatistics(users, Instant.now()) }
            users.forEach { user ->
                div(classes = "item") {
                    div(classes = "main") { +"${user.username} (${user.roles.joinToString()}), last login: ${lastLoginText(user.lastLogin)}" }
                    form(action = "./deleteUser", method = FormMethod.post) {
                        hiddenInput(name = "username") { value = user.username }
                        button(type = ButtonType.submit, classes = "icon") { title = "delete"; +"🗑" }
                    }
                    resetPasswordForm(user.username)
                }
            }
            h2 { +"Add user" }
            form(action = "./addUser", method = FormMethod.post) {
                textInput(name = "username") { placeholder = "username"; required = true; maxLength = "64" }
                +" "
                newPasswordInput("password")
                +" "
                select {
                    name = "role"
                    title = "group"
                    ADDABLE_ROLES.forEach { (role, label) -> option { value = role; +label } }
                }
                +" "
                button(type = ButtonType.submit) { +"add" }
            }
            p(classes = "meta") {
                +("A transcription client is a user for the faster-whisper clients (see the missing subtitles): it may only take videos to " +
                        "transcribe, get their sound and send the subtitles back, none of the pages and not the webdav of the library.")
            }
        }
    }

    /** The button of a user in the list, which opens the field for the new password below it (without a script). */
    private fun FlowContent.resetPasswordForm(username: String) {
        details {
            summary(classes = "button") { +"Reset password" }
            form(action = "./resetPassword", method = FormMethod.post, classes = "bar") {
                hiddenInput(name = "username") { value = username }
                newPasswordInput("new password for $username")
                button(type = ButtonType.submit) { +"Save" }
            }
        }
    }

    private fun FlowContent.newPasswordInput(label: String) {
        passwordInput(name = "password") {
            placeholder = label; required = true
            minLength = "$MIN_PASSWORD_LENGTH"; autoComplete = "new-password"
            attributes["aria-label"] = label
        }
    }

    @PostMapping("/addUser")
    fun addUser(
        @RequestParam("username") username: String,
        @RequestParam("password") password: String,
        @RequestParam(value = "role", required = false) role: String? = null,
    ): ResponseEntity<Void> {
        val name = username.trim()
        val chosenRole = role?.ifBlank { null } ?: USER_ROLE
        if (chosenRole !in ADDABLE_ROLES) return redirectToUsers("unknown role [$role]")
        val roles = listOf(chosenRole)
        val error = validateUsername(name) ?: validatePassword(password)
        if (error != null) return redirectToUsers(error)
        if (userRepository.findByUsername(name) != null) return redirectToUsers("user [$name] already exists")
        userRepository.save(User(username = name, password = passwordEncoder.encode(password)!!, roles = roles))
        logger.info("added user [{}] ({})", name, roles.joinToString())
        return redirectToUsers("added user [$name]")
    }

    @PostMapping("/resetPassword")
    fun resetPassword(
        @RequestParam("username") username: String,
        @RequestParam("password") password: String,
    ): ResponseEntity<Void> {
        val name = username.trim()
        validatePassword(password)?.let { return redirectToUsers(it) }
        val user = userRepository.findByUsername(name) ?: return redirectToUsers("user [$name] not found")
        user.password = passwordEncoder.encode(password)!!
        userRepository.save(user)
        // logins accepted with the old password are valid for 10 minutes otherwise
        cachedAuthenticationProvider.clearAuthenticationCache()
        logger.info("reset the password of user [{}]", name)
        return redirectToUsers("reset the password of [$name]")
    }

    @PostMapping("/deleteUser")
    fun deleteUser(@RequestParam("username") username: String, authentication: Authentication?): ResponseEntity<Void> {
        val name = username.trim()
        if (name == authentication?.name) return redirectToUsers("you can't delete yourself")
        val user = userRepository.findByUsername(name) ?: return redirectToUsers("user [$name] not found")
        if (ADMIN_ROLE in user.roles && userRepository.findAll().count { ADMIN_ROLE in it.roles } <= 1) {
            return redirectToUsers("the last admin can't be deleted")
        }
        userRepository.delete(user)
        // logins accepted before are valid for 10 minutes otherwise
        cachedAuthenticationProvider.clearAuthenticationCache()
        logger.info("deleted user [{}]", name)
        return redirectToUsers("deleted user [$name]")
    }

    private fun validateUsername(username: String): String? =
        if (USERNAME_PATTERN.matches(username)) null
        else "invalid username, use 1-64 letters, digits or . _ @ -"

    private fun validatePassword(password: String): String? =
        if (password.length >= MIN_PASSWORD_LENGTH) null else "the password needs at least $MIN_PASSWORD_LENGTH characters"
}
