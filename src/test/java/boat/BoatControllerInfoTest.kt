package boat

import boat.admin.AdminController
import boat.library.LibraryIndex
import boat.library.CloudFileService
import boat.library.CloudService
import boat.info.MediaItem
import boat.info.MediaProxyService
import boat.info.QueueService
import boat.model.Mode
import boat.multifileHoster.MultifileHosterService
import boat.services.ConfigurationService
import boat.services.ShutdownService
import boat.services.TransferService
import boat.torrent.TorrentSearchEngine
import boat.torrent.TorrentSearchEngineService
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken
import org.springframework.security.core.authority.SimpleGrantedAuthority

/** The status page `/boat/info`. */
internal class BoatControllerInfoTest {

    private val torrentSearchEngineService: TorrentSearchEngineService = mockk(relaxed = true)
    private val cloudService: CloudService = mockk(relaxed = true)
    private val mediaProxyService: MediaProxyService = mockk(relaxed = true)
    private val multifileHosterService: MultifileHosterService = mockk(relaxed = true)
    private val queueService: QueueService = mockk(relaxed = true)
    private val libraryIndex: LibraryIndex = mockk(relaxed = true)
    private val transferService: TransferService = mockk(relaxed = true)
    private val configurationService: ConfigurationService = mockk(relaxed = true)
    private val shutdownService: ShutdownService = mockk(relaxed = true)

    private val controller = BoatController(
        torrentSearchEngineService, cloudService, mediaProxyService, multifileHosterService, queueService,
        libraryIndex, transferService, configurationService, shutdownService, mockk(relaxed = true),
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
        every { multifileHosterService.activeTorrents } returns emptyList()
        every { multifileHosterService.getRemainingTrafficInMBByHoster() } returns mapOf("HosterA" to 2048.0)
        every { transferService.getAll() } returns emptyList()
        every { queueService.getQueue() } returns emptyList()
    }

    @Test
    fun shouldShowTheStateOfTheServices() {
        every { cloudService.isTargetFolderReady } returns true
        every { libraryIndex.isFilled } returns false
        every { cloudService.freeSpaceInBytes } returns 3L * 1024 * 1024 * 1024

        val page = controller.info("Done <now>")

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
        verify { multifileHosterService.refreshTorrents() }
    }

    @Test
    fun shouldLinkTheAdminPageForAdminsOnly() {
        every { cloudService.freeSpaceInBytes } returns null
        val admin = UsernamePasswordAuthenticationToken("admin", null, listOf(SimpleGrantedAuthority("ROLE_${AdminController.ADMIN_ROLE}")))

        val page = controller.info(null, admin)

        assertThat(page).contains("<a href=\"./admin\">Admin</a>", "SpaceLeft: unknown", "target folder: ❌")
        assertThat(page).doesNotContain("<b></b>")
    }

    @Test
    fun shouldListTheQueue() {
        every { queueService.getQueue() } returns listOf(MediaItem("The Osugol", year = 2020))

        assertThat(controller.info("")).contains("The Osugol")
    }
}
