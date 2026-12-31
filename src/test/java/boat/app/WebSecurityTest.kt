package boat.app

import boat.web.admin.AdminController
import boat.web.QueueController
import boat.SecurityConfiguration
import boat.media.MediaItem
import boat.media.MediaType
import boat.queue.QueueService
import boat.subscription.SubscriptionService
import boat.security.User
import boat.security.UserRepository
import boat.security.CachedAuthenticationProvider
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.security.crypto.password.PasswordEncoder
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.util.Base64

/** The pages over HTTP with the real security: who may open what, the cross site check, the headers, the redirects. */
internal class WebSecurityTest : BoatSpringTest() {

    @Autowired
    lateinit var userRepository: UserRepository

    @Autowired
    lateinit var passwordEncoder: PasswordEncoder

    @Autowired
    lateinit var authenticationProvider: CachedAuthenticationProvider

    @Autowired
    lateinit var queueService: QueueService

    @Autowired
    lateinit var subscriptionService: SubscriptionService

    private val client: HttpClient = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build()

    private val userPassword = "user password 123"
    private val adminPassword = "admin password 123"

    @BeforeEach
    fun addUsers() {
        authenticationProvider.clearAuthenticationCache()
        userRepository.save(User(username = "user", password = passwordEncoder.encode(userPassword)!!))
        userRepository.save(User(username = "admin", password = passwordEncoder.encode(adminPassword)!!, roles = listOf("USER", AdminController.ADMIN_ROLE)))
        userRepository.save(User(username = "whisper", password = passwordEncoder.encode(userPassword)!!, roles = listOf(User.TRANSCRIBER_ROLE)))
    }

    private fun basic(username: String, password: String) =
        "Basic " + Base64.getEncoder().encodeToString("$username:$password".toByteArray())

    private val asUser get() = basic("user", userPassword)
    private val asAdmin get() = basic("admin", adminPassword)

    private fun request(path: String, login: String? = null, vararg headers: Pair<String, String>): HttpRequest.Builder =
        HttpRequest.newBuilder(URI.create("http://localhost:$port$path")).apply {
            // like a browser, the pages are only html for those who ask for it
            header("Accept", BROWSER_ACCEPT)
            login?.let { header("Authorization", it) }
            headers.forEach { (name, value) -> header(name, value) }
        }

    private fun get(path: String, login: String? = null, vararg headers: Pair<String, String>): HttpResponse<String> =
        client.send(request(path, login, *headers).GET().build(), HttpResponse.BodyHandlers.ofString())

    private fun post(path: String, form: Map<String, String>, login: String? = asUser, vararg headers: Pair<String, String>): HttpResponse<String> {
        val body = form.entries.joinToString("&") { (key, value) -> key + "=" + URLEncoder.encode(value, Charsets.UTF_8) }
        val request = request(path, login, *headers)
            .header("Content-Type", "application/x-www-form-urlencoded")
            .POST(HttpRequest.BodyPublishers.ofString(body))
            .build()
        return client.send(request, HttpResponse.BodyHandlers.ofString())
    }

    private fun HttpResponse<String>.location() = headers().firstValue("Location").orElse(null)

    @Test
    fun shouldAnswerTheHealthcheckWithoutLoginAndTellNothingElse() {
        val response = get("/")

        // the Docker healthcheck fetches / without a login and needs a 200, a bot learns nothing from it
        assertThat(response.statusCode()).isEqualTo(200)
        assertThat(response.body()).isEqualTo("ok")
        assertThat(response.headers().firstValue("Content-Type").orElse("")).startsWith("text/plain")
    }

    @Test
    fun shouldLetOnlyTheTranscriptionClientsAndAdminsUseTheTranscriptionApi() {
        val asTranscriber = basic("whisper", userPassword)

        // RCLONEDIR of the tests is no local folder: nothing to hand out, but past the security
        assertThat(post("/boat/api/transcription/claim", mapOf("client" to "pc"), asTranscriber).statusCode()).isEqualTo(503)
        assertThat(post("/boat/api/transcription/claim", mapOf("client" to "pc"), asAdmin).statusCode()).isEqualTo(503)
        assertThat(post("/boat/api/transcription/claim", mapOf("client" to "pc"), asUser).statusCode()).isEqualTo(403)
        assertThat(post("/boat/api/transcription/claim", mapOf("client" to "pc"), null).statusCode()).isEqualTo(401)
        assertThat(post("/boat/api/transcription/unknown/heartbeat", mapOf("client" to "pc"), asTranscriber).statusCode()).isEqualTo(409)
        assertThat(post("/boat/api/transcription/unknown/skip", mapOf("client" to "pc", "language" to "ja"), asTranscriber).statusCode()).isEqualTo(409)
        assertThat(get("/boat/api/transcription/unknown/audio?client=pc", asTranscriber).statusCode()).isEqualTo(409)
        assertThat(get("/boat/api/transcription/unknown/audio?client=pc", asUser).statusCode()).isEqualTo(403)
        assertThat(get("/boat/api/transcription/queue", asTranscriber).statusCode()).isEqualTo(503)
        assertThat(get("/boat/api/transcription/queue", asUser).statusCode()).isEqualTo(403)
        // and nothing else
        for (path in listOf("/boat/info", "/boat/progress", "/boat/admin")) {
            assertThat(get(path, asTranscriber).statusCode()).describedAs(path).isEqualTo(403)
        }
    }

    @Test
    fun shouldAskForALogin() {
        for (path in listOf("/boat/info", "/boat/search", "/boat/admin", "/boat/unknown")) {
            val response = get(path)
            assertThat(response.statusCode()).describedAs(path).isEqualTo(401)
            assertThat(response.headers().firstValue("WWW-Authenticate").orElse("")).describedAs(path).startsWith("Basic")
        }
        assertThat(get("/boat/info", basic("user", "wrong password")).statusCode()).isEqualTo(401)
        assertThat(get("/boat/info", basic("nobody", userPassword)).statusCode()).isEqualTo(401)
    }

    @Test
    fun shouldShowThePagesToUsersWithTheSecurityHeaders() {
        val response = get("/boat/progress", asUser)

        assertThat(response.statusCode()).isEqualTo(200)
        assertThat(response.headers().firstValue("Content-Type").orElse("")).startsWith("text/html")
        assertThat(response.headers().firstValue("Content-Security-Policy").orElse(null)).isEqualTo(SecurityConfiguration.CONTENT_SECURITY_POLICY)
        assertThat(response.headers().firstValue("X-Frame-Options").orElse(null)).isEqualTo("DENY")
        assertThat(response.headers().firstValue("X-Content-Type-Options").orElse(null)).isEqualTo("nosniff")
        assertThat(response.headers().firstValue("Set-Cookie")).describedAs("stateless, no session").isEmpty
        assertThat(response.body()).contains("<h1>Progress</h1>").doesNotContain("./admin")
        assertThat(get("/boat/info", asUser).location()).isEqualTo("./progress")
        for (path in listOf("/boat/search", "/boat/direct", "/boat/searchList")) {
            assertThat(get(path, asUser).statusCode()).describedAs(path).isEqualTo(200)
        }
    }

    @Test
    fun shouldAnswerClientsWhichDontAskForHtmlWithText() {
        val response = client.send(
            HttpRequest.newBuilder(URI.create("http://localhost:$port/boat/progress")).header("Authorization", asUser).GET().build(),
            HttpResponse.BodyHandlers.ofString(),
        )

        assertThat(response.statusCode()).isEqualTo(200)
        assertThat(response.headers().firstValue("Content-Type").orElse("")).startsWith("text/plain")
    }

    @Test
    fun shouldRecordTheLastLogin() {
        assertThat(userRepository.findByUsername("user")!!.lastLogin).isNull()

        get("/boat/info", asUser)

        assertThat(userRepository.findByUsername("user")!!.lastLogin).isNotNull()
        // only the login is changed, not the rest of the user
        assertThat(passwordEncoder.matches(userPassword, userRepository.findByUsername("user")!!.password)).isTrue
    }

    @Test
    fun shouldKeepTheAdminPagesForAdmins() {
        assertThat(get("/boat/admin", asUser).statusCode()).isEqualTo(403)
        assertThat(post("/boat/admin/addUser", mapOf("username" to "intruder", "password" to "long enough password"), asUser).statusCode()).isEqualTo(403)
        assertThat(userRepository.findByUsername("intruder")).isNull()

        val admin = get("/boat/admin", asAdmin)
        assertThat(admin.statusCode()).isEqualTo(200)
        assertThat(admin.body()).contains("<a href=\"./admin/users\">")
        assertThat(get("/boat/admin/users", asUser).statusCode()).isEqualTo(403)
        assertThat(get("/boat/admin/users", asAdmin).body()).contains("Users [3]", "admin (USER, ADMIN)")
        assertThat(get("/boat/progress", asAdmin).body()).contains("<a href=\"./admin\">Admin</a>")
        assertThat(get("/boat/admin/status", asUser).statusCode()).isEqualTo(403)
        assertThat(get("/boat/admin/lowQuality", asUser).statusCode()).isEqualTo(403)
        assertThat(get("/boat/admin/lowQuality", asAdmin).body()).contains("Low quality videos")
        assertThat(get("/boat/admin/smallerVersions", asUser).statusCode()).isEqualTo(403)
        assertThat(post("/boat/admin/downloadSmallerVersion", mapOf("id" to "a", "key" to "b"), asUser).statusCode()).isEqualTo(403)
        assertThat(post("/boat/admin/resetSmallerVersions", emptyMap(), asUser).statusCode()).isEqualTo(403)
        assertThat(get("/boat/admin/smallerVersions", asAdmin).body()).contains("Smaller versions", "BALANCED")
        assertThat(get("/boat/admin/backup", asAdmin).body()).contains("./exportLibrary")
        assertThat(get("/boat/admin/exportLibrary", asUser).statusCode()).isEqualTo(403)
        // the library of the tests has no titles, the page tells so instead of an empty file
        assertThat(get("/boat/admin/exportLibrary", asAdmin).body()).contains("no backup written")
        // only an admin restarts boat
        assertThat(post("/boat/admin/restart", emptyMap(), asUser).statusCode()).isEqualTo(403)
        assertThat(post("/boat/admin/restartNow", emptyMap(), asUser).statusCode()).isEqualTo(403)
        assertThat(post("/boat/admin/transferPriority", mapOf("id" to "a", "prioritized" to "true"), asUser).statusCode()).isEqualTo(403)
        assertThat(post("/boat/admin/transferPriority", mapOf("id" to "a", "prioritized" to "true"), asAdmin).location()).isEqualTo("../progress?message=transfer+not+found")
        assertThat(get("/boat/admin/status", asAdmin).location()).isEqualTo("../status")
        assertThat(get("/boat/status", asUser).body()).contains("mode: BOTH", "target folder: ✅").doesNotContain("hosters for downloads")
        assertThat(get("/boat/status", asAdmin).body()).contains("hosters for downloads")
    }

    @Test
    fun shouldAddAUserWhoCanLogInRightAway() {
        val response = post("/boat/admin/addUser", mapOf("username" to " newcomer ", "password" to "newcomer password 1"), asAdmin)

        assertThat(response.statusCode()).isIn(302, 303)
        assertThat(response.location()).contains("added+user")
        assertThat(get("/boat/progress", basic("newcomer", "newcomer password 1")).statusCode()).isEqualTo(200)
        assertThat(get("/boat/admin", basic("newcomer", "newcomer password 1")).statusCode()).isEqualTo(403)
    }

    @Test
    fun shouldQueueRemoveAndClearOverTheForms() {
        val item = MediaItem("The Osugol", year = 2020, type = MediaType.Movie, id = "{tmdb-8}")

        val queued = post("/boat/queueConfirm", mapOf("item" to QueueController.encodeSelection(item)))
        assertThat(queued.statusCode()).isEqualTo(303)
        assertThat(queued.location()).isEqualTo("./progress?message=queued+1+title%28s%29")
        assertThat(queueService.getQueue().map { it.title }).containsExactly("The Osugol")
        assertThat(get("/boat/progress", asUser).body()).contains("The Osugol")

        val removed = post("/boat/queueRemove", mapOf("id" to "The Osugol (2020) {tmdb-8}"))
        assertThat(removed.statusCode()).isEqualTo(303)
        assertThat(queueService.getQueue()).isEmpty()

        queueService.add(MediaItem("Another Osugol"))
        assertThat(post("/boat/queueClear", emptyMap()).statusCode()).isEqualTo(303)
        assertThat(queueService.getQueue()).isEmpty()
    }

    private fun postMultipart(path: String, name: String, value: String, login: String, isFile: Boolean): HttpResponse<String> {
        val body = "--b\r\nContent-Disposition: form-data; name=\"$name\"${if (isFile) "; filename=\"a.txt\"" else ""}\r\n\r\n$value\r\n--b--\r\n"
        val request = request(path, login).header("Content-Type", "multipart/form-data; boundary=b").POST(HttpRequest.BodyPublishers.ofString(body)).build()
        return client.send(request, HttpResponse.BodyHandlers.ofString())
    }

    @Test
    fun shouldQueueTheLibraryAgainFromItsBackup() {
        val movie = rclone.drive.resolve("Movies/E/École (2009) {tmdb-1}.mkv").apply { parentFile.mkdirs(); writeText("x") }
        rclone.drive.resolve("Series-Shows/D/Dobi {tvdb-1}/Season 2/Dobi.S02E01.mkv").apply { parentFile.mkdirs(); writeText("x") }
        assertThat(get("/boat/admin/exportLibrary", asAdmin).body()).contains("1 movie(s), 1 season(s) of 1 series")
        assertThat(get("/boat/admin/downloadBackup", asUser).statusCode()).isEqualTo(403)
        val backup = get("/boat/admin/downloadBackup", asAdmin)
        assertThat(backup.headers().firstValue("Content-Disposition").orElse("")).startsWith("attachment")
        assertThat(postMultipart("/boat/admin/importLibrary", "file", backup.body(), asAdmin, isFile = true).body()).contains("Nothing to queue.")

        movie.delete()
        assertThat(postMultipart("/boat/admin/importLibrary", "file", backup.body(), asUser, isFile = true).statusCode()).isEqualTo(403)
        val preview = postMultipart("/boat/admin/importLibrary", "file", backup.body(), asAdmin, isFile = true).body()
        assertThat(preview).contains("missing: 1 movie(s), 0 season(s)")
        val titles = preview.substringAfter("name=\"titles\" value=\"").substringBefore('"')
        val queued = postMultipart("/boat/admin/queueBackup", "titles", titles, asAdmin, isFile = false)

        assertThat(queued.location()).startsWith("./backup?message=queued+1+movie")
        assertThat(queueService.getQueue()).containsExactly(MediaItem("École", year = 2009, type = MediaType.Movie, id = "{tmdb-1}"))
    }

    @Test
    fun shouldTakeTheBackupOfABigLibrary() {
        // above the 1 MB of a file and the 2 MB of a form field which are the defaults
        val backup = (1..60_000).joinToString("\n") { "Movie | {tmdb-$it} | The Osugol of the Long Name $it (2020)" }
        assertThat(backup.length).isGreaterThan(3 * 1024 * 1024)

        val preview = postMultipart("/boat/admin/importLibrary", "file", backup, asAdmin, isFile = true).body()
        assertThat(preview).contains("missing: 60000 movie(s), 0 season(s)")
        // read completely, but all of them are of the type which wasn't chosen
        val titles = preview.substringAfter("name=\"titles\" value=\"").substringBefore('"')
        val queued = postMultipart("/boat/admin/queueBackup?type=Series", "titles", titles, asAdmin, isFile = false)
        assertThat(queued.location()).startsWith("./backup?message=queued+0+movie")
    }

    @Test
    fun shouldSubscribeAndStopOverTheForms() {
        // the page which asks only shows, the database isn't asked here (FakeWeb answers nothing)
        val ask = get("/boat/subscribe?t=Dobi&y=2017&mid=%7Btvdb-1%7D&s=2", asUser, "Sec-Fetch-Site" to "same-origin")
        assertThat(ask.statusCode()).isEqualTo(200)
        assertThat(ask.body()).contains("Subscribe to S02 of Dobi (2017) [Series]?", "action=\"./subscribeConfirm\"")
        assertThat(subscriptionService.getAll()).isEmpty()

        val subscribed = post("/boat/subscribeConfirm", mapOf("t" to "Dobi", "y" to "2017", "mid" to "{tvdb-1}", "s" to "2"))
        assertThat(subscribed.statusCode()).isEqualTo(303)
        assertThat(subscriptionService.getAll().map { it.id }).containsExactly("{tvdb-1} S02")
        assertThat(get("/boat/progress", asUser).body()).contains("Subscriptions (1)", "Dobi [2017] [Series] S02")

        // only from boat's own pages
        assertThat(post("/boat/subscriptionRemove", mapOf("id" to "{tvdb-1} S02"), asUser, "Sec-Fetch-Site" to "cross-site").statusCode()).isEqualTo(403)
        assertThat(subscriptionService.getAll()).hasSize(1)

        val stopped = post("/boat/subscriptionRemove", mapOf("id" to "{tvdb-1} S02"))
        assertThat(stopped.statusCode()).isEqualTo(303)
        assertThat(subscriptionService.getAll()).isEmpty()
    }

    @Test
    fun shouldRejectChangesStartedByOtherSites() {
        queueService.add(MediaItem("The Osugol"))

        for (site in listOf("cross-site", "same-site", "none")) {
            val response = post("/boat/queueClear", emptyMap(), asUser, "Sec-Fetch-Site" to site)
            assertThat(response.statusCode()).describedAs(site).isEqualTo(403)
            assertThat(response.body()).describedAs(site).isEqualTo("cross site requests are not allowed, open the page directly")
        }
        assertThat(queueService.getQueue()).hasSize(1)

        // the page itself, and clients which don't send the header (curl, the deployment scripts)
        assertThat(post("/boat/queueClear", emptyMap(), asUser, "Sec-Fetch-Site" to "same-origin").statusCode()).isEqualTo(303)
        queueService.add(MediaItem("The Osugol"))
        assertThat(post("/boat/queueClear", emptyMap(), asUser).statusCode()).isEqualTo(303)
        assertThat(queueService.getQueue()).isEmpty()
    }

    @Test
    fun shouldOpenTheEntryPagesFromLinksOfOtherSites() {
        val navigation = arrayOf("Sec-Fetch-Site" to "cross-site", "Sec-Fetch-Mode" to "navigate", "Sec-Fetch-Dest" to "document")

        assertThat(get("/boat/progress", asUser, *navigation).statusCode()).isEqualTo(200)
        assertThat(get("/boat/search", asUser, *navigation).statusCode()).isEqualTo(200)
        // not in a frame of the other site, and no other page
        assertThat(get("/boat/info", asUser, "Sec-Fetch-Site" to "cross-site", "Sec-Fetch-Mode" to "navigate", "Sec-Fetch-Dest" to "iframe").statusCode()).isEqualTo(403)
        assertThat(get("/boat/admin", asAdmin, *navigation).statusCode()).isEqualTo(403)
        // typed urls and bookmarks
        assertThat(get("/boat/admin", asAdmin, "Sec-Fetch-Site" to "none").statusCode()).isEqualTo(200)
    }

    @Test
    fun shouldTakeTheNewTabFormsOfItsOwnPagesOnly() {
        val ownOrigin = "http://localhost:$port"

        val own = post("/boat/queueList", mapOf("qqq" to ""), asUser, "Sec-Fetch-Site" to "cross-site", "Origin" to ownOrigin)
        assertThat(own.statusCode()).isEqualTo(200)
        assertThat(own.body()).contains("Error: nothing to search")

        val foreign = post("/boat/queueList", mapOf("qqq" to ""), asUser, "Sec-Fetch-Site" to "cross-site", "Origin" to "https://other.example")
        assertThat(foreign.statusCode()).isEqualTo(403)
        // only those forms
        assertThat(post("/boat/queueClear", emptyMap(), asUser, "Sec-Fetch-Site" to "cross-site", "Origin" to ownOrigin).statusCode()).isEqualTo(403)
    }

    @Test
    fun shouldRedirectTheOldDebugPage() {
        val response = get("/boat/debug?message=hello", asUser)

        assertThat(response.statusCode()).isEqualTo(301)
        assertThat(response.location()).isEqualTo("./progress?message=hello")
    }

    @Test
    fun shouldAnswerTheBrowsersPreflightWithoutLogin() {
        val response = client.send(request("/boat/info").method("OPTIONS", HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.ofString())

        assertThat(response.statusCode()).isEqualTo(200)
    }

    private companion object {
        const val BROWSER_ACCEPT = "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8"
    }
}
