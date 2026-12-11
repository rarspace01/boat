package boat

import boat.info.CloudFileService
import boat.info.CloudService
import boat.info.MediaProxyService
import boat.info.QueueService
import boat.model.TransferStatus
import boat.multifileHoster.MultifileHosterService
import boat.services.ConfigurationService
import boat.services.ShutdownService
import boat.services.TransferService
import boat.torrent.Torrent
import boat.torrent.TorrentSearchEngineService
import boat.utilities.HttpHelper
import boat.utilities.PropertiesHelper
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.runs
import io.mockk.slot
import io.mockk.verify
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.cache.CacheManager

/** The scheduled jobs of the [DownloadMonitor]: which run in which mode, the cache build and the version check. */
internal class DownloadMonitorScheduleTest {
    private val torrentSearchEngineService: TorrentSearchEngineService = mockk(relaxed = true)
    private val cloudService: CloudService = mockk(relaxed = true)
    private val multifileHosterService: MultifileHosterService = mockk(relaxed = true)
    private val cloudFileService: CloudFileService = mockk(relaxed = true)
    private val cacheManager: CacheManager = mockk(relaxed = true)
    private val queueService: QueueService = mockk(relaxed = true)
    private val transferService: TransferService = mockk(relaxed = true)
    private val configurationService: ConfigurationService = mockk(relaxed = true)
    private val httpHelper: HttpHelper = mockk(relaxed = true)
    private val mediaProxyService: MediaProxyService = mockk(relaxed = true)
    private val shutdownService: ShutdownService = mockk(relaxed = true)

    private val onTransferReady = slot<() -> Unit>()
    private lateinit var downloadMonitor: DownloadMonitor

    @BeforeEach
    fun setUp() {
        every { multifileHosterService.onTransferReady = capture(onTransferReady) } just runs
        downloadMonitor = DownloadMonitor(
            torrentSearchEngineService, cloudService, multifileHosterService, cloudFileService, cacheManager, queueService,
            transferService, configurationService, httpHelper, mediaProxyService, shutdownService,
        )
    }

    private fun mode(search: Boolean, download: Boolean) {
        every { configurationService.isSearchMode() } returns search
        every { configurationService.isDownloadMode() } returns download
    }

    @Test
    fun shouldDownloadAsSoonAsATransferIsReady() {
        mode(search = false, download = true)
        every { shutdownService.isShuttingDown } returns false

        onTransferReady.captured()

        verify(timeout = 5_000) { multifileHosterService.checkForDownloadableTorrentsAndDownload() }
    }

    @Test
    fun shouldSurviveAFailedDownloadOfAReadyTransfer() {
        mode(search = false, download = true)
        every { multifileHosterService.checkForDownloadableTorrentsAndDownload() } throws IllegalStateException("broken")

        val errors = expectedErrors(DownloadMonitor::class.java) {
            onTransferReady.captured()
            verify(timeout = 5_000) { multifileHosterService.checkForDownloadableTorrentsAndDownload() }
            Thread.sleep(200)
        }

        assertThat(errors.map { it.formattedMessage }).contains("download of a ready transfer failed")
    }

    @Test
    fun shouldRefreshTheSearchEnginesInSearchModeOnly() {
        mode(search = true, download = false)
        downloadMonitor.refreshTorrentSearchEngines()
        mode(search = false, download = true)
        downloadMonitor.refreshTorrentSearchEngines()

        verify(exactly = 1) { torrentSearchEngineService.refreshTorrentSearchEngines() }
    }

    @Test
    fun shouldBuildTheFileCacheAndRememberTheBuild() {
        mode(search = true, download = false)
        every { multifileHosterService.isRcloneInstalled() } returns true
        every { cloudService.letterFolders(any()) } returns listOf("remote:Movies/A/", "remote:Movies/B/")
        every { cloudService.refreshListings(any(), any()) } returns 2

        downloadMonitor.refreshCloudFileServiceCache()

        verify { cloudFileService.cacheBuildStartedAt = match { it != null } }
        verify { cloudFileService.lastCacheBuild = match<CloudFileService.CacheBuild> { it.folders == 2 } }
        verify { cloudFileService.isCacheFilled = true }
        verify { cloudFileService.cacheBuildStartedAt = null }
        verify { cacheManager.getCache("filesCache") }
    }

    @Test
    fun shouldEndTheCacheBuildEvenIfTheListingFails() {
        mode(search = true, download = false)
        every { multifileHosterService.isRcloneInstalled() } returns true
        every { cloudService.letterFolders(any()) } throws IllegalStateException("broken")

        runCatching { downloadMonitor.refreshCloudFileServiceCache() }

        verify { cloudFileService.cacheBuildStartedAt = null }
        verify(exactly = 0) { cloudFileService.isCacheFilled = true }
    }

    @Test
    fun shouldNotBuildTheFileCacheWithoutRcloneOrOutsideTheSearchMode() {
        mode(search = true, download = false)
        every { multifileHosterService.isRcloneInstalled() } returns false
        val errors = expectedErrors(DownloadMonitor::class.java) { downloadMonitor.refreshCloudFileServiceCache() }
        mode(search = false, download = true)
        downloadMonitor.refreshCloudFileServiceCache()

        assertThat(errors.map { it.formattedMessage }).containsExactly("rclone not installed")
        verify(exactly = 1) { multifileHosterService.isRcloneInstalled() }
        verify(exactly = 0) { cloudService.refreshListings(any(), any()) }
    }

    @Test
    fun shouldUpdateTheTransfersInDownloadModeOnly() {
        mode(search = false, download = true)
        downloadMonitor.addTransfersToDownloadQueueAndUpdateTransferStatus()
        mode(search = true, download = false)
        downloadMonitor.addTransfersToDownloadQueueAndUpdateTransferStatus()

        verify(exactly = 1) { multifileHosterService.addTransfersToDownloadQueue() }
        verify(exactly = 1) { multifileHosterService.updateTransferStatus() }
    }

    @Test
    fun shouldNotStartADownloadWhileShuttingDown() {
        mode(search = false, download = true)
        every { shutdownService.isShuttingDown } returns true
        downloadMonitor.checkForDownloadableTorrents()
        every { shutdownService.isShuttingDown } returns false
        downloadMonitor.checkForDownloadableTorrents()
        mode(search = true, download = false)
        downloadMonitor.checkForDownloadableTorrents()

        verify(exactly = 1) { multifileHosterService.checkForDownloadableTorrentsAndDownload() }
    }

    @Test
    fun shouldShutDownWhenANewerVersionIsReleased() {
        every { httpHelper.getPage(any()) } returns """{"name":"v999.0.0"}"""

        downloadMonitor.checkForUpdatedVersionAndShutdownIfUpdateAvailable()

        verify { httpHelper.getPage("https://api.github.com/repos/rarspace01/boat/releases/latest") }
        verify { shutdownService.shutdownWhenNoUploadIsRunning("new version v999.0.0") }
    }

    @Test
    fun shouldKeepRunningWithTheReleasedVersion() {
        every { httpHelper.getPage(any()) } returns """{"name":"${PropertiesHelper.version}"}"""

        downloadMonitor.checkForUpdatedVersionAndShutdownIfUpdateAvailable()

        verify(exactly = 0) { shutdownService.shutdownWhenNoUploadIsRunning(any()) }
    }

    @Test
    fun shouldKeepRunningWhenTheVersionIsUnknown() {
        for (answer in listOf("", "{}", """{"name":""}""", "not json {")) {
            every { httpHelper.getPage(any()) } returns answer
            downloadMonitor.checkForUpdatedVersionAndShutdownIfUpdateAvailable()
        }
        every { httpHelper.getPage(any()) } throws java.io.IOException("offline")
        downloadMonitor.checkForUpdatedVersionAndShutdownIfUpdateAvailable()

        verify(exactly = 0) { shutdownService.shutdownWhenNoUploadIsRunning(any()) }
    }

    @Test
    fun shouldWaitWhileTooManyTorrentsAreActiveAtTheHoster() {
        mode(search = true, download = false)
        every { cloudService.isTargetFolderReady } returns true
        every { queueService.getQueue() } returns listOf(mockk(relaxed = true))
        every { transferService.getAll() } returns emptyList()
        every { multifileHosterService.remoteTorrents } returns (1..DownloadMonitor.MAX_QUEUE_DOWNLOADS_LIMIT).map {
            Torrent("test").apply { name = "t$it"; remoteTransferStatus = TransferStatus.DOWNLOADING_TO_MULTIHOSTER }
        }

        downloadMonitor.checkForQueueEntries()

        verify(exactly = 0) { multifileHosterService.getRemainingTrafficInMB() }
        verify(exactly = 0) { multifileHosterService.addQueuedTorrentToTransfer(any(), any(), any()) }
    }
}
