package boat.web

import boat.download.TransferCommands
import boat.jobs.ShutdownService
import boat.media.MediaItem
import boat.media.MediaType
import boat.queue.QueueService
import boat.subscription.Subscription
import boat.subscription.SubscriptionService
import boat.transfer.Transfer
import boat.transfer.TransferService
import boat.transfer.TransferStatus
import boat.web.admin.AdminController
import io.mockk.every
import io.mockk.mockk
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken
import org.springframework.security.core.authority.SimpleGrantedAuthority
import org.springframework.security.core.context.SecurityContextHolder
import java.time.Duration

/** The progress page `/boat/progress`: the transfers of all users, the queue and the subscriptions. */
internal class ProgressControllerTest {

    private val transferCommands: TransferCommands = mockk(relaxed = true)
    private val queueService: QueueService = mockk(relaxed = true)
    private val transferService: TransferService = mockk(relaxed = true)
    private val subscriptionService: SubscriptionService = mockk(relaxed = true)
    private val controller = ProgressController(transferCommands, queueService, transferService, mockk<ShutdownService>(relaxed = true), subscriptionService)

    @BeforeEach
    fun setUp() {
        every { transferService.getAll() } returns emptyList()
        every { queueService.getQueue() } returns emptyList()
        every { subscriptionService.getAll() } returns emptyList()
    }

    @Test
    fun shouldGroupTheTransfersByWhatTheyWaitFor() {
        every { transferService.getAll() } returns listOf(
            Transfer(mediaTitle = "Kolu Pabi", hosterName = "Kolu.Pabi.S01E02.1080p", source = "Torbox",
                transferStatus = TransferStatus.DOWNLOADING_TO_MULTIHOSTER, progressInPercentage = 0.45, eta = Duration.ofMinutes(12)),
            Transfer(hosterName = "Daca.2021.1080p", source = "Premiumize", transferStatus = TransferStatus.READY_TO_BE_DOWNLOADED),
            Transfer(hosterName = "Fake.S01E03", source = "Torbox", transferStatus = TransferStatus.ERROR,
                feedbackMessage = "no video in the files, a fake: setup.exe"),
        )

        val page = controller.progress(null)

        assertThat(page).contains(
            "Downloading (1)", "<strong>Kolu Pabi</strong>", "Kolu.Pabi.S01E02.1080p", "Downloading at the hoster · 45% · about 12 min",
            "<progress max=\"100\" value=\"45.0\">",
            "Waiting (1)", "Ready at the hoster, waits for the upload to the library",
            "Failed or removed (1)", "class=\"warn\">Failed", "no video in the files, a fake: setup.exe",
            "1 downloading · 1 waiting · 1 failed",
        )
        assertThat(page.indexOf("Downloading (1)")).isLessThan(page.indexOf("Waiting (1)"))
        assertThat(page.indexOf("Waiting (1)")).isLessThan(page.indexOf("Failed or removed (1)"))
    }

    @Test
    fun shouldNameTheHosterOfATransferToTheAdminsOnly() {
        every { transferService.getAll() } returns listOf(
            Transfer(hosterName = "Daca.2021.1080p", source = "Torbox", transferStatus = TransferStatus.ADDED),
            Transfer(hosterName = "Kolu.Pabi.S01E02", source = "Premiumize", transferStatus = TransferStatus.SERVER_ERROR),
        )
        val admin = UsernamePasswordAuthenticationToken("admin", null, listOf(SimpleGrantedAuthority("ROLE_${AdminController.ADMIN_ROLE}")))

        val page = controller.progress(null)

        assertThat(page).contains("Waiting for the hoster<", "The hoster didn't take it, it is tried again<").doesNotContain("Torbox", "Premiumize")
        assertThat(controller.progress(null, admin)).contains("Waiting for the hoster (Torbox)", "The hoster didn't take it, it is tried again (Premiumize)")
    }

    @Test
    fun shouldReloadItselfOnlyWhileSomethingChanges() {
        every { transferService.getAll() } returns listOf(Transfer(hosterName = "a", transferStatus = TransferStatus.DOWNLOADING_TO_MULTIHOSTER))
        assertThat(controller.progress("Added a")).contains("<meta http-equiv=\"refresh\" content=\"30; url=./progress\">", "Added a")

        every { transferService.getAll() } returns listOf(Transfer(hosterName = "a", transferStatus = TransferStatus.ERROR))
        assertThat(controller.progress(null)).doesNotContain("http-equiv=\"refresh\"")
    }

    @Test
    fun shouldUpdateTheRunningDownloadsMoreOftenThanThePage() {
        every { transferService.getAll() } returns listOf(
            Transfer(hosterName = "Daca.2021.1080p", source = "Torbox", transferStatus = TransferStatus.UPLOADING_TO_DRIVE, progressInPercentage = 0.44),
            Transfer(hosterName = "Kolu.Pabi.S01E02", source = "Torbox", transferStatus = TransferStatus.READY_TO_BE_DOWNLOADED),
        )

        val page = controller.progress(null)

        assertThat(page).contains(
            "<meta http-equiv=\"refresh\" content=\"30; url=./progress\">",
            "<div id=\"downloading\"><h2>Downloading (1)</h2>",
            "<script>${ProgressController.DOWNLOADING_REFRESH_SCRIPT}</script>",
            "The downloads update themselves every 10 s, the page every 30 s.",
        )
        assertThat(ProgressController.DOWNLOADING_REFRESH_SCRIPT).contains("fetch('./progress/downloading'", ",10000)")
        // the waiting transfers are outside of the section the script replaces
        assertThat(page.indexOf("Waiting (1)")).isGreaterThan(page.indexOf("</div><script>"))
    }

    @Test
    fun shouldGiveTheSectionOfTheRunningDownloadsForItsUpdate() {
        every { transferService.getAll() } returns listOf(
            Transfer(hosterName = "Daca.2021.1080p", source = "Torbox", transferStatus = TransferStatus.UPLOADING_TO_DRIVE, progressInPercentage = 0.44),
            Transfer(hosterName = "Kolu.Pabi.S01E02", source = "Torbox", transferStatus = TransferStatus.READY_TO_BE_DOWNLOADED),
        )
        val admin = UsernamePasswordAuthenticationToken("admin", null, listOf(SimpleGrantedAuthority("ROLE_${AdminController.ADMIN_ROLE}")))

        val section = controller.downloading()

        assertThat(section).startsWith("<div id=\"downloading\"><h2>Downloading (1)</h2>").endsWith("</div>")
            .contains("Daca.2021.1080p", "44%").doesNotContain("Kolu.Pabi.S01E02", "Torbox", "<html")
        every { transferService.getAll() } returns listOf(Transfer(hosterName = "Daca.2021.1080p", source = "Torbox", transferStatus = TransferStatus.DOWNLOADING_TO_MULTIHOSTER))
        assertThat(controller.downloading(admin)).contains("(Torbox)")
        assertThat(controller.downloading()).doesNotContain("Torbox")

        // nothing downloads any more: the script removes the section and stops
        every { transferService.getAll() } returns listOf(Transfer(hosterName = "Kolu.Pabi.S01E02", transferStatus = TransferStatus.READY_TO_BE_DOWNLOADED))
        assertThat(controller.downloading()).isEmpty()
        assertThat(controller.progress(null)).doesNotContain("<script>", "id=\"downloading\"").contains("This page updates itself every 30 s.")
    }

    @Test
    fun shouldSayWhenNothingIsDownloading() {
        val page = controller.progress(null)

        assertThat(page).contains("Nothing is downloading.", "The queue is empty.", "No subscriptions.", "aria-current=\"page\">Progress")
        assertThat(page).doesNotContain("Clear queue", "http-equiv=\"refresh\"")
    }

    @Test
    fun shouldLinkTheAdminPagesForAdminsOnly() {
        val admin = UsernamePasswordAuthenticationToken("admin", null, listOf(SimpleGrantedAuthority("ROLE_${AdminController.ADMIN_ROLE}")))

        val adminPage = controller.progress(null, admin)
        assertThat(adminPage).contains("<a href=\"./admin/status\">System status</a>")
        // in the header, next to the sections
        assertThat(adminPage.substringAfter("<header>").substringBefore("</header>"))
            .contains("<a href=\"./progress\" aria-current=\"page\">Progress</a><a href=\"./admin\">Admin</a>")
        assertThat(controller.progress(null)).doesNotContain("./admin")
    }

    @Test
    fun shouldLinkTheAdminPagesInTheHeaderOfEveryPageForTheAdminOfTheRequest() {
        val admin = UsernamePasswordAuthenticationToken("admin", null, listOf(SimpleGrantedAuthority("ROLE_${AdminController.ADMIN_ROLE}")))
        val user = UsernamePasswordAuthenticationToken("user", null, listOf(SimpleGrantedAuthority("ROLE_USER")))
        try {
            SecurityContextHolder.getContext().authentication = admin
            assertThat(WebPages.webPage("Search", boat.web.html.Section.SEARCH) {}.substringBefore("</header>")).contains("<a href=\"./admin\">Admin</a>")
            SecurityContextHolder.getContext().authentication = user
            assertThat(WebPages.webPage("Search", boat.web.html.Section.SEARCH) {}).doesNotContain("./admin")
        } finally {
            SecurityContextHolder.clearContext()
        }
        // outside of a request
        assertThat(WebPages.webPage("Search", boat.web.html.Section.SEARCH) {}).doesNotContain("./admin")
    }

    @Test
    fun shouldListTheSubscriptionsWithAButtonToStopEach() {
        val checked = Subscription.of(MediaItem("Dobi", year = 2017, type = MediaType.Series, id = "{tvdb-1}", season = 2))!!
            .copy(lastCheckedAt = java.time.Instant.parse("2026-12-19T12:00:00Z"), episodes = 10, aired = 6, inLibrary = 5)
        val new = Subscription.of(MediaItem("Other <b>", type = MediaType.Series, id = "{tmdb-2}", season = 1))!!
        every { subscriptionService.getAll() } returns listOf(checked, new)

        val page = controller.progress("")

        assertThat(page).contains("Subscriptions (2)", "Dobi [2017] [Series] S02", "6/10 aired, 5 in the library · checked 2026-12-19", "Other &lt;b&gt; [Series] S01", "not checked yet")
        assertThat(page).contains(
            "<form action=\"./subscriptionRemove\" method=\"post\" onsubmit=\"${WebPages.CONFIRM_STOP_SUBSCRIPTION_SCRIPT}\">" +
                    "<input type=\"hidden\" name=\"id\" value=\"{tvdb-1} S02\">",
        )
        assertThat(page).doesNotContain("<div class=\"banner\"")
    }

    @Test
    fun shouldListTheQueueWithAButtonToClearIt() {
        every { queueService.getQueue() } returns listOf(MediaItem("The Osugol", year = 2020))

        assertThat(controller.progress("")).contains("Queue (1)", "The Osugol [2020]", "./queueRemove", "Clear queue", "1 in the queue")
    }

    @Test
    fun shouldSendTheFormerInfoPageToTheProgress() {
        val response = controller.infoRedirect("done")

        assertThat(response.statusCode).isEqualTo(HttpStatus.SEE_OTHER)
        assertThat(response.headers.getFirst(HttpHeaders.LOCATION)).isEqualTo("./progress?message=done")
        assertThat(controller.debugRedirect(null).headers.getFirst(HttpHeaders.LOCATION)).isEqualTo("./progress")
    }

    @Test
    fun shouldGoBackToTheProgressAfterARestart() {
        every { transferCommands.restartTransfer("t1") } returns "restarted t1"

        assertThat(controller.restartTransfer("t1").headers.getFirst(HttpHeaders.LOCATION)).isEqualTo("./progress?message=restarted+t1")
    }
}
