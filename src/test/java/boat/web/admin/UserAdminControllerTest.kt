package boat.web.admin

import boat.web.admin.UserAdminController.Companion.userStatistics
import boat.web.html.html
import boat.security.User
import boat.security.UserRepository
import boat.security.CachedAuthenticationProvider
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken
import org.springframework.security.crypto.password.PasswordEncoder

/** The users on the admin pages. */
internal class UserAdminControllerTest {
    private val userRepository: UserRepository = mockk(relaxed = true)
    private val passwordEncoder: PasswordEncoder = mockk {
        every { encode(any()) } answers { "{bcrypt}hash-of-" + firstArg<String>() }
    }
    private val provider: CachedAuthenticationProvider = mockk(relaxed = true)
    private val controller = UserAdminController(userRepository, passwordEncoder, provider)

    private fun location(response: ResponseEntity<Void>): String {
        assertThat(response.statusCode).isEqualTo(HttpStatus.SEE_OTHER)
        return response.headers.getFirst(HttpHeaders.LOCATION)!!
    }

    private fun auth(name: String) = UsernamePasswordAuthenticationToken(name, "p")

    @Test
    fun shouldAddAUserWithAnEncodedPasswordAndTheUserRole() {
        every { userRepository.findByUsername("anna") } returns null
        val saved = slot<User>()
        every { userRepository.save(capture(saved)) } answers { firstArg() }

        val response = controller.addUser(" anna ", "longenough")

        assertThat(saved.captured.username).isEqualTo("anna")
        assertThat(saved.captured.password).isEqualTo("{bcrypt}hash-of-longenough")
        assertThat(saved.captured.roles).containsExactly("USER")
        assertThat(location(response)).startsWith("./users?message=added+user")
    }

    @Test
    fun shouldOfferTheGroupsInTheOnlyFormToAddAUser() {
        val page = controller.users()

        assertThat(page).containsOnlyOnce("action=\"./addUser\"")
            .containsSubsequence("name=\"role\"", "value=\"USER\"", "value=\"TRANSCRIBER\"")
            .doesNotContain("value=\"ADMIN\"")
    }

    @Test
    fun shouldAddAUserOfTheChosenGroupButNoAdmin() {
        every { userRepository.findByUsername(any()) } returns null
        val saved = mutableListOf<User>()
        every { userRepository.save(capture(saved)) } answers { firstArg() }

        controller.addUser("anna", "longenough", "USER")
        controller.addUser("whisper", "longenough", "TRANSCRIBER")
        val response = controller.addUser("boss", "longenough", "ADMIN")

        assertThat(saved.map { it.username to it.roles })
            .containsExactly("anna" to listOf("USER"), "whisper" to listOf("TRANSCRIBER"))
        assertThat(location(response)).contains("unknown+role")
    }

    @Test
    fun shouldNotAddAnExistingUser() {
        every { userRepository.findByUsername("anna") } returns User(username = "anna", password = "x")

        val response = controller.addUser("anna", "longenough")

        assertThat(location(response)).contains("already+exists")
        verify(exactly = 0) { userRepository.save(any()) }
    }

    @Test
    fun shouldRejectUsernamesWhichBreakTheHtpasswdFileAndShortPasswords() {
        assertThat(location(controller.addUser("a:b", "longenough"))).contains("invalid+username")
        assertThat(location(controller.addUser("", "longenough"))).contains("invalid+username")
        assertThat(location(controller.addUser("anna", "short"))).contains("at+least")

        verify(exactly = 0) { userRepository.save(any()) }
    }

    @Test
    fun shouldResetThePasswordAndForgetTheCachedLogins() {
        every { userRepository.findByUsername("anna") } returns User(username = "anna", password = "old")
        val saved = slot<User>()
        every { userRepository.save(capture(saved)) } answers { firstArg() }

        val response = controller.resetPassword("anna", "newpassword")

        assertThat(saved.captured.password).isEqualTo("{bcrypt}hash-of-newpassword")
        assertThat(location(response)).contains("reset+the+password")
        verify { provider.clearAuthenticationCache() }
    }

    @Test
    fun shouldOfferToResetThePasswordOfEveryUserInTheList() {
        assertThat(controller.users()).doesNotContain("./resetPassword")
        every { userRepository.findAll() } returns listOf(User(username = "bob", password = "p"), User(username = "anna", password = "p"))

        val forms = controller.users().split("action=\"./resetPassword\"").drop(1).map { it.substringBefore("</form>") }

        assertThat(forms).hasSize(2)
        assertThat(forms[0]).contains("value=\"anna\"", "type=\"password\"")
        assertThat(forms[1]).contains("value=\"bob\"", "type=\"password\"")
    }

    @Test
    fun shouldNotResetThePasswordOfAnUnknownUser() {
        every { userRepository.findByUsername("nobody") } returns null

        assertThat(location(controller.resetPassword("nobody", "newpassword"))).contains("not+found")
        verify(exactly = 0) { userRepository.save(any()) }
    }

    @Test
    fun shouldDeleteAUserAndForgetTheCachedLogins() {
        val anna = User(username = "anna", password = "x")
        every { userRepository.findByUsername("anna") } returns anna

        val response = controller.deleteUser("anna", auth("root"))

        assertThat(location(response)).contains("deleted+user")
        verify { userRepository.delete(anna) }
        verify { provider.clearAuthenticationCache() }
    }

    @Test
    fun shouldNotLetAnAdminDeleteThemselves() {
        assertThat(location(controller.deleteUser("root", auth("root")))).contains("delete+yourself")
        verify(exactly = 0) { userRepository.delete(any()) }
    }

    @Test
    fun shouldNotDeleteTheLastAdmin() {
        val admin = User(username = "boss", password = "x", roles = listOf("USER", "ADMIN"))
        every { userRepository.findByUsername("boss") } returns admin
        every { userRepository.findAll() } returns listOf(admin, User(username = "anna", password = "x"))

        assertThat(location(controller.deleteUser("boss", auth("root")))).contains("last+admin")
        verify(exactly = 0) { userRepository.delete(any()) }
    }

    @Test
    fun shouldDeleteAnAdminIfThereIsAnother() {
        val admin = User(username = "boss", password = "x", roles = listOf("ADMIN"))
        every { userRepository.findByUsername("boss") } returns admin
        every { userRepository.findAll() } returns listOf(admin, User(username = "root", password = "x", roles = listOf("ADMIN")))

        assertThat(location(controller.deleteUser("boss", auth("root")))).contains("deleted+user")
        verify { userRepository.delete(admin) }
    }

    @Test
    fun shouldNotDeleteAnUnknownUser() {
        every { userRepository.findByUsername("nobody") } returns null

        assertThat(location(controller.deleteUser("nobody", auth("root")))).contains("not+found")
    }

    @Test
    fun shouldEscapeUsernamesOnThePage() {
        every { userRepository.findAll() } returns listOf(User(username = "<b>x</b>", password = "p"))

        val html = controller.users()

        assertThat(html).contains("&lt;b&gt;x&lt;/b&gt;").doesNotContain("<b>x</b>")
    }

    @Test
    fun shouldShowTheLastLoginOfTheUsers() {
        every { userRepository.findAll() } returns listOf(
            User(username = "anna", password = "p", lastLogin = java.time.Instant.parse("2026-01-02T03:04:05Z")),
            User(username = "bob", password = "p"),
        )

        val html = controller.users()

        assertThat(html).contains("last login: 2026-01-02 03:04 UTC", "last login: unknown")
    }

    @Test
    fun shouldCountTheUsersByRoleAndLastLogin() {
        val now = java.time.Instant.parse("2026-02-01T12:00:00Z")
        val users = listOf(
            User(username = "a", password = "p", roles = listOf("USER", "ADMIN"), lastLogin = now.minusSeconds(3600)),
            User(username = "b", password = "p", lastLogin = now.minusSeconds(3 * 24 * 3600)),
            User(username = "c", password = "p", lastLogin = now.minusSeconds(20 * 24 * 3600)),
            User(username = "d", password = "p", lastLogin = now.minusSeconds(90 * 24 * 3600)),
            User(username = "e", password = "p"),
        )

        val html = html { userStatistics(users, now) }

        assertThat(html).contains("admins: 1", "within 24 hours: 1, 7 days: 2, 30 days: 3", "no login known: 1")
    }
}
