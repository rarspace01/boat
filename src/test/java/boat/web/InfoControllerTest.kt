package boat.web

import boat.jobs.DownloadMonitor

import boat.web.admin.AdminController
import boat.library.LibraryIndex
import boat.library.CloudFileService
import boat.library.CloudService
import boat.media.MediaItem
import boat.media.MediaProxyService
import boat.queue.QueueService
import boat.subscription.Subscription
import boat.subscription.SubscriptionService
import boat.media.MediaType
import boat.core.Mode
import boat.download.DriveUploader
import boat.hoster.HosterGateway
import boat.download.TransferCommands
import boat.core.ConfigurationService
import boat.jobs.ShutdownService
import boat.transfer.TransferService
import boat.search.TorrentSearchEngine
import boat.search.TorrentSearchEngineService
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken
import org.springframework.security.core.authority.SimpleGrantedAuthority

/** The status page `/boat/info`. */
internal class InfoControllerTest {

    private val torrentSearchEngineService: TorrentSearchEngineService = mockk(relaxed = true)
    private val cloudService: CloudService = mockk(relaxed = true)
    private val mediaProxyService: MediaProxyService = mockk(relaxed = true)
    private val hosterGateway: HosterGateway = mockk(relaxed = true)
    private val driveUploader: DriveUploader = mockk(relaxed = true)
    private val transferCommands: TransferCommands = mockk(relaxed = true)
    private val queueService: QueueService = mockk(relaxed = true)
    private val libraryIndex: LibraryIndex = mockk(relaxed = true)
    private val transferService: TransferService = mockk(relaxed = true)
    private val configurationService: ConfigurationService = mockk(relaxed = true)
    private val shutdownService: ShutdownService = mockk(relaxed = true)
    private val subscriptionService: SubscriptionService = mockk(relaxed = true)

    private val infoController = InfoController(
        torrentSearchEngineService, cloudService, hosterGateway, driveUploader, transferCommands, queueService, libraryIndex,
        transferService, configurationService, shutdownService, subscriptionService,
    )

    private fun engine(name: String): TorrentSearchEngine = mockk(relaxed = true) { every { this@mockk.toString() } returns name }

    @BeforeEach
    fun setUp() {
        val active = engine("ActiveEngine")
        val blocked = engine("BlockedEngine")
        val inactive = engine("SleepingEngine")
        every { torrentSearchEngineService.getActiveSearchEngines() } returns listOf(active)
        every { torrentSearchEngineService.inActiveSearchEngines } returns listOf(inactive, blocked)
        every { torrentSearchEngineService.blockedSearchEngines } returns listOf(blocked)
        every { configurationService.getServiceMode() } returns Mode.SEARCH
        every { driveUploader.transfersWithUploadStatus } returns emptyList()
        every { hosterGateway.getRemainingTrafficInMBByHoster() } returns mapOf("HosterA" to 2048.0)
        every { transferService.getAll() } returns emptyList()
        every { queueService.getQueue() } returns emptyList()
    }

    @Test
    fun shouldShowTheStateOfTheServices() {
        every { cloudService.isTargetFolderReady } returns true
        every { libraryIndex.isFilled } returns false
        every { cloudService.freeSpaceInBytes } returns 3L * 1024 * 1024 * 1024

        val page = infoController.info("Done <now>")

        assertThat(page).contains(
            "<b>Done &lt;now&gt;</b>",
            "MODE: SEARCH",
            "target folder: ✅",
            "search Cache: ❌",
            "ActiveSearchEngines: [ActiveEngine]",
            "InActiveSearchEngines: [SleepingEngine]",
            "BlockedSearchEngines: [BlockedEngine]",
            "TrafficLeft: HosterA: 2.00 GiB",
            "SpaceLeft: 3.00 GiB",
            "Transfers [0]: []",
        )
        assertThat(page).doesNotContain("./admin")
        verify { driveUploader.refreshTransfersWithUploadStatus() }
    }

    @Test
    fun shouldLinkTheAdminPageForAdminsOnly() {
        every { cloudService.freeSpaceInBytes } returns null
        val admin = UsernamePasswordAuthenticationToken("admin", null, listOf(SimpleGrantedAuthority("ROLE_${AdminController.ADMIN_ROLE}")))

        val page = infoController.info(null, admin)

        assertThat(page).contains("<a href=\"./admin\">Admin</a>", "SpaceLeft: unknown", "target folder: ❌")
        assertThat(page).doesNotContain("<b></b>")
    }

    @Test
    fun shouldListTheSubscriptionsWithAButtonToStopEach() {
        val checked = Subscription.of(MediaItem("Dobi", year = 2017, type = MediaType.Series, id = "{tvdb-1}", season = 2))!!
            .copy(lastCheckedAt = java.time.Instant.parse("2026-12-19T12:00:00Z"), episodes = 10, aired = 6, inLibrary = 5)
        val new = Subscription.of(MediaItem("Other <b>", type = MediaType.Series, id = "{tmdb-2}", season = 1))!!
        every { subscriptionService.getAll() } returns listOf(checked, new)

        val page = infoController.info("")

        assertThat(page).contains("Subscriptions [2]:", "Dobi [2017] [Series] S02", "6/10 aired, 5 in the library · checked 2026-12-19", "Other &lt;b&gt; [Series] S01", "not checked yet")
        assertThat(page).contains(
            "<form action=\"./subscriptionRemove\" method=\"post\" class=\"transfer-control\" onsubmit=\"${WebPages.CONFIRM_STOP_SUBSCRIPTION_SCRIPT}\">" +
                    "<input type=\"hidden\" name=\"id\" value=\"{tvdb-1} S02\">",
        )
    }

    @Test
    fun shouldListTheQueue() {
        every { queueService.getQueue() } returns listOf(MediaItem("The Osugol", year = 2020))

        assertThat(infoController.info("")).contains("The Osugol")
    }
}
