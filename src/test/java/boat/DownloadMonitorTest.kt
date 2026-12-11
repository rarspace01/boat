package boat

import boat.info.CloudFileService
import boat.info.CloudService
import boat.info.MediaItem
import boat.info.MediaProxyService
import boat.info.MediaProxyService.ExactMatch
import boat.info.MediaType
import boat.info.QueueService
import boat.model.Transfer
import boat.model.TransferStatus
import boat.multifileHoster.MultifileHosterService
import boat.multifileHoster.MultifileHosterService.QueuedTorrentResult
import boat.services.ConfigurationService
import boat.services.TransferService
import boat.torrent.Torrent
import boat.torrent.TorrentSearchEngineService
import boat.torrent.TorrentSearchEngineService.SearchResult
import boat.utilities.HttpHelper
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.cache.CacheManager

internal class DownloadMonitorTest {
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
    private val shutdownService: boat.services.ShutdownService = mockk(relaxed = true)

    private lateinit var downloadMonitor: DownloadMonitor

    private fun found(torrents: List<Torrent>) = SearchResult(torrents, couldSearch = true)

    @BeforeEach
    fun setUp() {
        every { mediaProxyService.seriesImdbIdOf(any(), any()) } returns null
        every { mediaProxyService.lookUpExactMatch(any(), any()) } returns ExactMatch(null)
        every { torrentSearchEngineService.search(any(), any()) } returns found(emptyList())
        downloadMonitor = DownloadMonitor(
            torrentSearchEngineService,
            cloudService,
            multifileHosterService,
            cloudFileService,
            cacheManager,
            queueService,
            transferService,
            configurationService,
            httpHelper,
            mediaProxyService,
            shutdownService,
        )
        every { cloudService.isTargetFolderReady } returns true
        every { configurationService.isSearchMode() } returns true
        every { multifileHosterService.remoteTorrents } returns emptyList()
        every { multifileHosterService.getRemainingTrafficInMB() } returns 200_000.0
        every { multifileHosterService.addQueuedTorrentToTransfer(any(), any(), any()) } returns QueuedTorrentResult.NothingDownloadable
    }

    @Test
    fun shouldNotAskTheHosterIfTheQueueIsEmpty() {
        every { queueService.getQueue() } returns emptyList()

        downloadMonitor.checkForQueueEntries()

        verify(exactly = 0) { multifileHosterService.remoteTorrents }
        verify(exactly = 0) { multifileHosterService.getRemainingTrafficInMB() }
    }

    @Test
    fun shouldNotPickTheSameQueueEntryWhileItIsStillSearched() {
        val queueItem = MediaItem(title = "Arapef", year = 2009, type = MediaType.Movie, id = "{tmdb-19995}")
        val searching = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        every { queueService.getQueue() } returns listOf(queueItem)
        every { cloudService.findExistingFiles(any()) } returns emptyList()
        every { torrentSearchEngineService.search("Arapef 2009") } answers {
            searching.countDown()
            release.await()
            found(emptyList())
        }

        val first = Thread { downloadMonitor.checkForQueueEntries() }.apply { start() }
        searching.await()
        downloadMonitor.checkForQueueEntries()
        release.countDown()
        first.join()

        verify(exactly = 1) { torrentSearchEngineService.search("Arapef 2009") }
        verify(exactly = 1) { queueService.remove(queueItem) }
    }

    @Test
    fun shouldSearchMovieAndIncludeYearAndRemoteMediaId() {
        val queueItem = MediaItem(title = "Arapef", year = 2009)
        val resolvedMedia = MediaItem(title = "Arapef", year = 2009, type = MediaType.Movie, id = "{tmdb-19995}")
        val torrent = Torrent("Arapef 2009 1080p")

        every { queueService.getQueue() } returns listOf(queueItem)
        every { mediaProxyService.lookUpExactMatch("Arapef", 2009) } returns ExactMatch(resolvedMedia)
        every { cloudService.findExistingFiles(listOf("Arapef", "{tmdb-19995}")) } returns emptyList()
        every { torrentSearchEngineService.search("Arapef 2009") } returns found(listOf(torrent))

        downloadMonitor.checkForQueueEntries()

        verify(exactly = 1) { torrentSearchEngineService.search("Arapef 2009") }
        verify(exactly = 1) { multifileHosterService.addQueuedTorrentToTransfer(listOf(torrent), "{tmdb-19995}", MediaType.Movie) }
        verify(exactly = 1) { queueService.remove(queueItem) }
    }

    @Test
    fun shouldSearchSeriesWithoutYearAndIncludeRemoteMediaId() {
        val queueItem = MediaItem(title = "Bacozami Bap: Season 1", year = 2008)
        val resolvedMedia = MediaItem(title = "Bacozami Bap: Season 1", year = 2008, type = MediaType.Series, id = "{tvdb-81189}")
        val torrent = Torrent("Bacozami Bap S01 1080p")

        every { queueService.getQueue() } returns listOf(queueItem)
        every { mediaProxyService.lookUpExactMatch("Bacozami Bap: Season 1", 2008) } returns ExactMatch(resolvedMedia)
        every { cloudService.findExistingFiles(listOf("Bacozami Bap Season 1", "{tvdb-81189}")) } returns emptyList()
        every { torrentSearchEngineService.search("Bacozami Bap Season 1") } returns found(listOf(torrent))

        downloadMonitor.checkForQueueEntries()

        verify(exactly = 1) { torrentSearchEngineService.search("Bacozami Bap Season 1") }
        verify(exactly = 1) { multifileHosterService.addQueuedTorrentToTransfer(listOf(torrent), "{tvdb-81189}", MediaType.Series) }
        verify(exactly = 1) { queueService.remove(queueItem) }
    }

    @Test
    fun shouldSkipDownloadIfFilesAlreadyExistByRemoteMediaId() {
        val queueItem = MediaItem(title = "Arapef", year = 2009)
        val resolvedMedia = MediaItem(title = "Arapef", year = 2009, type = MediaType.Movie, id = "{tmdb-19995}")

        every { queueService.getQueue() } returns listOf(queueItem)
        every { mediaProxyService.lookUpExactMatch("Arapef", 2009) } returns ExactMatch(resolvedMedia)
        every { cloudService.findExistingFiles(listOf("Arapef", "{tmdb-19995}")) } returns listOf("Arapef (2009) {tmdb-19995}.mkv")

        downloadMonitor.checkForQueueEntries()

        verify(exactly = 0) { torrentSearchEngineService.search(any()) }
        verify(exactly = 0) { multifileHosterService.addQueuedTorrentToTransfer(any(), any(), any()) }
        verify(exactly = 1) { queueService.remove(queueItem) }
    }

    @Test
    fun shouldUseAlreadyMatchedQueueItemWithoutSearchingTheMediaProxy() {
        val queueItem = MediaItem(title = "Arapef", year = 2009, type = MediaType.Movie, id = "{tmdb-19995}")
        val torrent = Torrent("Arapef 2009 1080p")

        every { queueService.getQueue() } returns listOf(queueItem)
        every { cloudService.findExistingFiles(listOf("Arapef", "{tmdb-19995}")) } returns emptyList()
        every { torrentSearchEngineService.search("Arapef 2009") } returns found(listOf(torrent))

        downloadMonitor.checkForQueueEntries()

        verify(exactly = 0) { mediaProxyService.lookUpExactMatch(any(), any()) }
        verify(exactly = 1) { multifileHosterService.addQueuedTorrentToTransfer(listOf(torrent), "{tmdb-19995}", MediaType.Movie) }
        verify(exactly = 1) { queueService.remove(queueItem) }
    }

    @Test
    fun shouldTakeOnlyTheQueuedSeasonEvenIfOtherSeasonsExist() {
        val queueItem = MediaItem(title = "Dobi", type = MediaType.Series, id = "{tvdb-1}", season = 2)
        val season = Torrent(name = "Dobi S02 1080p")

        every { queueService.getQueue() } returns listOf(queueItem)
        every { cloudService.findExistingFiles(listOf("{tvdb-1}")) } returns
                listOf("/Series-Shows/D/Dobi {tvdb-1}/Season 1/Dobi.S01E01.mkv")
        every { torrentSearchEngineService.search("Dobi S02", any()) } returns
                found(listOf(Torrent(name = "Dobi S01-S02"), Torrent(name = "Dobi S02E01"), season))

        downloadMonitor.checkForQueueEntries()

        verify(exactly = 1) { multifileHosterService.addQueuedTorrentToTransfer(listOf(season), "{tvdb-1}", MediaType.Series, 2) }
        verify(exactly = 1) { queueService.remove(queueItem) }
    }

    @Test
    fun shouldTakeOnlyTheQueuedEpisode() {
        val queueItem = MediaItem(title = "Dobi", type = MediaType.Series, id = "{tvdb-1}", season = 2, episode = 3)
        val episode = Torrent(name = "Dobi S02E03 1080p")

        every { queueService.getQueue() } returns listOf(queueItem)
        every { cloudService.findExistingFiles(listOf("{tvdb-1}")) } returns
                listOf("/Series-Shows/D/Dobi {tvdb-1}/Season 2/Dobi.S02E01.mkv")
        every { torrentSearchEngineService.search("Dobi S02E03", any()) } returns
                found(listOf(Torrent(name = "Dobi S02 1080p"), Torrent(name = "Dobi S02E04"), episode))

        downloadMonitor.checkForQueueEntries()

        verify(exactly = 1) { multifileHosterService.addQueuedTorrentToTransfer(listOf(episode), "{tvdb-1}", MediaType.Series, 2) }
        verify(exactly = 1) { queueService.remove(queueItem) }
    }

    @Test
    fun shouldFallbackWhenMediaProxyReturnsNoResults() {
        val queueItem = MediaItem(title = "Custom Show!", year = 2021, id = "{custom-id}")
        val torrent = Torrent("Custom Show 2021")

        every { queueService.getQueue() } returns listOf(queueItem)
        every { mediaProxyService.lookUpExactMatch("Custom Show!", 2021) } returns ExactMatch(null)
        every { cloudService.findExistingFiles(listOf("Custom Show", "{custom-id}")) } returns emptyList()
        every { torrentSearchEngineService.search("Custom Show 2021") } returns found(listOf(torrent))

        downloadMonitor.checkForQueueEntries()

        verify(exactly = 1) { torrentSearchEngineService.search("Custom Show 2021") }
        verify(exactly = 1) { multifileHosterService.addQueuedTorrentToTransfer(listOf(torrent), "{custom-id}", null) }
        verify(exactly = 1) { queueService.remove(queueItem) }
    }

    @Test
    fun shouldFallbackToFullNameWhenYearIsPartOfTheTitle() {
        val queueItem = MediaItem(title = "Space", year = 1999)
        val resolvedMedia = MediaItem(title = "Space: 1999", year = 1975, type = MediaType.Series, id = "{tvdb-77853}")
        val torrent = Torrent("Space 1999 S01")

        every { queueService.getQueue() } returns listOf(queueItem)
        every { mediaProxyService.lookUpExactMatch("Space", 1999) } returns ExactMatch(resolvedMedia)
        every { torrentSearchEngineService.search("Space 1999") } returns found(listOf(torrent))

        downloadMonitor.checkForQueueEntries()

        verify(exactly = 1) { multifileHosterService.addQueuedTorrentToTransfer(listOf(torrent), "{tvdb-77853}", MediaType.Series) }
    }

    private fun finishedTorrent(remoteId: String) = Torrent("Premiumize").apply {
        name = "Finished $remoteId"
        this.remoteId = remoteId
        remoteTransferStatus = TransferStatus.READY_TO_BE_DOWNLOADED
    }

    private fun queueOneMovie(): MediaItem {
        val queueItem = MediaItem(title = "Arapef", year = 2009, type = MediaType.Movie, id = "{tmdb-19995}")
        every { queueService.getQueue() } returns listOf(queueItem)
        every { cloudService.findExistingFiles(any()) } returns emptyList()
        return queueItem
    }

    @Test
    fun shouldWaitWhileAFinishedTorrentIsDownloaded() {
        queueOneMovie()
        every { multifileHosterService.remoteTorrents } returns listOf(finishedTorrent("r1"))
        every { transferService.getAll() } returns listOf(Transfer(remoteId = "r1", transferStatus = TransferStatus.READY_TO_BE_DOWNLOADED))

        downloadMonitor.checkForQueueEntries()

        verify(exactly = 0) { torrentSearchEngineService.search(any()) }
    }

    @Test
    fun shouldNotWaitForFinishedTorrentsWhichAreNeverDownloaded() {
        val queueItem = queueOneMovie()
        every { multifileHosterService.remoteTorrents } returns listOf(finishedTorrent("failed"), finishedTorrent("orphan"))
        every { transferService.getAll() } returns listOf(Transfer(remoteId = "failed", transferStatus = TransferStatus.UPLOAD_TO_DRIVE_FAILED))

        downloadMonitor.checkForQueueEntries()

        verify(exactly = 1) { torrentSearchEngineService.search("Arapef 2009") }
        verify(exactly = 1) { queueService.remove(queueItem) }
    }

    @Test
    fun shouldWaitWithoutEnoughTraffic() {
        queueOneMovie()
        every { multifileHosterService.getRemainingTrafficInMB() } returns 1024.0

        downloadMonitor.checkForQueueEntries()

        verify(exactly = 0) { torrentSearchEngineService.search(any()) }
    }

    @Test
    fun shouldKeepAnEntryWhichWaitsForTheTrafficOfTheCachedHosterAndLetTheNextGoFirst() {
        val waiting = MediaItem(title = "Arapef", year = 2009, type = MediaType.Movie, id = "{tmdb-19995}")
        val next = MediaItem(title = "Daca", year = 2021, type = MediaType.Movie, id = "{tmdb-1}")
        every { queueService.getQueue() } returns listOf(waiting, next)
        every { cloudService.findExistingFiles(any()) } returns emptyList()
        every { multifileHosterService.addQueuedTorrentToTransfer(any(), "{tmdb-19995}", any()) } returns QueuedTorrentResult.WaitsForTrafficOfCachedHoster

        downloadMonitor.checkForQueueEntries()

        verify(exactly = 0) { queueService.remove(waiting) }

        downloadMonitor.checkForQueueEntries()

        verify(exactly = 1) { torrentSearchEngineService.search("Arapef 2009") }
        verify(exactly = 1) { torrentSearchEngineService.search("Daca 2021") }
        verify(exactly = 1) { queueService.remove(next) }
        verify(exactly = 0) { queueService.remove(waiting) }
    }

    @Test
    fun shouldDropAnEntryWithoutAMatchWithoutSearchingTorrents() {
        val queueItem = MediaItem(title = "</head>", type = MediaType.Other)
        every { queueService.getQueue() } returns listOf(queueItem)
        every { mediaProxyService.lookUpExactMatch("</head>", null) } returns ExactMatch(null)

        downloadMonitor.checkForQueueEntries()

        verify(exactly = 0) { torrentSearchEngineService.search(any()) }
        verify(exactly = 0) { multifileHosterService.addQueuedTorrentToTransfer(any(), any(), any()) }
        verify(exactly = 1) { queueService.remove(queueItem) }
    }

    @Test
    fun shouldKeepAnEntryWhichCouldNotBeSearchedAndLetTheNextGoFirst() {
        val first = MediaItem(title = "Arapef", year = 2009, type = MediaType.Movie, id = "{tmdb-19995}")
        val next = MediaItem(title = "Daca", year = 2021, type = MediaType.Movie, id = "{tmdb-1}")
        every { queueService.getQueue() } returns listOf(first, next)
        every { cloudService.findExistingFiles(any()) } returns emptyList()
        every { torrentSearchEngineService.search("Arapef 2009") } returns SearchResult(emptyList(), couldSearch = false)

        downloadMonitor.checkForQueueEntries()

        verify(exactly = 0) { multifileHosterService.addQueuedTorrentToTransfer(any(), any(), any()) }
        verify(exactly = 0) { queueService.remove(first) }

        downloadMonitor.checkForQueueEntries()

        verify(exactly = 1) { torrentSearchEngineService.search("Arapef 2009") }
        verify(exactly = 1) { torrentSearchEngineService.search("Daca 2021") }
        verify(exactly = 1) { queueService.remove(next) }
        verify(exactly = 0) { queueService.remove(first) }
    }

    @Test
    fun shouldKeepAnUnmatchedEntryIfTheMediaDatabasesCouldNotBeAsked() {
        val queueItem = MediaItem(title = "Arapef", year = 2009)
        every { queueService.getQueue() } returns listOf(queueItem)
        every { mediaProxyService.lookUpExactMatch("Arapef", 2009) } returns ExactMatch(null, complete = false)

        downloadMonitor.checkForQueueEntries()

        verify(exactly = 0) { torrentSearchEngineService.search(any(), any()) }
        verify(exactly = 0) { queueService.remove(queueItem) }
    }

    private fun hosterTorrent(remoteId: String, status: TransferStatus) = Torrent("Premiumize").apply {
        name = "Torrent $remoteId"
        this.remoteId = remoteId
        remoteTransferStatus = status
    }

    private fun daysAgo(days: Long) = java.time.Instant.now().minus(java.time.Duration.ofDays(days)).minusSeconds(60)

    @Test
    fun shouldStartNoUploadWhileARestartWaitsForTheRunningOne() {
        every { configurationService.isDownloadMode() } returns true
        every { shutdownService.isShuttingDown } returns true

        downloadMonitor.checkForDownloadableTorrents()
        verify(exactly = 0) { multifileHosterService.checkForDownloadableTorrentsAndDownload() }

        every { shutdownService.isShuttingDown } returns false
        downloadMonitor.checkForDownloadableTorrents()
        verify(exactly = 1) { multifileHosterService.checkForDownloadableTorrentsAndDownload() }
    }

    @Test
    fun shouldDeleteAFailedUploadWithItsFilesAtTheHosterAfterAWeek() {
        every { configurationService.isDownloadMode() } returns true
        val failed = Transfer(source = "Premiumize", remoteId = "r1", transferStatus = TransferStatus.UPLOAD_TO_DRIVE_FAILED, updated = daysAgo(7))
        val recent = Transfer(source = "Premiumize", remoteId = "r2", transferStatus = TransferStatus.UPLOAD_TO_DRIVE_FAILED, updated = daysAgo(1))
        val torrent1 = hosterTorrent("r1", TransferStatus.READY_TO_BE_DOWNLOADED)
        val torrent2 = hosterTorrent("r2", TransferStatus.READY_TO_BE_DOWNLOADED)
        every { transferService.getAll() } returns listOf(failed, recent)
        every { multifileHosterService.remoteTorrents } returns listOf(torrent1, torrent2)

        downloadMonitor.clearTransferAndTorrentsWithErrors()

        verify(exactly = 1) { multifileHosterService.delete(torrent1) }
        verify(exactly = 1) { transferService.delete(failed) }
        verify(exactly = 0) { multifileHosterService.delete(torrent2) }
        verify(exactly = 0) { transferService.delete(recent) }
    }

    @Test
    fun shouldDeleteAStalledDownloadAtTheHosterButKeepAFinishedOneWaitingForTraffic() {
        every { configurationService.isDownloadMode() } returns true
        val stalled = Transfer(source = "Premiumize", remoteId = "r1", transferStatus = TransferStatus.DOWNLOADING_TO_MULTIHOSTER, updated = daysAgo(3))
        val waiting = Transfer(source = "Premiumize", remoteId = "r2", transferStatus = TransferStatus.READY_TO_BE_DOWNLOADED, updated = daysAgo(30))
        val stalledTorrent = hosterTorrent("r1", TransferStatus.DOWNLOADING_TO_MULTIHOSTER)
        val finishedTorrent = hosterTorrent("r2", TransferStatus.READY_TO_BE_DOWNLOADED)
        every { transferService.getAll() } returns listOf(stalled, waiting)
        every { multifileHosterService.remoteTorrents } returns listOf(stalledTorrent, finishedTorrent)

        downloadMonitor.clearTransferAndTorrentsWithErrors()

        verify(exactly = 1) { multifileHosterService.delete(stalledTorrent) }
        verify(exactly = 1) { transferService.delete(stalled) }
        verify(exactly = 0) { multifileHosterService.delete(finishedTorrent) }
        verify(exactly = 0) { transferService.delete(waiting) }
    }

    @Test
    fun shouldNotDeleteTransfersIfTheHosterListsNoTorrents() {
        every { configurationService.isDownloadMode() } returns true
        val waiting = Transfer(source = "Premiumize", remoteId = "r1", transferStatus = TransferStatus.READY_TO_BE_DOWNLOADED, updated = daysAgo(30))
        every { transferService.getAll() } returns listOf(waiting)
        every { multifileHosterService.remoteTorrents } returns emptyList()

        downloadMonitor.clearTransferAndTorrentsWithErrors()

        verify(exactly = 0) { transferService.delete(any()) }
    }
}
