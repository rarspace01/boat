package boat.jobs

import boat.expectedErrors

import boat.library.LibraryIndex
import boat.library.CloudService
import boat.media.MediaProxyService
import boat.queue.QueueService
import boat.transfer.TransferStatus
import boat.download.DriveUploader
import boat.hoster.HosterGateway
import boat.download.TransferCommands
import boat.download.TransferSync
import boat.queue.QueueProcessor
import boat.subscription.SubscriptionProcessor
import boat.download.TransferCleanup
import boat.core.ConfigurationService
import boat.transfer.TransferService
import boat.hoster.HosterTransfer
import boat.search.TorrentSearchEngineService
import boat.core.HttpHelper
import boat.core.PropertiesHelper
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.runs
import io.mockk.slot
import io.mockk.verify
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test


/** The scheduled jobs of the [DownloadMonitor]: which run in which mode, the cache build and the version check. */
internal class DownloadMonitorScheduleTest {
    private val torrentSearchEngineService: TorrentSearchEngineService = mockk(relaxed = true)
    private val cloudService: CloudService = mockk(relaxed = true)
    private val hosters: HosterGateway = mockk(relaxed = true)
    private val commands: TransferCommands = mockk(relaxed = true)
    private val transferSync: TransferSync = mockk(relaxed = true)
    private val driveUploader: DriveUploader = mockk(relaxed = true)
    private val libraryIndex: LibraryIndex = mockk(relaxed = true)
    private val queueService: QueueService = mockk(relaxed = true)
    private val transferService: TransferService = mockk(relaxed = true)
    private val configurationService: ConfigurationService = mockk(relaxed = true)
    private val httpHelper: HttpHelper = mockk(relaxed = true)
    private val mediaProxyService: MediaProxyService = mockk(relaxed = true)
    private val shutdownService: ShutdownService = mockk(relaxed = true)
    private val subscriptionProcessor: SubscriptionProcessor = mockk(relaxed = true)

    private val onTransferReady = slot<() -> Unit>()
    private lateinit var downloadMonitor: DownloadMonitor

    @BeforeEach
    fun setUp() {
        every { transferSync.onTransferReady = capture(onTransferReady) } just runs
        downloadMonitor = DownloadMonitor(
            torrentSearchEngineService, cloudService, libraryIndex, configurationService, httpHelper, shutdownService,
            QueueProcessor(torrentSearchEngineService, libraryIndex, queueService, transferService, mediaProxyService, hosters, commands),
            TransferCleanup(transferService, hosters, mockk(relaxed = true)), transferSync, driveUploader, subscriptionProcessor,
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

        verify(timeout = 5_000) { driveUploader.checkForDownloadableTorrentsAndDownload() }
    }

    @Test
    fun shouldSurviveAFailedDownloadOfAReadyTransfer() {
        mode(search = false, download = true)
        every { driveUploader.checkForDownloadableTorrentsAndDownload() } throws IllegalStateException("broken")

        val errors = expectedErrors(DownloadMonitor::class.java) {
            onTransferReady.captured()
            verify(timeout = 5_000) { driveUploader.checkForDownloadableTorrentsAndDownload() }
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
    fun shouldRefreshTheLibraryIndexInSearchMode() {
        mode(search = true, download = false)
        every { driveUploader.isRcloneInstalled() } returns true

        downloadMonitor.refreshCloudFileServiceCache()

        verify(exactly = 1) { libraryIndex.refreshAll() }
    }

    @Test
    fun shouldNotBuildTheFileCacheWithoutRcloneOrOutsideTheSearchMode() {
        mode(search = true, download = false)
        every { driveUploader.isRcloneInstalled() } returns false
        val errors = expectedErrors(DownloadMonitor::class.java) { downloadMonitor.refreshCloudFileServiceCache() }
        mode(search = false, download = true)
        downloadMonitor.refreshCloudFileServiceCache()

        assertThat(errors.map { it.formattedMessage }).containsExactly("rclone not installed")
        verify(exactly = 1) { driveUploader.isRcloneInstalled() }
        verify(exactly = 0) { libraryIndex.refreshAll() }
    }

    @Test
    fun shouldSyncOnRequestInEveryModeAndOnceMoreIfOneWasRunning() {
        mode(search = true, download = false)
        val running = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        every { transferSync.addTransfersToDownloadQueue() } answers {
            running.countDown()
            release.await()
        }

        val first = Thread { downloadMonitor.requestSync() }.apply { start() }
        running.await()
        // requests while a sync runs don't wait, that sync runs once more for all of them
        downloadMonitor.requestSync()
        downloadMonitor.requestSync()
        release.countDown()
        first.join()

        verify(exactly = 2) { transferSync.addTransfersToDownloadQueue() }
        verify(exactly = 2) { transferSync.updateTransferStatus() }
    }

    @Test
    fun shouldOnlyAskTheHostersInBetweenWhileTheyWork() {
        mode(search = false, download = true)
        every { transferSync.isHosterWorking() } returnsMany listOf(false, true)

        downloadMonitor.followTransfers()
        verify(exactly = 0) { transferSync.updateTransferStatus() }
        downloadMonitor.followTransfers()

        verify(exactly = 1) { transferSync.updateTransferStatus() }
        verify(exactly = 0) { transferSync.addTransfersToDownloadQueue() }
        verify(exactly = 0) { driveUploader.checkForDownloadableTorrentsAndDownload() }
    }

    @Test
    fun shouldGiveAFreedSlotToAWaitingTransferRightAway() {
        mode(search = false, download = true)
        every { transferSync.isHosterWorking() } returns true
        every { transferSync.updateTransferStatus() } returns true

        downloadMonitor.followTransfers()

        verify(exactly = 1) { transferSync.addTransfersToDownloadQueue() }
    }

    @Test
    fun shouldUploadATransferAnotherInstanceMadeReady() {
        mode(search = false, download = true)
        every { transferSync.isUploadDue() } returns true

        downloadMonitor.followTransfers()
        mode(search = true, download = false)
        downloadMonitor.followTransfers()

        verify(exactly = 1) { driveUploader.checkForDownloadableTorrentsAndDownload() }
    }

    @Test
    fun shouldUpdateTheTransfersInDownloadModeOnly() {
        mode(search = false, download = true)
        downloadMonitor.addTransfersToDownloadQueueAndUpdateTransferStatus()
        mode(search = true, download = false)
        downloadMonitor.addTransfersToDownloadQueueAndUpdateTransferStatus()

        verify(exactly = 1) { transferSync.addTransfersToDownloadQueue() }
        verify(exactly = 1) { transferSync.updateTransferStatus() }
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

        verify(exactly = 1) { driveUploader.checkForDownloadableTorrentsAndDownload() }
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
    fun shouldWaitWhileNoHosterHasAFreeActiveSlot() {
        mode(search = true, download = false)
        every { cloudService.isTargetFolderReady } returns true
        every { queueService.getQueue() } returns listOf(mockk(relaxed = true))
        every { transferService.getAll() } returns emptyList()
        every { hosters.hosterTransfers } returns (1..20).map {
            HosterTransfer("test", name = "t$it", remoteTransferStatus = TransferStatus.DOWNLOADING_TO_MULTIHOSTER)
        }
        every { hosters.freeActiveSlots(any()) } returns 1

        downloadMonitor.checkForQueueEntries()

        verify(exactly = 0) { hosters.getRemainingTrafficInMB() }
        verify(exactly = 0) { commands.addQueuedTorrentToTransfer(any(), any(), any()) }
    }

    @Test
    fun shouldCheckTheSubscriptionsWhereTheQueueRuns() {
        every { cloudService.isTargetFolderReady } returns true
        mode(search = false, download = true)
        downloadMonitor.checkSubscriptions()
        verify(exactly = 0) { subscriptionProcessor.checkAll() }

        mode(search = true, download = false)
        downloadMonitor.checkSubscriptions()
        verify(exactly = 1) { subscriptionProcessor.checkAll() }

        every { cloudService.isTargetFolderReady } returns false
        downloadMonitor.checkSubscriptions()
        verify(exactly = 1) { subscriptionProcessor.checkAll() }
    }
}
