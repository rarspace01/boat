package boat.web

import boat.download.TransferCommands
import boat.jobs.DownloadMonitor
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
import io.mockk.verify
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken
import org.springframework.security.core.authority.SimpleGrantedAuthority
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import java.time.Duration

/** The progress page `/boat/progress`: the transfers of all users, the queue and the subscriptions. */
internal class ProgressControllerTest {

    private val transferCommands: TransferCommands = mockk(relaxed = true)
    private val queueService: QueueService = mockk(relaxed = true)
    private val transferService: TransferService = mockk(relaxed = true)
    private val subscriptionService: SubscriptionService = mockk(relaxed = true)
    private val jobs: DownloadMonitor = mockk(relaxed = true)
    private val controller = ProgressController(transferCommands, queueService, transferService, mockk<ShutdownService>(relaxed = true), subscriptionService, jobs)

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
            "Downloading at the hoster (1)", "<strong>Kolu Pabi</strong>", "Kolu.Pabi.S01E02.1080p", "Downloading at the hoster · 45% · about 12 min",
            "<progress max=\"100\" value=\"45.0\">",
            "Uploading to the library (1)", "Ready at the hoster, waits for the upload to the library",
            "Failed or removed (1)", "class=\"warn\">Failed", "no video in the files, a fake: setup.exe",
            "1 ready to upload · 1 downloading · 1 failed",
        )
        assertThat(page.indexOf("Uploading to the library (1)")).isLessThan(page.indexOf("Downloading at the hoster (1)"))
        assertThat(page.indexOf("Downloading at the hoster (1)")).isLessThan(page.indexOf("Failed or removed (1)"))
        assertThat(page).doesNotContain("Waiting for a hoster")
    }

    @Test
    fun shouldShowTheTransfersWaitingForTrafficApart() {
        every { transferService.getAll() } returns listOf(Transfer(hosterName = "Daca.2021.1080p", transferStatus = TransferStatus.WAITING_FOR_TRAFFIC))

        assertThat(controller.progress(null)).contains(
            "1 waiting for traffic", "Waiting for traffic at the hoster (1)", "Ready at the hoster, waits until it has enough traffic again",
        )
    }

    @Test
    fun shouldShowTheRunningUploadBeforeThoseWaitingForTheirsOldestFirst() {
        fun transfer(name: String, status: TransferStatus, updated: String) =
            Transfer(hosterName = name, transferStatus = status, progressInPercentage = 0.5, updated = java.time.Instant.parse(updated))
        every { transferService.getAll() } returns listOf(
            transfer("Waiting.Release", TransferStatus.ADDED, "2026-01-01T00:00:00Z"),
            transfer("Newer.Release", TransferStatus.READY_TO_BE_DOWNLOADED, "2026-01-03T00:00:00Z"),
            transfer("Older.Release", TransferStatus.READY_TO_BE_DOWNLOADED, "2026-01-02T00:00:00Z"),
            transfer("Running.Release", TransferStatus.UPLOADING_TO_DRIVE, "2026-01-04T00:00:00Z"),
        )

        val page = controller.progress(null)

        assertThat(page).contains("1 uploading · 2 ready to upload · 1 waiting")
        assertThat(page).containsSubsequence(
            "Uploading to the library (3)", "Running.Release", "Older.Release", "Newer.Release", "Waiting for a hoster (1)", "Waiting.Release",
        )
        // only the running upload has a progress
        assertThat(page).containsOnlyOnce("<progress")
    }

    @Test
    fun shouldNameTheHosterOfATransferToTheAdminsOnly() {
        every { transferService.getAll() } returns listOf(
            Transfer(hosterName = "Daca.2021.1080p", source = "Torbox", transferStatus = TransferStatus.ADDED),
            Transfer(hosterName = "Kolu.Pabi.S01E02", source = "Premiumize", transferStatus = TransferStatus.SERVER_ERROR),
            Transfer(hosterName = "Osugol.2020.1080p", source = "Alldebrid", transferStatus = TransferStatus.UPLOADING_TO_DRIVE),
        )
        val admin = UsernamePasswordAuthenticationToken("admin", null, listOf(SimpleGrantedAuthority("ROLE_${AdminController.ADMIN_ROLE}")))

        val page = controller.progress(null)

        assertThat(page).contains("Waiting for the hoster<", "The hoster didn't take it, it is tried again<")
            .doesNotContain("Torbox", "Premiumize", "Alldebrid")
        assertThat(controller.progress(null, admin)).contains("Waiting for the hoster (Torbox)", "The hoster didn't take it, it is tried again (Premiumize)",
            "Uploading to the library (Alldebrid)", "· hoster Alldebrid ·")
    }

    @Test
    fun shouldOfferThePriorityToTheAdminsAndShowThePrioritizedFirst() {
        val admin = UsernamePasswordAuthenticationToken("admin", null, listOf(SimpleGrantedAuthority("ROLE_${AdminController.ADMIN_ROLE}")))
        fun page(vararg transfers: Transfer): String {
            every { transferService.getAll() } returns transfers.toList()
            return controller.progress(null, admin)
        }
        val normal = Transfer(id = "t-1", hosterName = "Daca.2021.1080p", transferStatus = TransferStatus.READY_TO_BE_DOWNLOADED, updated = java.time.Instant.EPOCH)
        val first = Transfer(id = "t-2", hosterName = "Kolu.Pabi.S01E02", transferStatus = TransferStatus.READY_TO_BE_DOWNLOADED, prioritized = true)

        assertThat(page(normal, first)).containsSubsequence(
            "Kolu.Pabi.S01E02", "· prioritized", "value=\"t-2\"><input type=\"hidden\" name=\"prioritized\" value=\"false\">", "Remove the priority",
            "Daca.2021.1080p", "value=\"t-1\"><input type=\"hidden\" name=\"prioritized\" value=\"true\">", "Prioritize<",
        )
        assertThat(controller.progress(null)).contains("· prioritized").doesNotContain("transferPriority")
        // nothing to bring forward
        assertThat(page(normal.copy(transferStatus = TransferStatus.UPLOADING_TO_DRIVE), first.copy(transferStatus = TransferStatus.ERROR)))
            .doesNotContain("transferPriority")
    }

    @Test
    fun shouldGoBackToTheProgressPageAfterPrioritizing() {
        every { transferCommands.prioritizeTransfer("t-1", true) } returns "Daca goes before the others now"

        val response = controller.prioritizeTransfer("t-1", true)

        assertThat(response.statusCode).isEqualTo(HttpStatus.SEE_OTHER)
        assertThat(response.headers.getFirst(HttpHeaders.LOCATION)).isEqualTo("../progress?message=Daca+goes+before+the+others+now")
    }

    @Test
    fun shouldReloadItselfOnlyWhileSomethingChanges() {
        every { transferService.getAll() } returns listOf(Transfer(hosterName = "a", transferStatus = TransferStatus.DOWNLOADING_TO_MULTIHOSTER))
        assertThat(controller.progress("Added a")).contains("<meta http-equiv=\"refresh\" content=\"30; url=./progress\">", "Added a")

        every { transferService.getAll() } returns listOf(Transfer(hosterName = "a", transferStatus = TransferStatus.ERROR))
        assertThat(controller.progress(null)).doesNotContain("http-equiv=\"refresh\"")
    }

    @Test
    fun shouldUpdateTheTransfersMoreOftenThanThePageWhileOneIsDownloadingOrWaiting() {
        listOf(TransferStatus.UPLOADING_TO_DRIVE, TransferStatus.READY_TO_BE_DOWNLOADED, TransferStatus.ADDED).forEach { status ->
            every { transferService.getAll() } returns listOf(Transfer(hosterName = "Daca.2021.1080p", transferStatus = status))

            assertThat(controller.progress(null)).contains(
                "<meta http-equiv=\"refresh\" content=\"30; url=./progress\">",
                "<script>${ProgressController.TRANSFERS_REFRESH_SCRIPT}</script>",
                "The transfers and the queue update themselves every 10 s, the page every 30 s.",
            )
        }
        assertThat(ProgressController.TRANSFERS_REFRESH_SCRIPT).contains("fetch('./progress/transfers'", ",10000)")

        every { transferService.getAll() } returns listOf(Transfer(hosterName = "Daca.2021.1080p", transferStatus = TransferStatus.ERROR))
        assertThat(controller.progress(null)).contains("id=\"transfers\"").doesNotContain("<script>", "update themselves")
    }

    @Test
    fun shouldGiveTheTransfersAndTheQueueForTheirUpdate() {
        every { transferService.getAll() } returns listOf(
            Transfer(hosterName = "Daca.2021.1080p", source = "Torbox", transferStatus = TransferStatus.DOWNLOADING_TO_MULTIHOSTER, progressInPercentage = 0.44),
            Transfer(hosterName = "Kolu.Pabi.S01E02", source = "Torbox", transferStatus = TransferStatus.READY_TO_BE_DOWNLOADED),
        )
        every { queueService.getQueue() } returns listOf(MediaItem("The Osugol", year = 2020))
        val admin = UsernamePasswordAuthenticationToken("admin", null, listOf(SimpleGrantedAuthority("ROLE_${AdminController.ADMIN_ROLE}")))

        val section = controller.transfers().body!!

        assertThat(section).startsWith("<div id=\"transfers\" data-etag=\"W/&quot;").endsWith("</div>")
            .contains("1 ready to upload · 1 downloading · 1 in the queue", "Downloading at the hoster (1)", "44%", "Uploading to the library (1)", "Kolu.Pabi.S01E02", "Queue (1)", "The Osugol [2020]")
            .doesNotContain("Torbox", "<html", "Subscriptions")
        // the page has the same section, so its first update is answered with 304 already
        assertThat(controller.progress(null)).contains(section)
        assertThat(controller.transfers(admin).body).contains("(Torbox)")
    }

    @Test
    fun shouldGiveTheTransfersOnlyIfTheyChanged() {
        val mockMvc = MockMvcBuilders.standaloneSetup(controller).build()
        val first = Transfer(hosterName = "Daca.2021.1080p", transferStatus = TransferStatus.DOWNLOADING_TO_MULTIHOSTER, progressInPercentage = 0.44)
        val second = Transfer(hosterName = "Kolu.Pabi.S01E02", transferStatus = TransferStatus.READY_TO_BE_DOWNLOADED)
        every { transferService.getAll() } returns listOf(first, second)
        val etag = mockMvc.perform(get("/boat/progress/transfers")).andReturn().response.getHeader(HttpHeaders.ETAG)!!
        fun update() = mockMvc.perform(get("/boat/progress/transfers").header(HttpHeaders.IF_NONE_MATCH, etag)).andReturn().response

        assertThat(update().status).isEqualTo(304)
        assertThat(update().contentAsString).isEmpty()

        // a deleted transfer is a change too
        every { transferService.getAll() } returns listOf(first)
        assertThat(update().status).isEqualTo(200)
        every { transferService.getAll() } returns listOf(first.copy(progressInPercentage = 0.45), second)
        assertThat(update().contentAsString).contains("45%")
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
        // in the header, next to the sections
        assertThat(adminPage.substringAfter("<header>").substringBefore("</header>"))
            .contains("<a href=\"./progress\" aria-current=\"page\">Progress</a><a href=\"./status\">Status</a><a href=\"./admin\">Admin</a>")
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
        verify(exactly = 1) { jobs.requestSync() }
    }

    @Test
    fun shouldShowOnlyTheNextEntriesOfALongQueue() {
        val queue = (1..250).map { MediaItem("Osugol $it") }

        val html = ProgressController.Companion.TransfersSection(emptyList(), queue, forAdmin = false).html

        assertThat(html).contains("Queue (250)", "250 in the queue", "Osugol 200", "and 50 more").doesNotContain("Osugol 201")
    }
}
