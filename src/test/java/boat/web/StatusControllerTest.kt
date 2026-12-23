package boat.web

import boat.core.ConfigurationService
import boat.core.ExternalTools
import boat.core.Mode
import boat.hoster.HosterCounts
import boat.hoster.HosterGateway
import boat.hoster.HosterStatistics
import boat.hoster.HosterTransfer
import boat.library.CloudService
import boat.library.LibraryIndex
import boat.media.MediaCache
import boat.media.MediaProxyService
import boat.search.TorrentSearchEngine
import boat.search.TorrentSearchEngineService
import boat.web.StatusController.Companion.cacheStatistics
import boat.web.StatusController.Companion.caches
import boat.web.StatusController.Companion.searchCache
import boat.web.StatusController.Companion.searchEngineTimes
import boat.web.html.html
import io.mockk.every
import io.mockk.mockk
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken
import org.springframework.security.core.authority.SimpleGrantedAuthority
import java.time.Duration
import java.time.Instant

/** The status page `/boat/status` for all users, the hosters by name only for the admins. */
internal class StatusControllerTest {

    private val torrentSearchEngineService: TorrentSearchEngineService = mockk(relaxed = true) { every { responseTimes } returns null }
    private val cloudService: CloudService = mockk(relaxed = true)
    private val hosterGateway: HosterGateway = mockk(relaxed = true)
    private val libraryIndex: LibraryIndex = mockk(relaxed = true) {
        every { lastRefresh } returns null
        every { refreshStartedAt } returns null
    }
    private val configurationService: ConfigurationService = mockk(relaxed = true)
    private val mediaProxyService: MediaProxyService = mockk {
        every { cacheStatistics() } returns MediaCache.Statistics(5, 100, 2, 17, Instant.parse("2026-01-02T03:04:05Z").toEpochMilli())
    }
    private val hosterStatistics: HosterStatistics = mockk { every { all() } returns emptyList() }
    private val externalTools: ExternalTools = mockk {
        every { checks() } returns listOf(
            ExternalTools.Check(ExternalTools.Tool("ffprobe", listOf("-version"), "duplicates"), "ffprobe version 9.1"),
            ExternalTools.Check(ExternalTools.Tool("ffsubsync", listOf("--version"), "syncing subtitles"), null),
        )
    }
    private val controller = StatusController(
        torrentSearchEngineService, cloudService, hosterGateway, libraryIndex, configurationService, mediaProxyService, hosterStatistics, externalTools,
    )
    private val admin = UsernamePasswordAuthenticationToken("dobi", null, listOf(SimpleGrantedAuthority("ROLE_ADMIN")))
    private val user = UsernamePasswordAuthenticationToken("kevu", null, listOf(SimpleGrantedAuthority("ROLE_USER")))

    private fun engine(name: String): TorrentSearchEngine = mockk(relaxed = true) { every { this@mockk.toString() } returns name }

    private fun givenRunningServices() {
        val active = engine("ActiveEngine")
        val blocked = engine("BlockedEngine")
        val inactive = engine("SleepingEngine")
        every { torrentSearchEngineService.getActiveSearchEngines() } returns listOf(active)
        every { torrentSearchEngineService.inActiveSearchEngines } returns listOf(inactive, blocked)
        every { torrentSearchEngineService.blockedSearchEngines } returns listOf(blocked)
        every { configurationService.getServiceMode() } returns Mode.SEARCH
        every { hosterGateway.getRemainingTrafficInMBByHoster() } returns mapOf("HosterA" to 2048.0, "HosterB" to 1024.0)
        every { hosterGateway.hosterTransfers } returns emptyList()
        every { hosterGateway.hosterTransfersWithSizes() } returns emptyList()
        every { cloudService.isTargetFolderReady } returns true
        every { libraryIndex.isFilled } returns false
        every { cloudService.freeSpaceInBytes } returns 3L * 1024 * 1024 * 1024
    }

    @Test
    fun shouldShowTheStateOfTheServices() {
        givenRunningServices()

        assertThat(controller.status(user)).contains(
            "mode: SEARCH", "target folder: ✅", "space left: 3.00 GiB", "filled: ❌", "not built yet since the start",
            "active: [ActiveEngine]", "inactive: [SleepingEngine]", "blocked: [BlockedEngine]", "not measured yet",
            "traffic left: 3.00 GiB", "torrents at the hosters: 0",
            "entries: 5 of 100 (2 expired)", "media items: 17", "oldest entry: 2026-01-02 03:04 UTC",
            "<h3>Caches</h3>", "logins: 10 min 00 s",
            "<h3>Tools</h3>", "ffprobe: ✅ ffprobe version 9.1", "ffsubsync: ❌ not installed, needed for syncing subtitles",
        )
    }

    @Test
    fun shouldShowTheHostersOnlyToTheAdmins() {
        givenRunningServices()

        assertThat(controller.status(user)).doesNotContain("HosterA", "hosters for downloads")
        assertThat(controller.status(admin)).contains("traffic left: 3.00 GiB (HosterA: 2.00 GiB, HosterB: 1.00 GiB)", "hosters for downloads")

        every { hosterGateway.hosterTransfers } returns listOf(HosterTransfer("HosterA", "Dobi.Fana.2020", remoteId = "r-7"))
        every { hosterGateway.hosterTransfersWithSizes() } returns listOf(HosterTransfer("HosterA", "Dobi.Fana.2020", size = "1.40 GiB", remoteId = "r-7"))
        assertThat(controller.status(admin)).contains("<li>HosterTransfer[Dobi.Fana.2020, HosterA, 1.40 GiB, remote r-7]</li>").doesNotContain("<!--")
        assertThat(controller.status(user)).contains("torrents at the hosters: 1").doesNotContain("Dobi.Fana")
    }

    @Test
    fun shouldShowTheAdminsHowTheHostersDownload() {
        givenRunningServices()
        assertThat(controller.status(admin)).doesNotContain("weren't cached")
        every { hosterStatistics.all() } returns listOf(
            HosterCounts("HosterA", added = 9, finished = 6, stalled = 2, failed = 1), HosterCounts("HosterB", added = 3, finished = 1, takenOver = 2, takenOverFinished = 1),
        )

        assertThat(controller.status(admin)).contains(
            "<li>HosterA: 9 added, 6 finished, 2 stalled, 1 failed at the hoster</li>",
            "<li>HosterB: 3 added, 1 finished, 0 stalled, 0 failed at the hoster (2 taken over from another hoster, 1 of them finished)</li>",
        )
        assertThat(controller.status(user)).doesNotContain("HosterA")
        // the page doesn't fail without the counts
        every { hosterStatistics.all() } throws IllegalStateException("no database")
        assertThat(controller.status(admin)).contains("hosters for downloads")
    }

    @Test
    fun shouldBeASectionOfTheHeader() {
        assertThat(controller.status(user)).contains("<a href=\"./status\" aria-current=\"page\">Status</a>").doesNotContain("./admin")
        assertThat(controller.status(admin)).contains("<a href=\"./admin\">Admin</a>")
    }

    @Test
    fun shouldShowWhatIsUnknown() {
        every { cloudService.freeSpaceInBytes } returns null
        every { hosterGateway.hosterTransfers } throws IllegalStateException("hoster down")

        assertThat(controller.status(user)).contains("space left: unknown", "target folder: ❌", "torrents at the hosters: unknown")
    }

    @Test
    fun shouldSendTheOldAdminStatusPageHere() {
        val response = controller.adminStatusRedirect()

        assertThat(response.statusCode).isEqualTo(HttpStatus.MOVED_PERMANENTLY)
        assertThat(response.headers.getFirst(HttpHeaders.LOCATION)).isEqualTo("../status")
    }

    @Test
    fun shouldListTheCachesWithTheirTtl() {
        assertThat(html { caches() }).contains("torrents at the hosters: 10.0 s", "free space: 10 min 00 s")
    }

    @Test
    fun shouldShowTheResponseTimesOfTheSearchEngines() {
        assertThat(html { searchEngineTimes(null) }).contains("not measured yet")

        val times = TorrentSearchEngineService.ResponseTimes(
            Instant.parse("2026-01-02T03:04:00Z"), listOf(TorrentSearchEngineService.ResponseTime("Knaben", 870))
        )

        assertThat(html { searchEngineTimes(times) }).contains("2026-01-02 03:04 UTC", "Knaben: 870 ms")
    }

    @Test
    fun shouldShowAnEmptyMediaCache() {
        assertThat(html { cacheStatistics(MediaCache.Statistics(0, 100, 0, 0, null)) })
            .contains("entries: 0 of 100", "oldest entry: none")
    }

    @Test
    fun shouldShowHowLongTheSearchCacheTookToBuild() {
        val now = Instant.parse("2026-02-01T12:00:00Z")
        val last = LibraryIndex.Refresh(Instant.parse("2026-02-01T06:02:15Z"), Duration.ofSeconds(135), 56)

        assertThat(html { searchCache(last, null, now) })
            .contains("last build: 2026-02-01 06:02 UTC, took 2 min 15 s for 56 folders (2.4 s per folder)")
            .doesNotContain("building since")
        assertThat(html { searchCache(null, Instant.parse("2026-02-01T11:58:00Z"), now) })
            .contains("not built yet since the start", "building since 2026-02-01 11:58 UTC (2 min 00 s)")
    }
}
