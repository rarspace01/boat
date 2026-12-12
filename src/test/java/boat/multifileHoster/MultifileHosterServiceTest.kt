package boat.multifileHoster

import java.time.Duration
import java.time.Instant
import boat.library.CloudFileService
import boat.library.CloudService
import boat.info.MediaItem
import boat.info.MediaProxyService
import boat.info.MediaType
import boat.model.Transfer
import boat.model.TransferStatus
import boat.services.TransferService
import boat.torrent.SearchHit
import boat.torrent.Torrent
import boat.torrent.TorrentFile
import boat.torrent.TorrentType
import boat.utilities.HttpHelper
import boat.library.RcloneProgress
import boat.library.RcloneUploader
import io.mockk.Runs
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import io.mockk.slot
import io.mockk.spyk
import io.mockk.verify
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import boat.library.LibraryIndex
import org.springframework.dao.OptimisticLockingFailureException
import boat.rename.EpisodeParser
import boat.rename.LibraryPaths

internal class MultifileHosterServiceTest {

    private val httpHelper: HttpHelper = mockk(relaxed = true)
    private val transferService: TransferService = mockk(relaxed = true)
    private val cloudService: CloudService = mockk(relaxed = true)
    private val libraryIndex: LibraryIndex = mockk(relaxed = true)
    private val cloudFileService: CloudFileService = mockk(relaxed = true)
    private val mediaProxyService: MediaProxyService = mockk(relaxed = true)
    private val rcloneUploader: RcloneUploader = mockk()
    lateinit var multifileHosterService: MultifileHosterService

    // the service reads the list of transfers and single transfers by id
    private fun stubTransfers(transfers: List<Transfer>) {
        every { transferService.getAll() } returns transfers
        every { transferService.getById(any()) } answers { transfers.firstOrNull { it.id == firstArg<String>() } }
    }

    @AfterEach
    fun afterEach() {
        unmockkObject(LibraryPaths, EpisodeParser)
    }

    @BeforeEach
    fun beforeEach() {
        // the target paths are stubbed by some tests, the others get the real ones
        mockkObject(LibraryPaths, EpisodeParser)
        every { httpHelper.getPage(match { it.contains("account/info") }) } returns "{\"limit_used\": 0.1}"
        every { httpHelper.getPage(match { it.contains("premiumize.me/account?") }) } returns "<html><body></body></html>"
        multifileHosterService = spyk(
            MultifileHosterService(
                listOf(Premiumize(httpHelper), Alldebrid(httpHelper)),
                transferService,
                cloudService,
                libraryIndex,
                mediaProxyService,
                rcloneUploader
            )
        )
        every { rcloneUploader.copyUrl(any(), any(), any(), any()) } returns true
        every { cloudService.freeSpaceInBytes } returns null
    }

    @Test
    fun shouldSendARejectedTransferAgainWithAGrowingPauseAndGiveUpAfterFiveTries() {
        val transfer = Transfer(source = "Premiumize", uri = "magnet:?xt=urn:btih:123456789", transferStatus = TransferStatus.ADDED)
        stubTransfers(listOf(transfer))
        every { httpHelper.getPage(match { it.contains("transfer/create") }) } returns "{\"status\":\"error\",\"message\":\"server error\"}"

        multifileHosterService.addTransfersToDownloadQueue()
        assertThat(transfer.transferStatus).isEqualTo(TransferStatus.SERVER_ERROR)
        assertThat(transfer.failedAddsToHoster).isEqualTo(1)

        // not again right away
        transfer.updated = java.time.Instant.now()
        multifileHosterService.addTransfersToDownloadQueue()
        assertThat(transfer.failedAddsToHoster).isEqualTo(1)

        repeat(5) {
            transfer.updated = java.time.Instant.now().minus(java.time.Duration.ofDays(1))
            multifileHosterService.addTransfersToDownloadQueue()
        }
        assertThat(transfer.failedAddsToHoster).isEqualTo(6)
        assertThat(transfer.transferStatus).isEqualTo(TransferStatus.ERROR)
        verify(exactly = 6) { httpHelper.getPage(match { it.contains("transfer/create") }) }
    }

    @Test
    fun shouldKeepWhatTheHosterAnsweredIfTheTransferChangedMeanwhile() {
        val hash = "10e93389d579ba4538c68b8d297268a81620fae2"
        val stale = Transfer(id = "t1", source = "Premiumize", uri = "magnet:?xt=urn:btih:$hash", transferStatus = TransferStatus.ADDED, version = 1)
        val current = stale.copy(feedbackMessage = "changed meanwhile", version = 2)
        every { transferService.getAll() } returns listOf(stale)
        every { transferService.getById("t1") } returns current
        every { transferService.save(stale) } throws OptimisticLockingFailureException("changed meanwhile")
        every { httpHelper.getPage(match { it.contains("transfer/create") }) } returns "{\"status\":\"success\",\"id\":\"remote-9\"}"

        multifileHosterService.addTransfersToDownloadQueue()

        assertThat(current.transferStatus).isEqualTo(TransferStatus.ADDED_TO_MULTIHOSTER)
        assertThat(current.remoteId).isEqualTo("remote-9")
        verify(exactly = 1) { transferService.save(current) }
    }

    @Test
    fun shouldGoOnWithTheOtherTransfersIfOneChangedMeanwhile() {
        val hash1 = "10e93389d579ba4538c68b8d297268a81620fae2"
        val hash2 = "20e93389d579ba4538c68b8d297268a81620fae2"
        val changed = Transfer(hosterName = "One", transferStatus = TransferStatus.ADDED_TO_MULTIHOSTER, remoteId = "r1", uri = "magnet:?xt=urn:btih:$hash1", source = "Premiumize")
        val other = Transfer(hosterName = "Two", transferStatus = TransferStatus.ADDED_TO_MULTIHOSTER, remoteId = "r2", uri = "magnet:?xt=urn:btih:$hash2", source = "Premiumize")
        stubTransfers(listOf(changed, other))
        every { transferService.save(changed) } throws OptimisticLockingFailureException("changed meanwhile")
        stubRemoteTransfers(
            remoteTransfer("r1", "One", hash1, status = "finished", progress = 1.0),
            remoteTransfer("r2", "Two", hash2, status = "finished", progress = 1.0),
        )

        multifileHosterService.updateTransferStatus()

        verify(exactly = 1) { transferService.save(other) }
    }

    @Test
    fun shouldNotBringBackATransferWhichWasDeletedDuringItsUpload() {
        val transfer = Transfer(
            hosterName = "Ivakisaka.2010.1080p.mkv", transferStatus = TransferStatus.READY_TO_BE_DOWNLOADED, remoteId = "remote-123", source = "Premiumize",
        )
        every { transferService.getAll() } returns listOf(transfer)
        // deleted on the info page while it was uploaded
        every { transferService.getById(any()) } returns null
        every { cloudService.buildDestinationPath(any(), any()) } returns Pair("I", "/destination/Movies/I/")
        every { httpHelper.getPage(match { it.contains("folder/list") }) } returns
                "{\"status\":\"success\",\"content\":[{\"id\":\"f1\",\"name\":\"Ivakisaka.mkv\",\"type\":\"file\",\"size\":1000,\"link\":\"http://premiumize.me/dl/ivakisaka.mkv\"}]}"
        every { rcloneUploader.copyUrl(any(), any(), any(), any()) } returns false

        multifileHosterService.checkForDownloadableTorrentsAndDownloadTheFirst()

        verify(exactly = 0) { transferService.save(any()) }
    }

    @Test
    fun shouldUploadAgainWhatARestartInterrupted() {
        val interrupted = Transfer(hosterName = "Fodudu.El.Ceduk.2026.mkv", transferStatus = TransferStatus.UPLOADING_TO_DRIVE, progressInPercentage = 0.4)
        val waiting = Transfer(hosterName = "Other", transferStatus = TransferStatus.ADDED)
        stubTransfers(listOf(interrupted, waiting))

        multifileHosterService.resumeInterruptedUploads()

        assertThat(interrupted.transferStatus).isEqualTo(TransferStatus.READY_TO_BE_DOWNLOADED)
        assertThat(interrupted.progressInPercentage).isZero()
        assertThat(waiting.transferStatus).isEqualTo(TransferStatus.ADDED)
        verify(exactly = 1) { transferService.save(interrupted) }
    }

    @Test
    fun shouldUpdateTheTransferStatusOnceForAllAddedTransfers() {
        val transfers = (1..3).map { Transfer(source = "Premiumize", uri = "magnet:?xt=urn:btih:12345678$it", transferStatus = TransferStatus.ADDED) }
        stubTransfers(transfers)
        every { httpHelper.getPage(match { it.contains("transfer/create") }) } returns "{\"status\":\"error\",\"message\":\"server error\"}"

        multifileHosterService.addTransfersToDownloadQueue()

        // the status update asks each hoster for its whole list once (Premiumize lists its transfers for each add as well)
        verify(exactly = 1) { httpHelper.getPage(match { it.contains("alldebrid.com/v4.1/magnet/status") }, any(), any()) }
    }

    @Test
    fun shouldWaitLongerAfterEveryRejection() {
        val now = java.time.Instant.parse("2026-10-23T12:00:00Z")
        fun rejected(times: Int, minutesAgo: Long) = Transfer(
            transferStatus = TransferStatus.SERVER_ERROR, failedAddsToHoster = times, updated = now.minus(java.time.Duration.ofMinutes(minutesAgo))
        )
        assertThat(MultifileHosterService.isServerErrorRetryDue(rejected(1, 4), now)).isFalse
        assertThat(MultifileHosterService.isServerErrorRetryDue(rejected(1, 5), now)).isTrue
        assertThat(MultifileHosterService.isServerErrorRetryDue(rejected(3, 19), now)).isFalse
        assertThat(MultifileHosterService.isServerErrorRetryDue(rejected(3, 20), now)).isTrue
        // older transfers without the count
        assertThat(MultifileHosterService.isServerErrorRetryDue(rejected(0, 5), now)).isTrue
        assertThat(MultifileHosterService.isServerErrorRetryDue(Transfer(transferStatus = TransferStatus.ADDED, updated = now.minusSeconds(86400)), now)).isFalse
    }

    @Test
    fun extractRemoteIdFromMessage() {
        // Given
        val transferFeedbackMessage =
            "{\"status\":\"success\",\"id\":\"0jXfg462WZz2EkSpFKjU_g\",\"name\":\"magnet:?xt=urn:btih:123456789\",\"type\":\"torrent\"}"
        val transfer = Transfer(feedbackMessage = transferFeedbackMessage)
        // When
        val remoteIdFromMessage =
            multifileHosterService.extractRemoteIdFromMessage(transfer)
        // Then
        assertThat(remoteIdFromMessage).isEqualTo("0jXfg462WZz2EkSpFKjU_g")
    }

    @Test
    fun extractOtherRemoteIdFromMessage() {
        // Given
        val transferFeedbackMessage =
            "{\"status\":\"success\",\"id\":\"yxGo09Kq-RkayKbAxdDyFQ\",\"name\":\"magnet:?xt=urn:btih:12345678912316782351328765\",\"type\":\"torrent\"}"
        val transfer = Transfer(feedbackMessage = transferFeedbackMessage)
        // When
        val remoteIdFromMessage =
            multifileHosterService.extractRemoteIdFromMessage(transfer)
        // Then
        assertThat(remoteIdFromMessage).isEqualTo("yxGo09Kq-RkayKbAxdDyFQ")
    }

    @Test
    fun transferMatchedTorrentByName() {
        // Given
        val transfer = Transfer()
        transfer.hosterName = "the adventures of buferire bafote across the 8th dimension (1984) (1080p bluray .."
        val torrent = Torrent("Test")
        torrent.name = "The Adventures of Buferire Bafote Across the 8th Dimension (1984) (1080p BluRay x265 HEVC 10bit AAC 5.1 Tigole)"
        torrent.remoteId = "remoteId"
        // When

        val matched =
            TransferMatching.transferMatchedTorrentByName(transfer, torrent, 2)
        // Then
        assertThat(matched).isTrue
    }

    @Test
    fun shouldNotMatchNearlyTheSameNameOfAnotherSeasonEpisodeOrYear() {
        fun matches(transferName: String, torrentName: String) =
            TransferMatching.transferMatchedTorrentByName(Transfer(hosterName = transferName), Torrent("Test").apply { name = torrentName }, 2)

        assertThat(matches("Dobi.S01.1080p.WEB.x264-GRP", "Dobi.S02.1080p.WEB.x264-GRP")).isFalse
        assertThat(matches("Dobi.S01E04.1080p.WEB.x264-GRP", "Dobi.S01E05.1080p.WEB.x264-GRP")).isFalse
        assertThat(matches("Dobi Season 1 Complete 1080p", "Dobi Season 2 Complete 1080p")).isFalse
        assertThat(matches("Daca.1984.1080p.BluRay.x264-GRP", "Daca.2021.1080p.BluRay.x264-GRP")).isFalse
        // the same release named a bit differently still matches, a name cut short too
        assertThat(matches("Dobi.S01.1080p.WEB.x264-GRP", "Dobi S01 1080p WEB x264 [rarbg]")).isTrue
        assertThat(matches("Dobi.S01E04.1080p.WEB", "Dobi.S01E04.1080p.WEB.x264-GRP")).isTrue
        assertThat(TransferMatching.seasonsAndEpisodes("Dobi.S01E04.Staffel 1")).containsExactlyInAnyOrder("s1e4", "s1")
    }

    @Test
    fun shouldGetETABeforeFirstFile() {
        // Given
        val torrent = Torrent("Test")
        torrent.sizeInMB = 1000.0
        val torrentFile = TorrentFile(
            id = "", name = "",
            filesize = (1024 * 1024 * 500).toLong(),
            url = ""
        )
        // When
        val uploadStatusString = UploadProgress.getUploadStatusString(torrent, listOf(torrentFile), 0, null)
        // Then
        assertThat(uploadStatusString).doesNotMatch("Uploading: 0/1 done ETA: 00:00:00")
    }

    @Test
    fun shouldBuildProperFilenames() {
        // When
        val filename = DownloadFileNames.buildFilename("www.url.lol - Movie Title 2018", "www.movie-url.lol-movie_title_2018.mkv")
        // Then
        assertThat(filename).isEqualTo("Movie.Title.2018.mkv")
    }

    @Test
    fun shouldBuildProperFilenamesWithoutQuotesAndTorrentInName() {
        // When
        val filename = DownloadFileNames.buildFilename("\"www.url.lol - Movie Title 2018.torrent\"", "www.movie-url.lol-movie_title_2018.mkv")
        // Then
        assertThat(filename).isEqualTo("Movie.Title.2018.mkv")
    }

    @Test
    fun shouldBuildProperFilenameFromFileIfEmptyName() {
        // When
        val filename = DownloadFileNames.buildFilename("", "www.movie-url.lol-movie.title.2018.mkv")
        // Then
        assertThat(filename).isEqualTo("movie.title.2018.mkv")
    }

    @Test
    fun shouldNotPutTheQueryOfTheUrlIntoFileNames() {
        val url = "https://cdn.example/dl/abc/movie.title.2018.mkv?token=secret123#part"

        assertThat(DownloadFileNames.extractFileNameFromUrl(url)).isEqualTo("movie.title.2018.mkv")
        assertThat(DownloadFileNames.buildFilename("Movie Title 2018", url)).isEqualTo("Movie.Title.2018.mkv")
        assertThat(DownloadFileNames.buildFilename(null, url)).isEqualTo("movie.title.2018.mkv")
        // a link without an ending adds none, neither the url nor a part of it
        assertThat(DownloadFileNames.buildFilename("Movie Title 2018", "https://cdn.example/dl/?token=secret123")).isEqualTo("Movie.Title.2018")
    }

    @Test
    fun shouldBuildProperFilenameFromFileIfNullName() {
        // When
        val filename = DownloadFileNames.buildFilename(null, "www.movie-url.lol-movie.title.2018.mkv")
        // Then
        assertThat(filename).isEqualTo("movie.title.2018.mkv")
    }

    @Test
    fun shouldNotUseMagnetUriAsTransferNameWhenAddingTorrent() {
        // Given
        val savedTransfer = slot<Transfer>()
        every { transferService.save(capture(savedTransfer)) } just Runs
        val torrent = SearchHit.of("magnet:?xt=urn:btih:10e93389d579ba4538c68b8d297268a81620fae2&tr=udp%3A%2F%2Ftracker.org%3A6969&dn=Some.Movie.2020")
        // When
        multifileHosterService.addTorrentToTransfer(torrent)
        // Then
        assertThat(savedTransfer.captured.name).isEqualTo("Some.Movie.2020")
        assertThat(savedTransfer.captured.uri).isEqualTo(torrent.magnetUri)
    }

    @Test
    fun shouldNotUseMagnetUriAsTransferNameWhenAddingTorrentWithoutDn() {
        // Given
        val savedTransfer = slot<Transfer>()
        every { transferService.save(capture(savedTransfer)) } just Runs
        val torrent = SearchHit.of("magnet:?xt=urn:btih:10e93389d579ba4538c68b8d297268a81620fae2")
        // When
        multifileHosterService.addTorrentToTransfer(torrent)
        // Then
        assertThat(savedTransfer.captured.name).doesNotContain("magnet:")
    }

    @Test
    fun shouldPrefixTransferNameWithMediaTitleWhenRemoteMediaIdIsPresent() {
        // Given
        val savedTransfer = slot<Transfer>()
        every { transferService.save(capture(savedTransfer)) } just Runs
        every { mediaProxyService.findByRemoteMediaId("{tmdb-27205}", "Ivakisaka.2010.1080p", null) } returns
                MediaItem(title = "Ivakisaka", year = 2010, type = MediaType.Movie, id = "{tmdb-27205}")
        val torrent = SearchHit.of("magnet:?xt=urn:btih:10e93389d579ba4538c68b8d297268a81620fae2&dn=Ivakisaka.2010.1080p")
        // When
        multifileHosterService.addTorrentToTransfer(torrent, "{tmdb-27205}")
        // Then
        assertThat(savedTransfer.captured.name).isEqualTo("Ivakisaka | Ivakisaka.2010.1080p")
        assertThat(savedTransfer.captured.hosterName).isEqualTo("Ivakisaka.2010.1080p")
        assertThat(savedTransfer.captured.mediaTitle).isEqualTo("Ivakisaka")
        assertThat(savedTransfer.captured.remoteMediaId).isEqualTo("{tmdb-27205}")
        assertThat(savedTransfer.captured.mediaType).isEqualTo(MediaType.Movie)
    }

    @Test
    fun shouldUseGivenMediaTypeForRemoteMediaIdLookupWhenAddingTorrent() {
        // Given
        val savedTransfer = slot<Transfer>()
        every { transferService.save(capture(savedTransfer)) } just Runs
        every { mediaProxyService.findByRemoteMediaId("{tmdb-1396}", any(), MediaType.Series) } returns
                MediaItem(title = "Bacozami Bap", year = 2008, type = MediaType.Series, id = "{tmdb-1396}")
        val torrent = SearchHit.of("magnet:?xt=urn:btih:10e93389d579ba4538c68b8d297268a81620fae2&dn=Bacozami.Bap.S01")
        // When
        multifileHosterService.addTorrentToTransfer(torrent, "{tmdb-1396}", MediaType.Series)
        // Then
        assertThat(savedTransfer.captured.name).isEqualTo("Bacozami Bap | Bacozami.Bap.S01")
        assertThat(savedTransfer.captured.mediaType).isEqualTo(MediaType.Series)
    }

    @Test
    fun shouldKeepGivenMediaTypeWhenMediaItemForRemoteMediaIdIsNotFound() {
        val savedTransfer = slot<Transfer>()
        every { transferService.save(capture(savedTransfer)) } just Runs
        every { mediaProxyService.findByRemoteMediaId(any(), any(), any()) } returns null
        val torrent = SearchHit.of("magnet:?xt=urn:btih:10e93389d579ba4538c68b8d297268a81620fae2&dn=Bacozami.Bap.S01")

        multifileHosterService.addTorrentToTransfer(torrent, "{tmdb-1396}", MediaType.Series)

        assertThat(savedTransfer.captured.mediaType).isEqualTo(MediaType.Series)
    }

    @Test
    fun shouldKeepHosterNameWhenMediaItemForRemoteMediaIdIsNotFound() {
        // Given
        val savedTransfer = slot<Transfer>()
        every { transferService.save(capture(savedTransfer)) } just Runs
        every { mediaProxyService.findByRemoteMediaId(any(), any(), any()) } returns null
        val torrent = SearchHit.of("magnet:?xt=urn:btih:10e93389d579ba4538c68b8d297268a81620fae2&dn=Ivakisaka.2010.1080p")
        // When
        multifileHosterService.addTorrentToTransfer(torrent, "{tmdb-27205}")
        // Then
        assertThat(savedTransfer.captured.name).isEqualTo("Ivakisaka.2010.1080p")
    }

    @Test
    fun shouldMatchTorrentByNameIgnoringMediaTitlePrefix() {
        val transfer = Transfer(hosterName = "Ivakisaka.2010.1080p", mediaTitle = "Ivakisaka", remoteMediaId = "{tmdb-27205}")
        val torrent = Torrent("Premiumize").apply { name = "Ivakisaka.2010.1080p" }

        assertThat(TransferMatching.transferMatchedTorrentByName(transfer, torrent)).isTrue()
    }

    @Test
    fun shouldKeepMediaTitlePrefixWhenHosterNameIsUpdated() {
        val transfer = Transfer(hosterName = "Ivakisaka.2010.1080p", mediaTitle = "Ivakisaka", remoteMediaId = "{tmdb-27205}")

        transfer.hosterName = "Ivakisaka.2010.1080p.BluRay"

        assertThat(transfer.name).isEqualTo("Ivakisaka | Ivakisaka.2010.1080p.BluRay")
    }

    @Test
    fun shouldSplitTheNameOfAnOlderTransferOnlyIfItWasDownloadedForATitle() {
        assertThat(Transfer.splitName("Ivakisaka | Ivakisaka.2010.1080p", hasRemoteMediaId = true)).isEqualTo("Ivakisaka" to "Ivakisaka.2010.1080p")
        assertThat(Transfer.splitName("Some | Name", hasRemoteMediaId = false)).isEqualTo(null to "Some | Name")
        assertThat(Transfer.splitName("Ivakisaka.2010.1080p", hasRemoteMediaId = true)).isEqualTo(null to "Ivakisaka.2010.1080p")
        assertThat(Transfer(hosterName = "Some | Name").name).isEqualTo("Some | Name")
    }

    @Test
    fun shouldGetTransferToBeDownloaded() {
        val transfer1 = Transfer(hosterName = "T1", transferStatus = TransferStatus.ADDED)
        val transfer2 = Transfer(hosterName = "T2", source = "Premiumize", transferStatus = TransferStatus.READY_TO_BE_DOWNLOADED, sizeInBytes = 1000L)
        val transfer3 = Transfer(hosterName = "T3", source = "Premiumize", transferStatus = TransferStatus.READY_TO_BE_DOWNLOADED, sizeInBytes = 2000L)

        stubTransfers(listOf(transfer1, transfer2, transfer3))

        val result = multifileHosterService.getTransferToBeDownloaded()
        assertThat(result).isEqualTo(transfer2)
    }

    @Test
    fun shouldOnlyGetTransfersWhichFitIntoTheFreeSpace() {
        val big = Transfer(hosterName = "Big", source = "Premiumize", transferStatus = TransferStatus.READY_TO_BE_DOWNLOADED, sizeInBytes = 3000L, updated = Instant.ofEpochSecond(1))
        val small = Transfer(hosterName = "Small", source = "Premiumize", transferStatus = TransferStatus.READY_TO_BE_DOWNLOADED, sizeInBytes = 1000L, updated = Instant.ofEpochSecond(2))
        stubTransfers(listOf(big, small))
        every { cloudService.freeSpaceInBytes } returns 2000L

        assertThat(multifileHosterService.getTransferToBeDownloaded()).isEqualTo(small)

        every { cloudService.freeSpaceInBytes } returns 500L
        assertThat(multifileHosterService.getTransferToBeDownloaded()).isNull()

        // unknown free space or an unknown size don't hold a download back
        every { cloudService.freeSpaceInBytes } returns null
        assertThat(multifileHosterService.getTransferToBeDownloaded()).isEqualTo(big)
        every { cloudService.freeSpaceInBytes } returns 500L
        val unknownSize = Transfer(hosterName = "Unknown", source = "Premiumize", transferStatus = TransferStatus.READY_TO_BE_DOWNLOADED, updated = Instant.ofEpochSecond(3))
        stubTransfers(listOf(big, small, unknownSize))
        assertThat(multifileHosterService.getTransferToBeDownloaded()).isEqualTo(unknownSize)
    }

    @Test
    fun shouldNotAskForTheFreeSpaceWithoutTransfersToDownload() {
        stubTransfers(listOf(Transfer(hosterName = "T1", transferStatus = TransferStatus.ADDED)))

        assertThat(multifileHosterService.getTransferToBeDownloaded()).isNull()
        verify(exactly = 0) { cloudService.freeSpaceInBytes }
    }

    @Test
    fun shouldDownloadSingleFileTransferUsingMediaProxyAndContentRenamer() {
        val transfer = Transfer(
            hosterName = "Ivakisaka.2010.1080p.mkv",
            transferStatus = TransferStatus.READY_TO_BE_DOWNLOADED,
            remoteId = "remote-123",
            remoteMediaId = "{tmdb-27205}",
            source = "Premiumize"
        )
        val mediaItem = MediaItem(title = "Ivakisaka", year = 2010, type = MediaType.Movie, id = "{tmdb-27205}")

        stubTransfers(listOf(transfer))
        every { mediaProxyService.findByRemoteMediaId("{tmdb-27205}", any(), any()) } returns mediaItem
        every { LibraryPaths.getSafeTitle(mediaItem) } returns "Ivakisaka"
        every { EpisodeParser.extractSeasonAndEpisode(any(), mediaItem) } returns Pair(null, null)
        every { LibraryPaths.getTargetFile(any(), mediaItem, "Ivakisaka", null, null, any()) } returns "/destination/Movies/I/Ivakisaka {tmdb-27205}.mkv"

        val torrentFile = TorrentFile(name = "Ivakisaka.mkv", url = "http://premiumize.me/dl/ivakisaka.mkv", filesize = 1000L)
        val folderResponse = "{\"status\":\"success\",\"content\":[{\"id\":\"f1\",\"name\":\"Ivakisaka.mkv\",\"type\":\"file\",\"size\":1000,\"link\":\"http://premiumize.me/dl/ivakisaka.mkv\"}]}"
        every { httpHelper.getPage(match { it.contains("folder/list") }) } returns folderResponse

        multifileHosterService.checkForDownloadableTorrentsAndDownloadTheFirst()

        io.mockk.verify { transferService.delete(transfer) }
    }

    @Test
    fun shouldPutEpisodesNumberedFromSeasonOneIntoTheQueuedSeason() {
        val transfer = Transfer(
            hosterName = "Dobi.S07", transferStatus = TransferStatus.READY_TO_BE_DOWNLOADED, remoteId = "remote-123",
            remoteMediaId = "{tvdb-1}", source = "Premiumize", season = 7
        )
        val mediaItem = MediaItem(title = "Dobi", type = MediaType.Series, id = "{tvdb-1}")

        stubTransfers(listOf(transfer))
        every { mediaProxyService.findByRemoteMediaId("{tvdb-1}", any(), any()) } returns mediaItem
        every { LibraryPaths.getSafeTitle(mediaItem) } returns "Dobi"
        every { EpisodeParser.extractSeasonAndEpisode(any(), mediaItem) } returns Pair(1, 3)
        every { LibraryPaths.getTargetFile(any(), mediaItem, "Dobi", 7, 3, any()) } returns "/destination/Dobi.S07E03.mkv"
        every { httpHelper.getPage(match { it.contains("folder/list") }) } returns
                "{\"status\":\"success\",\"content\":[{\"id\":\"f1\",\"name\":\"Dobi.S01E03.mkv\",\"type\":\"file\",\"size\":800,\"link\":\"http://premiumize.me/dl/e.mkv\"}]}"

        multifileHosterService.checkForDownloadableTorrentsAndDownloadTheFirst()

        verify { rcloneUploader.copyUrl(any(), "/destination/Dobi.S07E03.mkv", any(), any()) }
    }

    @Test
    fun shouldNotDownloadTheExtrasOfAMovie() {
        val transfer = Transfer(
            hosterName = "Ivakisaka.2010.1080p",
            transferStatus = TransferStatus.READY_TO_BE_DOWNLOADED,
            remoteId = "remote-123",
            remoteMediaId = "{tmdb-27205}",
            source = "Premiumize"
        )
        val mediaItem = MediaItem(title = "Ivakisaka", year = 2010, type = MediaType.Movie, id = "{tmdb-27205}")

        stubTransfers(listOf(transfer))
        every { mediaProxyService.findByRemoteMediaId("{tmdb-27205}", any(), any()) } returns mediaItem
        every { LibraryPaths.getSafeTitle(mediaItem) } returns "Ivakisaka"
        every { EpisodeParser.extractSeasonAndEpisode(any(), mediaItem) } returns Pair(null, null)
        every { LibraryPaths.getTargetFile(any(), mediaItem, "Ivakisaka", null, null, any()) } returns "/destination/Movies/I/Ivakisaka {tmdb-27205}.mkv"
        val folderResponse = "{\"status\":\"success\",\"content\":[" +
                "{\"id\":\"f1\",\"name\":\"Ivakisaka.mkv\",\"type\":\"file\",\"size\":800,\"link\":\"http://premiumize.me/dl/movie.mkv\"}," +
                "{\"id\":\"f2\",\"name\":\"Trailer.mkv\",\"type\":\"file\",\"size\":200,\"link\":\"http://premiumize.me/dl/trailer.mkv\"}]}"
        every { httpHelper.getPage(match { it.contains("folder/list") }) } returns folderResponse

        multifileHosterService.checkForDownloadableTorrentsAndDownloadTheFirst()

        verify(exactly = 1) { rcloneUploader.copyUrl(any(), any(), any(), any()) }
        verify { rcloneUploader.copyUrl("http://premiumize.me/dl/movie.mkv", any(), any(), any()) }
        verify { transferService.delete(transfer) }
    }

    @Test
    fun shouldUseStoredMediaTypeForRemoteMediaIdLookup() {
        val transfer = Transfer(
            hosterName = "Ivakisaka.2010.1080p",
            mediaTitle = "Ivakisaka",
            transferStatus = TransferStatus.READY_TO_BE_DOWNLOADED,
            remoteId = "remote-123",
            remoteMediaId = "{tmdb-27205}",
            mediaType = MediaType.Movie,
            source = "Premiumize"
        )
        val mediaItem = MediaItem(title = "Ivakisaka", year = 2010, type = MediaType.Movie, id = "{tmdb-27205}")

        stubTransfers(listOf(transfer))
        every { mediaProxyService.findByRemoteMediaId("{tmdb-27205}", "Ivakisaka.2010.1080p", MediaType.Movie) } returns mediaItem
        every { LibraryPaths.getSafeTitle(mediaItem) } returns "Ivakisaka"
        every { EpisodeParser.extractSeasonAndEpisode(any(), mediaItem) } returns Pair(null, null)
        every { LibraryPaths.getTargetFile(any(), mediaItem, "Ivakisaka", null, null, any()) } returns "/destination/Movies/I/Ivakisaka {tmdb-27205}.mkv"
        val folderResponse = "{\"status\":\"success\",\"content\":[{\"id\":\"f1\",\"name\":\"Ivakisaka.mkv\",\"type\":\"file\",\"size\":1000,\"link\":\"http://premiumize.me/dl/ivakisaka.mkv\"}]}"
        every { httpHelper.getPage(match { it.contains("folder/list") }) } returns folderResponse

        multifileHosterService.checkForDownloadableTorrentsAndDownloadTheFirst()

        io.mockk.verify { mediaProxyService.findByRemoteMediaId("{tmdb-27205}", "Ivakisaka.2010.1080p", MediaType.Movie) }
        io.mockk.verify { LibraryPaths.getTargetFile(any(), mediaItem, "Ivakisaka", null, null, any()) }
    }

    @Test
    fun shouldUseSeasonAndEpisodeFromContentRenamerForSeries() {
        val transfer = Transfer(
            hosterName = "Bacozami.Bap.E05",
            transferStatus = TransferStatus.READY_TO_BE_DOWNLOADED,
            remoteId = "remote-456",
            remoteMediaId = "{tvdb-81189}",
            source = "Premiumize"
        )
        val mediaItem = MediaItem(title = "Bacozami Bap", year = 2008, type = MediaType.Series, id = "{tvdb-81189}")

        stubTransfers(listOf(transfer))
        every { mediaProxyService.findByRemoteMediaId("{tvdb-81189}", any(), any()) } returns mediaItem
        every { LibraryPaths.getSafeTitle(mediaItem) } returns "Bacozami Bap"
        every { EpisodeParser.extractSeasonAndEpisode(any(), mediaItem) } returns Pair(1, 5)
        every { LibraryPaths.getTargetFile(any(), mediaItem, "Bacozami Bap", 1, 5, any()) } returns "/destination/Series-Shows/B/Bacozami Bap {tvdb-81189}/Season 1/Bacozami Bap.S01E05.mkv"
        val folderResponse = "{\"status\":\"success\",\"content\":[{\"id\":\"f1\",\"name\":\"Bacozami.Bap.E05.mkv\",\"type\":\"file\",\"size\":1000,\"link\":\"http://premiumize.me/dl/bb05.mkv\"}]}"
        every { httpHelper.getPage(match { it.contains("folder/list") }) } returns folderResponse

        multifileHosterService.checkForDownloadableTorrentsAndDownloadTheFirst()

        io.mockk.verify { LibraryPaths.getTargetFile(any(), mediaItem, "Bacozami Bap", 1, 5, any()) }
    }

    @Test
    fun shouldDownloadMultiFileSeriesTransferUsingMediaProxyAndContentRenamer() {
        val transfer = Transfer(
            hosterName = "Bacozami.Bap.S01",
            transferStatus = TransferStatus.READY_TO_BE_DOWNLOADED,
            remoteId = "remote-456",
            remoteMediaId = "{tvdb-81189}",
            source = "Premiumize"
        )
        val mediaItem = MediaItem(title = "Bacozami Bap", year = 2008, type = MediaType.Series, id = "{tvdb-81189}")

        stubTransfers(listOf(transfer))
        every { mediaProxyService.findByRemoteMediaId("{tvdb-81189}", any(), any()) } returns mediaItem
        every { LibraryPaths.getSafeTitle(mediaItem) } returns "Bacozami Bap"
        every { EpisodeParser.extractSeasonAndEpisode(any(), mediaItem) } returns Pair(1, 1)
        every { LibraryPaths.getTargetFile(any(), mediaItem, "Bacozami Bap", 1, 1, any()) } returns "/destination/Series-Shows/B/Bacozami Bap {tvdb-81189}/Season 1/Bacozami Bap.S01E01.mkv"

        val folderResponse = "{\"status\":\"success\",\"content\":[" +
                "{\"id\":\"f1\",\"name\":\"Bacozami.Bap.S01E01.mkv\",\"type\":\"file\",\"size\":1000,\"link\":\"http://premiumize.me/dl/bb01.mkv\"}," +
                "{\"id\":\"f2\",\"name\":\"Bacozami.Bap.S01E02.mkv\",\"type\":\"file\",\"size\":1000,\"link\":\"http://premiumize.me/dl/bb02.mkv\"}" +
                "]}"
        every { httpHelper.getPage(match { it.contains("folder/list") }) } returns folderResponse

        multifileHosterService.checkForDownloadableTorrentsAndDownloadTheFirst()

        io.mockk.verify { transferService.delete(transfer) }
    }

    @Test
    fun shouldNotOverwriteAnEpisodeWithAnotherFileDetectedAsTheSameEpisode() {
        val transfer = Transfer(
            hosterName = "Bacozami.Bap.S01",
            transferStatus = TransferStatus.READY_TO_BE_DOWNLOADED,
            remoteId = "remote-456",
            remoteMediaId = "{tvdb-81189}",
            source = "Premiumize"
        )
        val mediaItem = MediaItem(title = "Bacozami Bap", year = 2008, type = MediaType.Series, id = "{tvdb-81189}")
        val showFolder = "/destination/Series-Shows/B/Bacozami Bap {tvdb-81189}"

        stubTransfers(listOf(transfer))
        every { mediaProxyService.findByRemoteMediaId("{tvdb-81189}", any(), any()) } returns mediaItem
        every { LibraryPaths.getSafeTitle(mediaItem) } returns "Bacozami Bap"
        // a numbered preview is detected as episode 1 as well
        every { EpisodeParser.extractSeasonAndEpisode(any(), mediaItem) } answers { Pair(1, if (firstArg<java.io.File>().name.contains("E02")) 2 else 1) }
        every { LibraryPaths.getTargetFile(any(), mediaItem, "Bacozami Bap", 1, any(), any()) } answers { "$showFolder/Season 1/Bacozami Bap.S01E0${arg<Int>(4)}.mkv" }
        every { LibraryPaths.getTargetFile(any(), mediaItem, "Bacozami Bap", null, null, any()) } answers { "$showFolder/${firstArg<java.io.File>().name}" }
        // the preview comes last, it must neither replace the episode nor be the one which keeps the episode's name
        every { httpHelper.getPage(match { it.contains("folder/list") }) } returns "{\"status\":\"success\",\"content\":[" +
                "{\"id\":\"f1\",\"name\":\"Bacozami Bap - S01E01.mkv\",\"type\":\"file\",\"size\":400000000,\"link\":\"http://premiumize.me/dl/bb01.mkv\"}," +
                "{\"id\":\"f3\",\"name\":\"Bacozami Bap - S01E02.mkv\",\"type\":\"file\",\"size\":400000000,\"link\":\"http://premiumize.me/dl/bb02.mkv\"}," +
                "{\"id\":\"f2\",\"name\":\"Bacozami Bap - PV1.mkv\",\"type\":\"file\",\"size\":5000000,\"link\":\"http://premiumize.me/dl/pv1.mkv\"}" +
                "]}"
        val targets = mutableMapOf<String, String>()
        every { rcloneUploader.copyUrl(any(), any(), any(), any()) } answers { targets[firstArg()] = secondArg(); true }

        multifileHosterService.checkForDownloadableTorrentsAndDownloadTheFirst()

        assertThat(targets).containsExactlyInAnyOrderEntriesOf(
            mapOf(
                "http://premiumize.me/dl/bb01.mkv" to "$showFolder/Season 1/Bacozami Bap.S01E01.mkv",
                "http://premiumize.me/dl/bb02.mkv" to "$showFolder/Season 1/Bacozami Bap.S01E02.mkv",
                "http://premiumize.me/dl/pv1.mkv" to "$showFolder/Bacozami Bap - PV1.mkv"
            )
        )
        verify { transferService.delete(transfer) }
    }

    @Test
    fun shouldKeepTransferAndRemoteTorrentWhenSingleFileDownloadFails() {
        val transfer = Transfer(
            hosterName = "Ivakisaka.2010.1080p.mkv",
            transferStatus = TransferStatus.READY_TO_BE_DOWNLOADED,
            remoteId = "remote-123",
            source = "Premiumize"
        )
        stubTransfers(listOf(transfer))
        every { cloudService.buildDestinationPath(any(), any()) } returns Pair("I", "/destination/Movies/I/")
        every { httpHelper.getPage(match { it.contains("folder/list") }) } returns
                "{\"status\":\"success\",\"content\":[{\"id\":\"f1\",\"name\":\"Ivakisaka.mkv\",\"type\":\"file\",\"size\":1000,\"link\":\"http://premiumize.me/dl/ivakisaka.mkv\"}]}"
        every { rcloneUploader.copyUrl(any(), any(), any(), any()) } returns false

        multifileHosterService.checkForDownloadableTorrentsAndDownloadTheFirst()

        verify(exactly = 0) { transferService.delete(any()) }
        verify(exactly = 0) { httpHelper.getPage(match { it.contains("transfer/delete") }) }
        assertThat(transfer.transferStatus).isEqualTo(TransferStatus.READY_TO_BE_DOWNLOADED)
    }

    @Test
    fun shouldNotWriteOutsideOfTheTargetFolderWithNamesFromTheTorrent() {
        val transfer = Transfer(hosterName = "../../Evil", transferStatus = TransferStatus.READY_TO_BE_DOWNLOADED, remoteId = "remote-789", source = "Premiumize")
        stubTransfers(listOf(transfer))
        every { cloudService.buildDestinationPath(any(), any()) } returns Pair("E", "/destination/Movies/E/")
        every { httpHelper.getPage(match { it.contains("folder/list") }) } returns "{\"status\":\"success\",\"content\":[" +
                "{\"id\":\"f1\",\"name\":\"../a.mkv\",\"type\":\"file\",\"size\":1000,\"link\":\"http://premiumize.me/dl/a.mkv\"}," +
                "{\"id\":\"f2\",\"name\":\"Sub/../../b.mkv\",\"type\":\"file\",\"size\":1000,\"link\":\"http://premiumize.me/dl/b.mkv\"}" +
                "]}"
        val targets = mutableListOf<String>()
        every { rcloneUploader.copyUrl(any(), capture(targets), any(), any()) } returns true

        multifileHosterService.checkForDownloadableTorrentsAndDownloadTheFirst()

        assertThat(targets).hasSize(2).allMatch { it.startsWith("/destination/Movies/E/") && !it.contains("..") }
        assertThat(targets).contains("/destination/Movies/E/Evil/a.mkv", "/destination/Movies/E/Evil/Sub/b.mkv")
    }

    @Test
    fun shouldMakeNamesFromATorrentSafe() {
        assertThat(boat.rename.LibraryPaths.getSafeName("../..")).isEqualTo("download")
        assertThat(boat.rename.LibraryPaths.getSafeName("a/b:c")).isEqualTo("a bc")
        assertThat(boat.rename.LibraryPaths.getSafeRelativePath("./Sub\\..\\x.mkv")).isEqualTo("Sub/x.mkv")
        assertThat(boat.rename.LibraryPaths.getSafeRelativePath("..")).isEqualTo("download")
    }

    @Test
    fun shouldKeepTransferAndRemoteTorrentWhenOneFileOfMultiFileDownloadFails() {
        val transfer = Transfer(
            hosterName = "Bacozami.Bap.S01",
            transferStatus = TransferStatus.READY_TO_BE_DOWNLOADED,
            remoteId = "remote-456",
            source = "Premiumize"
        )
        stubTransfers(listOf(transfer))
        every { cloudService.buildDestinationPath(any(), any()) } returns Pair("B", "/destination/Series-Shows/B/Bacozami.Bap/")
        every { httpHelper.getPage(match { it.contains("folder/list") }) } returns "{\"status\":\"success\",\"content\":[" +
                "{\"id\":\"f1\",\"name\":\"Bacozami.Bap.S01E01.mkv\",\"type\":\"file\",\"size\":1000,\"link\":\"http://premiumize.me/dl/bb01.mkv\"}," +
                "{\"id\":\"f2\",\"name\":\"Bacozami.Bap.S01E02.mkv\",\"type\":\"file\",\"size\":1000,\"link\":\"http://premiumize.me/dl/bb02.mkv\"}" +
                "]}"
        every { rcloneUploader.copyUrl("http://premiumize.me/dl/bb02.mkv", any(), any(), any()) } returns false

        multifileHosterService.checkForDownloadableTorrentsAndDownloadTheFirst()

        verify(exactly = 0) { transferService.delete(any()) }
        verify(exactly = 0) { httpHelper.getPage(match { it.contains("transfer/delete") }) }
        assertThat(transfer.transferStatus).isEqualTo(TransferStatus.READY_TO_BE_DOWNLOADED)
    }

    @Test
    fun shouldDeleteTransferAndRemoteTorrentAfterSuccessfulDownload() {
        val transfer = Transfer(
            hosterName = "Ivakisaka.2010.1080p.mkv",
            transferStatus = TransferStatus.READY_TO_BE_DOWNLOADED,
            remoteId = "remote-123",
            source = "Premiumize"
        )
        stubTransfers(listOf(transfer))
        every { cloudService.buildDestinationPath(any(), any()) } returns Pair("I", "/destination/Movies/I/")
        every { httpHelper.getPage(match { it.contains("folder/list") }) } returns
                "{\"status\":\"success\",\"content\":[{\"id\":\"f1\",\"name\":\"Ivakisaka.mkv\",\"type\":\"file\",\"size\":1000,\"link\":\"http://premiumize.me/dl/ivakisaka.mkv\"}]}"

        multifileHosterService.checkForDownloadableTorrentsAndDownloadTheFirst()

        verify { transferService.delete(transfer) }
        verify { httpHelper.getPage(match { it.contains("transfer/delete") && it.contains("remote-123") }) }
    }

    private fun stubUploadableTransfers(vararg names: String): MutableList<Transfer> {
        val transfers = names.map {
            Transfer(hosterName = it, transferStatus = TransferStatus.READY_TO_BE_DOWNLOADED, remoteId = "remote-$it", source = "Premiumize")
        }.toMutableList()
        every { transferService.getAll() } answers { transfers.toList() }
        every { transferService.getById(any()) } answers { transfers.firstOrNull { it.id == firstArg<String>() } }
        every { transferService.delete(any()) } answers { transfers.remove(firstArg<Transfer>()) }
        every { rcloneUploader.isInstalled() } returns true
        every { cloudService.isTargetFolderReady } returns true
        every { cloudService.buildDestinationPath(any(), any()) } returns Pair("I", "/destination/Movies/I/")
        every { httpHelper.getPage(match { it.contains("folder/list") }) } returns
                "{\"status\":\"success\",\"content\":[{\"id\":\"f1\",\"name\":\"Ivakisaka.mkv\",\"type\":\"file\",\"size\":1000,\"link\":\"http://premiumize.me/dl/ivakisaka.mkv\"}]}"
        return transfers
    }

    @Test
    fun shouldUploadTheWaitingTransfersOneAfterAnother() {
        val transfers = stubUploadableTransfers("Ivakisaka", "Arapef")

        multifileHosterService.checkForDownloadableTorrentsAndDownload()

        assertThat(transfers).isEmpty()
        verify(exactly = 2) { rcloneUploader.copyUrl(any(), any(), any(), any()) }
    }

    @Test
    fun shouldNotContinueWithTheNextTransferAfterAFailedUpload() {
        val transfers = stubUploadableTransfers("Ivakisaka", "Arapef")
        every { rcloneUploader.copyUrl(any(), any(), any(), any()) } returns false

        multifileHosterService.checkForDownloadableTorrentsAndDownload()

        assertThat(transfers).hasSize(2)
        verify(exactly = 1) { rcloneUploader.copyUrl(any(), any(), any(), any()) }
    }

    @Test
    fun shouldTellOnceThatATransferBecameReady() {
        val transfer = Transfer(hosterName = "Ivakisaka", transferStatus = TransferStatus.ADDED_TO_MULTIHOSTER, remoteId = "remote-123", source = "Premiumize")
        stubTransfers(listOf(transfer))
        stubRemoteTransfers(
            "{\"id\":\"remote-123\",\"name\":\"Ivakisaka\",\"status\":\"finished\",\"folder_id\":\"folder-1\",\"file_id\":null," +
                    "\"src\":\"magnet:?xt=urn:btih:${"a".repeat(40)}\",\"message\":\"\",\"progress\":1}"
        )
        var calls = 0
        multifileHosterService.onTransferReady = { calls++ }

        multifileHosterService.updateTransferStatus()
        multifileHosterService.updateTransferStatus()

        assertThat(transfer.transferStatus).isEqualTo(TransferStatus.READY_TO_BE_DOWNLOADED)
        assertThat(calls).isEqualTo(1)
    }

    @Test
    fun shouldUpdateIndexOfLetterAfterSuccessfulDownload() {
        val transfer = Transfer(
            hosterName = "Ivakisaka.2010.1080p.mkv",
            transferStatus = TransferStatus.READY_TO_BE_DOWNLOADED,
            remoteId = "remote-123",
            source = "Premiumize"
        )
        stubTransfers(listOf(transfer))
        every { cloudService.buildDestinationPath(any(), any()) } returns Pair("I", "/destination/Movies/I/")
        every { httpHelper.getPage(match { it.contains("folder/list") }) } returns
                "{\"status\":\"success\",\"content\":[{\"id\":\"f1\",\"name\":\"Ivakisaka.mkv\",\"type\":\"file\",\"size\":1000,\"link\":\"http://premiumize.me/dl/ivakisaka.mkv\"}]}"

        multifileHosterService.checkForDownloadableTorrentsAndDownloadTheFirst()

        verify(timeout = 2000) { libraryIndex.refreshLetters(setOf("I")) }
    }

    @Test
    fun shouldOnlyUpdateUploadStatusOfDownloadedTransfer() {
        // a direct download url has no info hash, it must not match other transfers
        val otherTransfer = Transfer(
            hosterName = "Other",
            uri = "magnet:?xt=urn:btih:10e93389d579ba4538c68b8d297268a81620fae2",
            transferStatus = TransferStatus.DOWNLOADING_TO_MULTIHOSTER,
            source = "Premiumize"
        )
        val transfer = Transfer(
            hosterName = "movie.mkv",
            uri = "https://example.com/movie.mkv",
            transferStatus = TransferStatus.READY_TO_BE_DOWNLOADED,
            transferType = boat.model.TransferType.URL,
            source = "Premiumize"
        )
        stubTransfers(listOf(otherTransfer, transfer))
        every { cloudService.buildDestinationPath(any(), any()) } returns Pair("M", "/destination/transfer/M/")
        every { httpHelper.getPage(match { it.contains("folder/list") }) } returns
                "{\"status\":\"success\",\"content\":[{\"id\":\"f1\",\"name\":\"movie.mkv\",\"type\":\"file\",\"size\":1000,\"link\":\"http://premiumize.me/dl/movie.mkv\"}]}"

        multifileHosterService.checkForDownloadableTorrentsAndDownloadTheFirst()

        assertThat(otherTransfer.transferStatus).isEqualTo(TransferStatus.DOWNLOADING_TO_MULTIHOSTER)
        verify { transferService.delete(transfer) }
    }

    @Test
    fun shouldReuseRemainingTrafficForAShortTime() {
        multifileHosterService.getRemainingTrafficInMB()
        multifileHosterService.getRemainingTrafficInMB()
        multifileHosterService.getRemainingTrafficInMB()

        verify(exactly = 1) { httpHelper.getPage(match { it.contains("account/info") }) }
    }

    @Test
    fun shouldGiveUpWhenTheHosterKeepsReturningNoFiles() {
        val transfer = Transfer(
            hosterName = "Ivakisaka.2010.1080p.mkv",
            transferStatus = TransferStatus.READY_TO_BE_DOWNLOADED,
            remoteId = "remote-123",
            source = "Premiumize"
        )
        stubTransfers(listOf(transfer))
        every { httpHelper.getPage(match { it.contains("folder/list") }) } returns "{\"status\":\"success\",\"content\":[]}"

        repeat(MultifileHosterService.MAX_UPLOAD_TO_DRIVE_RETRIES + 1) {
            multifileHosterService.checkForDownloadableTorrentsAndDownloadTheFirst()
        }

        assertThat(transfer.transferStatus).isEqualTo(TransferStatus.UPLOAD_TO_DRIVE_FAILED)
        assertThat(transfer.feedbackMessage).contains("no files found")
        verify(exactly = 0) { rcloneUploader.copyUrl(any(), any(), any(), any()) }
        verify(exactly = 0) { transferService.delete(any()) }
    }

    @Test
    fun shouldTellTheUploaderTheSizeOfEachFile() {
        val transfer = Transfer(
            hosterName = "Bacozami.Bap.S01",
            transferStatus = TransferStatus.READY_TO_BE_DOWNLOADED,
            remoteId = "remote-123",
            source = "Premiumize"
        )
        stubTransfers(listOf(transfer))
        every { cloudService.buildDestinationPath(any(), any()) } returns Pair("B", "/destination/Series-Shows/B/Bacozami.Bap/")
        every { httpHelper.getPage(match { it.contains("folder/list") }) } returns "{\"status\":\"success\",\"content\":[" +
                "{\"id\":\"f1\",\"name\":\"Bacozami.Bap.S01E01.mkv\",\"type\":\"file\",\"size\":1000,\"link\":\"http://premiumize.me/dl/bb01.mkv\"}," +
                "{\"id\":\"f2\",\"name\":\"Bacozami.Bap.S01E02.mkv\",\"type\":\"file\",\"size\":2000,\"link\":\"http://premiumize.me/dl/bb02.mkv\"}" +
                "]}"

        multifileHosterService.checkForDownloadableTorrentsAndDownloadTheFirst()

        verify(exactly = 1) { rcloneUploader.copyUrl("http://premiumize.me/dl/bb01.mkv", any(), 1000L, any()) }
        verify(exactly = 1) { rcloneUploader.copyUrl("http://premiumize.me/dl/bb02.mkv", any(), 2000L, any()) }
    }

    @Test
    fun shouldCountFailedUploadsToDriveAndRetry() {
        val transfer = Transfer(
            hosterName = "Ivakisaka.2010.1080p.mkv",
            transferStatus = TransferStatus.READY_TO_BE_DOWNLOADED,
            remoteId = "remote-123",
            source = "Premiumize"
        )
        stubTransfers(listOf(transfer))
        every { cloudService.buildDestinationPath(any(), any()) } returns Pair("I", "/destination/Movies/I/")
        every { httpHelper.getPage(match { it.contains("folder/list") }) } returns
                "{\"status\":\"success\",\"content\":[{\"id\":\"f1\",\"name\":\"Ivakisaka.mkv\",\"type\":\"file\",\"size\":1000,\"link\":\"http://premiumize.me/dl/ivakisaka.mkv\"}]}"
        every { rcloneUploader.copyUrl(any(), any(), any(), any()) } returns false

        multifileHosterService.checkForDownloadableTorrentsAndDownloadTheFirst()
        assertThat(transfer.failedUploadsToDrive).isEqualTo(1)
        assertThat(transfer.transferStatus).isEqualTo(TransferStatus.READY_TO_BE_DOWNLOADED)

        multifileHosterService.checkForDownloadableTorrentsAndDownloadTheFirst()
        assertThat(transfer.failedUploadsToDrive).isEqualTo(2)
        assertThat(transfer.transferStatus).isEqualTo(TransferStatus.READY_TO_BE_DOWNLOADED)
    }

    @Test
    fun shouldGiveUpAfterMaximumRetriesAndKeepFilesOnHoster() {
        val transfer = Transfer(
            hosterName = "Ivakisaka.2010.1080p.mkv",
            transferStatus = TransferStatus.READY_TO_BE_DOWNLOADED,
            remoteId = "remote-123",
            source = "Premiumize",
            failedUploadsToDrive = MultifileHosterService.MAX_UPLOAD_TO_DRIVE_RETRIES
        )
        stubTransfers(listOf(transfer))
        every { cloudService.buildDestinationPath(any(), any()) } returns Pair("I", "/destination/Movies/I/")
        every { httpHelper.getPage(match { it.contains("folder/list") }) } returns
                "{\"status\":\"success\",\"content\":[{\"id\":\"f1\",\"name\":\"Ivakisaka.mkv\",\"type\":\"file\",\"size\":1000,\"link\":\"http://premiumize.me/dl/ivakisaka.mkv\"}]}"
        every { rcloneUploader.copyUrl(any(), any(), any(), any()) } returns false

        multifileHosterService.checkForDownloadableTorrentsAndDownloadTheFirst()

        assertThat(transfer.transferStatus).isEqualTo(TransferStatus.UPLOAD_TO_DRIVE_FAILED)
        verify(exactly = 0) { transferService.delete(any()) }
        verify(exactly = 0) { httpHelper.getPage(match { it.contains("transfer/delete") }) }

        // the next download is checked against the space left after this one
        verify { cloudService.forgetFreeSpace() }

        // a failed transfer is not picked again
        assertThat(multifileHosterService.getTransferToBeDownloaded()).isNull()
    }

    @Test
    fun shouldNotResetFailedTransferToReadyFromHosterStatus() {
        val transfer = Transfer(
            hosterName = "Ivakisaka.2010.1080p.mkv",
            transferStatus = TransferStatus.UPLOAD_TO_DRIVE_FAILED,
            remoteId = "remote-123",
            uri = "magnet:?xt=urn:btih:10e93389d579ba4538c68b8d297268a81620fae2",
            source = "Premiumize"
        )
        stubTransfers(listOf(transfer))
        every { httpHelper.getPage(match { it.contains("transfer/list") }) } returns
                "{\"status\":\"success\",\"transfers\":[{\"id\":\"remote-123\",\"name\":\"Ivakisaka.2010.1080p.mkv\",\"status\":\"finished\"," +
                "\"folder_id\":\"folder-1\",\"file_id\":null,\"src\":\"magnet:?xt=urn:btih:10e93389d579ba4538c68b8d297268a81620fae2\",\"message\":\"\",\"progress\":1}]}"

        multifileHosterService.updateTransferStatus()

        assertThat(transfer.transferStatus).isEqualTo(TransferStatus.UPLOAD_TO_DRIVE_FAILED)
    }

    @Test
    fun shouldReuseTheTorrentsOfTheHostersUntilBoatChangesThem() {
        stubRemoteTransfers(remoteTransfer("remote-123", "Ivakisaka.2010.1080p.mkv", "10e93389d579ba4538c68b8d297268a81620fae2"))

        val first = multifileHosterService.remoteTorrents
        first.single().remoteStatusText = "changed by the caller"
        val second = multifileHosterService.remoteTorrents

        verify(exactly = 1) { httpHelper.getPage(match { it.contains("transfer/list") }) }
        // each caller gets its own copies
        assertThat(second.single().remoteStatusText).isNotEqualTo("changed by the caller")

        multifileHosterService.delete(second.single())
        multifileHosterService.remoteTorrents
        verify(exactly = 2) { httpHelper.getPage(match { it.contains("transfer/list") }) }
    }

    @Test
    fun shouldOnlySaveATransferWhenTheHosterReportsAChange() {
        val hash = "10e93389d579ba4538c68b8d297268a81620fae2"
        val transfer = Transfer(
            hosterName = "Ivakisaka.2010.1080p.mkv", transferStatus = TransferStatus.ADDED_TO_MULTIHOSTER, remoteId = "remote-123",
            uri = "magnet:?xt=urn:btih:$hash", source = "Premiumize",
        )
        stubTransfers(listOf(transfer))
        stubRemoteTransfers(remoteTransfer("remote-123", "Ivakisaka.2010.1080p.mkv", hash, status = "finished", progress = 1.0))

        multifileHosterService.updateTransferStatus()
        multifileHosterService.updateTransferStatus()

        assertThat(transfer.transferStatus).isEqualTo(TransferStatus.READY_TO_BE_DOWNLOADED)
        verify(exactly = 1) { transferService.save(transfer) }
    }

    private fun remoteTransfer(id: String, name: String, hash: String, status: String = "running", progress: Double = 0.5) =
        "{\"id\":\"$id\",\"name\":\"$name\",\"status\":\"$status\",\"folder_id\":null,\"file_id\":null," +
                "\"src\":\"magnet:?xt=urn:btih:$hash\",\"message\":\"\",\"progress\":$progress}"

    private fun stubRemoteTransfers(vararg transfers: String) {
        every { httpHelper.getPage(match { it.contains("transfer/list") }) } returns
                "{\"status\":\"success\",\"transfers\":[" + transfers.joinToString(",") + "]}"
    }

    private fun waitingTransfer(name: String) =
        Transfer(hosterName = name, transferStatus = TransferStatus.ADDED, uri = "magnet:?xt=urn:btih:" + "a".repeat(40), source = "Premiumize")

    @Test
    fun shouldMatchATransferToItsTorrentByNameIfTheHashDiffers() {
        val transfer = waitingTransfer("Alpha Bravo Charlie Delta Echo Foxtrot Golf Hotel")
        stubTransfers(listOf(transfer))
        stubRemoteTransfers(remoteTransfer("remote-1", "Alpha Bravo Charlie Delta Echo Foxtrot Golf Hotel", "b".repeat(40)))

        multifileHosterService.updateTransferStatus()

        assertThat(transfer.remoteId).isEqualTo("remote-1")
        assertThat(transfer.transferStatus).isEqualTo(TransferStatus.DOWNLOADING_TO_MULTIHOSTER)
    }

    @Test
    fun shouldPreferTheTransferWithTheSameNameOverOneWithAnotherWord() {
        val similar = waitingTransfer("Alpha Bravo Charlie Delta Echo Foxtrot Golf Hotel India")
        val same = waitingTransfer("Alpha Bravo Charlie Delta Echo Foxtrot Golf Hotel")
        stubTransfers(listOf(similar, same))
        stubRemoteTransfers(remoteTransfer("remote-1", "Alpha Bravo Charlie Delta Echo Foxtrot Golf Hotel", "b".repeat(40)))

        multifileHosterService.updateTransferStatus()

        assertThat(same.remoteId).isEqualTo("remote-1")
        assertThat(similar.remoteId).isNull()
    }

    @Test
    fun shouldMatchByNameWithTwoDifferentWordsIfNothingMatchesExactly() {
        val transfer = waitingTransfer("Alpha Bravo Charlie Delta Echo Foxtrot Golf Hotel India Juliet")
        stubTransfers(listOf(transfer))
        stubRemoteTransfers(remoteTransfer("remote-1", "Alpha Bravo Charlie Delta Echo Foxtrot Golf Hotel", "b".repeat(40)))

        multifileHosterService.updateTransferStatus()

        assertThat(transfer.remoteId).isEqualTo("remote-1")
    }

    @Test
    fun shouldNotMatchByNameWithMoreThanTwoDifferentWords() {
        val transfer = waitingTransfer("Alpha Bravo Charlie Delta Echo Foxtrot Golf Hotel India Juliet Kilo")
        stubTransfers(listOf(transfer))
        stubRemoteTransfers(remoteTransfer("remote-1", "Alpha Bravo Charlie Delta Echo Foxtrot Golf Hotel", "b".repeat(40)))

        multifileHosterService.updateTransferStatus()

        assertThat(transfer.remoteId).isNull()
    }

    @Test
    fun shouldNotLetANameMatchOverwriteATransferWhichWasMatchedByItsHash() {
        val hash1 = "1".repeat(40)
        val matchedByHash = Transfer(
            hosterName = "Alpha Bravo Charlie Delta Echo Foxtrot Golf Hotel", transferStatus = TransferStatus.ADDED, source = "Premiumize",
            uri = "magnet:?xt=urn:btih:$hash1"
        )
        stubTransfers(listOf(matchedByHash))
        // the second torrent has the same name, but another hash
        stubRemoteTransfers(
            remoteTransfer("remote-1", "Alpha Bravo Charlie Delta Echo Foxtrot Golf Hotel", hash1),
            remoteTransfer("remote-2", "Alpha Bravo Charlie Delta Echo Foxtrot Golf Hotel", "2".repeat(40)),
        )

        multifileHosterService.updateTransferStatus()

        assertThat(matchedByHash.remoteId).isEqualTo("remote-1")
    }

    private val readyTransferList = "{\"status\":\"success\",\"transfers\":[{\"id\":\"remote-123\",\"name\":\"Ivakisaka.2010.1080p.mkv\",\"status\":\"finished\"," +
            "\"folder_id\":\"folder-1\",\"file_id\":null,\"src\":\"magnet:?xt=urn:btih:10e93389d579ba4538c68b8d297268a81620fae2\",\"message\":\"\",\"progress\":1}]}"

    private fun failedTransfer(remoteId: String? = "remote-123") = Transfer(
        hosterName = "Ivakisaka.2010.1080p.mkv",
        transferStatus = TransferStatus.UPLOAD_TO_DRIVE_FAILED,
        remoteId = remoteId,
        uri = "magnet:?xt=urn:btih:10e93389d579ba4538c68b8d297268a81620fae2",
        source = "Premiumize",
        failedUploadsToDrive = 3
    )

    @Test
    fun shouldDeleteTransferAndItsRemoteTorrent() {
        val transfer = failedTransfer()
        stubTransfers(listOf(transfer))
        every { httpHelper.getPage(match { it.contains("transfer/list") }) } returns readyTransferList

        val message = multifileHosterService.deleteTransfer(transfer.id)

        assertThat(message).contains("deleted")
        verify { transferService.delete(transfer) }
        verify { httpHelper.getPage(match { it.contains("transfer/delete") && it.contains("remote-123") }) }
    }

    @Test
    fun shouldFindRemoteTorrentByInfoHashWithoutRemoteId() {
        val transfer = failedTransfer(remoteId = null)
        stubTransfers(listOf(transfer))
        every { httpHelper.getPage(match { it.contains("transfer/list") }) } returns readyTransferList

        multifileHosterService.deleteTransfer(transfer.id)

        verify { httpHelper.getPage(match { it.contains("transfer/delete") && it.contains("remote-123") }) }
    }

    @Test
    fun shouldNotDeleteOrRestartTransferUploadingToDrive() {
        val transfer = failedTransfer().apply { transferStatus = TransferStatus.UPLOADING_TO_DRIVE }
        stubTransfers(listOf(transfer))
        every { httpHelper.getPage(match { it.contains("transfer/list") }) } returns readyTransferList

        assertThat(multifileHosterService.deleteTransfer(transfer.id)).contains("uploading")
        assertThat(multifileHosterService.restartTransfer(transfer.id)).contains("uploading")

        verify(exactly = 0) { transferService.delete(any()) }
        verify(exactly = 0) { httpHelper.getPage(match { it.contains("transfer/delete") }) }
        assertThat(transfer.transferStatus).isEqualTo(TransferStatus.UPLOADING_TO_DRIVE)
    }

    @Test
    fun shouldReportUnknownTransfer() {
        stubTransfers(emptyList())

        assertThat(multifileHosterService.deleteTransfer("unknown")).isEqualTo("transfer not found")
        assertThat(multifileHosterService.restartTransfer("unknown")).isEqualTo("transfer not found")
    }

    @Test
    fun shouldRestartUploadToDriveIfFilesAreReadyAtHoster() {
        val transfer = failedTransfer()
        stubTransfers(listOf(transfer))
        every { httpHelper.getPage(match { it.contains("transfer/list") }) } returns readyTransferList

        multifileHosterService.restartTransfer(transfer.id)

        assertThat(transfer.transferStatus).isEqualTo(TransferStatus.READY_TO_BE_DOWNLOADED)
        assertThat(transfer.failedUploadsToDrive).isEqualTo(0)
        assertThat(transfer.remoteId).isEqualTo("remote-123")
        verify(exactly = 0) { httpHelper.getPage(match { it.contains("transfer/delete") }) }
        verify { transferService.save(transfer) }
    }

    @Test
    fun shouldAddTransferAgainIfHosterHasNoReadyFiles() {
        val transfer = failedTransfer().apply { transferStatus = TransferStatus.ERROR }
        stubTransfers(listOf(transfer))
        every { httpHelper.getPage(match { it.contains("transfer/list") }) } returns readyTransferList.replace("finished", "error")

        multifileHosterService.restartTransfer(transfer.id)

        assertThat(transfer.transferStatus).isEqualTo(TransferStatus.ADDED)
        assertThat(transfer.remoteId).isNull()
        assertThat(transfer.failedUploadsToDrive).isEqualTo(0)
        verify { httpHelper.getPage(match { it.contains("transfer/delete") && it.contains("remote-123") }) }
        verify { transferService.save(transfer) }
    }

    @Test
    fun shouldUpdateProgressAndEtaDuringSingleFileDownload() {
        val fileSize = 1000L * 1024 * 1024
        val speed = 50L * 1024 * 1024
        val transfer = Transfer(
            hosterName = "Ivakisaka.2010.1080p.mkv",
            transferStatus = TransferStatus.READY_TO_BE_DOWNLOADED,
            remoteId = "remote-123",
            source = "Premiumize",
        )
        stubTransfers(listOf(transfer))
        every { cloudService.buildDestinationPath(any(), any()) } returns Pair("I", "/destination/Movies/I/")
        every { httpHelper.getPage(match { it.contains("folder/list") }) } returns
            "{\"status\":\"success\",\"content\":[{\"id\":\"f1\",\"name\":\"Ivakisaka.mkv\",\"type\":\"file\",\"size\":$fileSize,\"link\":\"http://premiumize.me/dl/ivakisaka.mkv\"}]}"

        val snapshots = mutableListOf<Pair<Double, Duration>>()
        every { transferService.save(any()) } answers {
            val saved = firstArg<Transfer>()
            snapshots.add(saved.progressInPercentage to saved.eta)
        }
        multifileHosterService.progressUpdateIntervalNanos = 0L
        every { rcloneUploader.copyUrl(any(), any(), any(), any()) } answers {
            val onProgress = arg<(RcloneProgress) -> Unit>(3)
            onProgress(RcloneProgress(transferredBytes = 250L * 1024 * 1024, totalBytes = fileSize, speedBytesPerSecond = speed, eta = Duration.ofSeconds(15)))
            onProgress(RcloneProgress(transferredBytes = 750L * 1024 * 1024, totalBytes = fileSize, speedBytesPerSecond = speed, eta = Duration.ofSeconds(5)))
            true
        }

        multifileHosterService.checkForDownloadableTorrentsAndDownloadTheFirst()

        assertThat(snapshots).containsExactly(
            0.0 to Duration.ofSeconds(100),
            0.25 to Duration.ofSeconds(15),
            0.75 to Duration.ofSeconds(5),
            1.0 to Duration.ZERO,
        )
    }

    @Test
    fun shouldTrackByteWeightedProgressAndEtaAcrossMultipleFiles() {
        val subtitleSize = 1_000L
        val episodeSize = 500L * 1024 * 1024
        val speed = 50L * 1024 * 1024
        val transfer = Transfer(
            hosterName = "Bacozami.Bap.S01",
            transferStatus = TransferStatus.READY_TO_BE_DOWNLOADED,
            remoteId = "remote-123",
            source = "Premiumize",
        )
        stubTransfers(listOf(transfer))
        every { cloudService.buildDestinationPath(any(), any()) } returns Pair("B", "/destination/Series-Shows/B/Bacozami.Bap/")
        every { httpHelper.getPage(match { it.contains("folder/list") }) } returns "{\"status\":\"success\",\"content\":[" +
            "{\"id\":\"f0\",\"name\":\"Bacozami.Bap.S01E01.srt\",\"type\":\"file\",\"size\":$subtitleSize,\"link\":\"http://premiumize.me/dl/bb01.srt\"}," +
            "{\"id\":\"f1\",\"name\":\"Bacozami.Bap.S01E01.mkv\",\"type\":\"file\",\"size\":$episodeSize,\"link\":\"http://premiumize.me/dl/bb01.mkv\"}," +
            "{\"id\":\"f2\",\"name\":\"Bacozami.Bap.S01E02.mkv\",\"type\":\"file\",\"size\":$episodeSize,\"link\":\"http://premiumize.me/dl/bb02.mkv\"}" +
            "]}"

        val snapshots = mutableListOf<Pair<Double, Duration>>()
        every { transferService.save(any()) } answers {
            val saved = firstArg<Transfer>()
            snapshots.add(saved.progressInPercentage to saved.eta)
        }
        multifileHosterService.progressUpdateIntervalNanos = 0L
        every { rcloneUploader.copyUrl("http://premiumize.me/dl/bb01.mkv", any(), any(), any()) } answers {
            val onProgress = arg<(RcloneProgress) -> Unit>(3)
            onProgress(RcloneProgress(transferredBytes = 250L * 1024 * 1024, totalBytes = episodeSize, speedBytesPerSecond = speed, eta = Duration.ofSeconds(5)))
            true
        }

        multifileHosterService.checkForDownloadableTorrentsAndDownloadTheFirst()

        // start of srt, start of ep1 (srt did not skew ETA), mid-ep1 (ETA uses total remaining 750 MiB / 50 MiB/s = 15s), start of ep2, done
        assertThat(snapshots).hasSize(5)
        assertThat(snapshots[0]).isEqualTo(0.0 to Duration.ofSeconds(100))
        assertThat(snapshots[1].first).isBetween(0.0, 0.001)
        assertThat(snapshots[1].second).isEqualTo(Duration.ofSeconds(100))
        assertThat(snapshots[2].first).isBetween(0.24, 0.26)
        assertThat(snapshots[2].second).isEqualTo(Duration.ofSeconds(15))
        assertThat(snapshots[3].first).isBetween(0.49, 0.51)
        assertThat(snapshots[4]).isEqualTo(1.0 to Duration.ZERO)
    }

    @Test
    fun shouldClearLocalUploadStatusWhenDownloadFails() {
        val transfer = Transfer(
            hosterName = "Ivakisaka.2010.1080p.mkv",
            transferStatus = TransferStatus.READY_TO_BE_DOWNLOADED,
            remoteId = "remote-123",
            uri = "magnet:?xt=urn:btih:abcdef1234",
            source = "Premiumize",
        )
        stubTransfers(listOf(transfer))
        every { cloudService.buildDestinationPath(any(), any()) } returns Pair("I", "/destination/Movies/I/")
        every { httpHelper.getPage(match { it.contains("transfer/list") }) } returns
            "{\"status\":\"success\",\"transfers\":[{\"id\":\"remote-123\",\"name\":\"Ivakisaka\",\"folder_id\":\"\",\"file_id\":\"f1\",\"status\":\"finished\",\"src\":\"magnet:?xt=urn:btih:abcdef1234\",\"message\":\"\",\"progress\":1.0}]}"
        every { httpHelper.getPage(match { it.contains("folder/list") }) } returns
            "{\"status\":\"success\",\"content\":[{\"id\":\"f1\",\"name\":\"Ivakisaka.mkv\",\"type\":\"file\",\"size\":1000,\"link\":\"http://premiumize.me/dl/ivakisaka.mkv\"}]}"
        every { rcloneUploader.copyUrl(any(), any(), any(), any()) } returns false

        multifileHosterService.checkForDownloadableTorrentsAndDownloadTheFirst()
        multifileHosterService.refreshTorrents()

        assertThat(transfer.eta).isEqualTo(Duration.ZERO)
        assertThat(multifileHosterService.activeTorrents.single().remoteStatusText).isEqualTo("finished")
    }
}
