package boat.web.admin

import boat.core.ConfigurationService
import boat.core.Mode
import boat.hoster.HosterGateway
import boat.library.CloudService
import boat.library.LibraryIndex
import boat.search.TorrentSearchEngine
import boat.search.TorrentSearchEngineService
import io.mockk.every
import io.mockk.mockk
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

/** The system status `/boat/admin/status`, which was on the info page before. */
internal class StatusControllerTest {

    private val torrentSearchEngineService: TorrentSearchEngineService = mockk(relaxed = true)
    private val cloudService: CloudService = mockk(relaxed = true)
    private val hosterGateway: HosterGateway = mockk(relaxed = true)
    private val libraryIndex: LibraryIndex = mockk(relaxed = true)
    private val configurationService: ConfigurationService = mockk(relaxed = true)
    private val controller = StatusController(torrentSearchEngineService, cloudService, hosterGateway, libraryIndex, configurationService)

    private fun engine(name: String): TorrentSearchEngine = mockk(relaxed = true) { every { this@mockk.toString() } returns name }

    @Test
    fun shouldShowTheStateOfTheServices() {
        val active = engine("ActiveEngine")
        val blocked = engine("BlockedEngine")
        val inactive = engine("SleepingEngine")
        every { torrentSearchEngineService.getActiveSearchEngines() } returns listOf(active)
        every { torrentSearchEngineService.inActiveSearchEngines } returns listOf(inactive, blocked)
        every { torrentSearchEngineService.blockedSearchEngines } returns listOf(blocked)
        every { configurationService.getServiceMode() } returns Mode.SEARCH
        every { hosterGateway.getRemainingTrafficInMBByHoster() } returns mapOf("HosterA" to 2048.0)
        every { hosterGateway.hosterTransfers } returns emptyList()
        every { cloudService.isTargetFolderReady } returns true
        every { libraryIndex.isFilled } returns false
        every { cloudService.freeSpaceInBytes } returns 3L * 1024 * 1024 * 1024

        assertThat(controller.status()).contains(
            "MODE: SEARCH", "target folder: ✅", "search Cache: ❌", "ActiveSearchEngines: [ActiveEngine]",
            "InActiveSearchEngines: [SleepingEngine]", "BlockedSearchEngines: [BlockedEngine]", "TrafficLeft: HosterA: 2.00 GiB",
            "SpaceLeft: 3.00 GiB", "Torrents at the hosters: 0",
        )
        // laid out like the other pages, one folder further down
        assertThat(controller.status()).contains("<a href=\"../progress\">Progress</a>", "<a href=\"../admin\" aria-current=\"page\">Admin</a>")
            // the way back to the admin page is the header
            .doesNotContain("Back to admin")
    }

    @Test
    fun shouldShowWhatIsUnknown() {
        every { cloudService.freeSpaceInBytes } returns null
        every { hosterGateway.hosterTransfers } throws IllegalStateException("hoster down")

        assertThat(controller.status()).contains("SpaceLeft: unknown", "target folder: ❌", "Torrents at the hosters: unknown")
    }
}
