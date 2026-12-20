package boat.download

import boat.core.BoatSettings
import boat.core.TorrentFile
import boat.hoster.HosterGateway
import boat.hoster.HosterTransfer
import boat.library.CloudService
import boat.library.LibraryIndex
import boat.library.RcloneUploader
import boat.expectedErrors
import boat.media.MediaItem
import boat.media.MediaProxyService
import boat.media.MediaType
import boat.search.FakeReleases
import boat.transfer.Transfer
import boat.transfer.TransferService
import boat.transfer.TransferStatus
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

/** A torrent named like a release whose files hold no video (e.g. an exe) is a fake: nothing of it is uploaded. */
internal class DriveUploaderFakeReleaseTest {

    private val hosters: HosterGateway = mockk(relaxed = true)
    private val transferService: TransferService = mockk(relaxed = true)
    private val cloudService: CloudService = mockk(relaxed = true)
    private val rcloneUploader: RcloneUploader = mockk(relaxed = true)

    private class RecordingFakeReleases : FakeReleases {
        val marked = mutableMapOf<String, String>()
        override fun fakesOf(infoHashes: Collection<String>): Set<String> = marked.keys.intersect(infoHashes.toSet())
        override fun markFake(infoHash: String, name: String, reason: String) {
            marked[infoHash] = reason
        }
    }

    private val fakeReleases = RecordingFakeReleases()
    private val mediaProxyService: MediaProxyService = mockk(relaxed = true)
    private val uploader = DriveUploader(
        hosters, transferService, cloudService, mockk<LibraryIndex>(relaxed = true), mediaProxyService, rcloneUploader,
        BoatSettings.of(BoatSettings.RCLONE_DIR to "remote:"), fakeReleases,
    )
    private val queuedAgain = mutableListOf<MediaItem>()
    private val series = MediaItem("Kolu Pabi", year = 2020, type = MediaType.Series, id = "{tvdb-1}")
    private val movie = MediaItem("Daca", year = 2021, type = MediaType.Movie, id = "{tmdb-2}")

    private val hash = "0123456789abcdef0123456789abcdef01234567"
    private val transfer = Transfer(
        hosterName = "Kolu.Pabi.S01E02.1080p", source = "Premiumize", remoteId = "r1", uri = "magnet:?xt=urn:btih:$hash&dn=Kolu.Pabi.S01E02.1080p",
        mediaType = MediaType.Series, transferStatus = TransferStatus.READY_TO_BE_DOWNLOADED,
    )
    private val hosterTransfer = HosterTransfer("Premiumize", name = "Kolu.Pabi.S01E02.1080p", remoteId = "r1", remoteStatusText = "finished")

    private fun file(name: String, size: Long = 1_000) = TorrentFile(id = name, name = name, filesize = size, url = "https://dl.example/$name")

    @BeforeEach
    fun setUp() {
        every { transferService.getAll() } returns listOf(transfer)
        every { transferService.getById(transfer.id) } returns transfer
        every { hosters.hosterTransfers } returns listOf(hosterTransfer)
        every { cloudService.freeSpaceInBytes } returns null
        every { cloudService.isTargetFolderReady } returns true
        every { cloudService.buildDestinationPath(any(), any()) } returns Pair("K", "remote:/Series-Shows/K/")
        every { rcloneUploader.isInstalled() } returns true
        every { rcloneUploader.copyUrl(any(), any(), any(), any()) } returns true
        uploader.onWantedAgain = { queuedAgain.addAll(it) }
    }

    @Test
    fun shouldNotUploadAnEpisodeWhichIsAnExe() {
        every { hosters.getFiles(any()) } returns listOf(file("Kolu.Pabi.S01E02.1080p.exe", 5_000), file("readme.txt", 10))

        assertThat(uploader.checkForDownloadableTorrentsAndDownloadTheFirst()).isNull()

        verify(exactly = 0) { rcloneUploader.copyUrl(any(), any(), any(), any()) }
        assertThat(transfer.transferStatus).isEqualTo(TransferStatus.ERROR)
        assertThat(transfer.feedbackMessage).contains("no video").contains("Kolu.Pabi.S01E02.1080p.exe")
        assertThat(transfer.failedUploadsToDrive).isZero()
    }

    @Test
    fun shouldDeleteTheFakeAtTheHosterAndKeepItsHash() {
        every { hosters.getFiles(any()) } returns listOf(file("setup.exe"))

        uploader.checkForDownloadableTorrentsAndDownloadTheFirst()

        verify { hosters.delete(hosterTransfer) }
        verify(exactly = 0) { transferService.delete(any()) }
        assertThat(fakeReleases.marked.keys).containsExactly(hash)
        assertThat(fakeReleases.marked[hash]).contains("setup.exe")
    }

    @Test
    fun shouldUploadAnEpisodeNextToAnExe() {
        every { hosters.getFiles(any()) } returns listOf(file("Kolu.Pabi.S01E02.1080p.mkv", 5_000), file("codec.exe", 10))

        assertThat(uploader.checkForDownloadableTorrentsAndDownloadTheFirst()).isEqualTo(transfer.id)

        verify { rcloneUploader.copyUrl(any(), any(), any(), any()) }
        assertThat(fakeReleases.marked).isEmpty()
    }

    @Test
    fun shouldUploadAnythingOfATransferWithoutAMediaType() {
        transfer.mediaType = null
        every { hosters.getFiles(any()) } returns listOf(file("tool.exe"))

        assertThat(uploader.checkForDownloadableTorrentsAndDownloadTheFirst()).isEqualTo(transfer.id)

        verify { rcloneUploader.copyUrl(any(), any(), any(), any()) }
        assertThat(fakeReleases.marked).isEmpty()
    }

    @Test
    fun shouldQueueTheEpisodeOfAFakeAgain() {
        transfer.remoteMediaId = "{tvdb-1}"
        every { mediaProxyService.findByRemoteMediaId("{tvdb-1}", any(), any()) } returns series
        every { hosters.getFiles(any()) } returns listOf(file("Kolu.Pabi.S01E02.1080p.exe"))

        uploader.checkForDownloadableTorrentsAndDownloadTheFirst()

        assertThat(queuedAgain).containsExactly(series.copy(season = 1, episode = 2))
    }

    @Test
    fun shouldNotQueueAnythingAgainForAnUnknownTitle() {
        every { hosters.getFiles(any()) } returns listOf(file("setup.exe"))

        uploader.checkForDownloadableTorrentsAndDownloadTheFirst()

        assertThat(queuedAgain).isEmpty()
        assertThat(transfer.transferStatus).isEqualTo(TransferStatus.ERROR)
    }

    @Test
    fun shouldKeepTheTransferRejectedIfTheQueueFails() {
        transfer.remoteMediaId = "{tvdb-1}"
        every { mediaProxyService.findByRemoteMediaId("{tvdb-1}", any(), any()) } returns series
        every { hosters.getFiles(any()) } returns listOf(file("setup.exe"))
        uploader.onWantedAgain = { throw IllegalStateException("database down") }

        expectedErrors(DriveUploader::class.java) { uploader.checkForDownloadableTorrentsAndDownloadTheFirst() }

        assertThat(transfer.transferStatus).isEqualTo(TransferStatus.ERROR)
        assertThat(fakeReleases.marked.keys).containsExactly(hash)
    }

    @Test
    fun shouldTellWhatAFakeWasMeantFor() {
        fun wanted(name: String, mediaItem: MediaItem?, season: Int? = null) =
            uploader.wantedAgain(Transfer(hosterName = name, season = season), mediaItem)

        assertThat(wanted("Daca.2021.1080p", movie)).containsExactly(movie)
        assertThat(wanted("Kolu.Pabi.S01E02.1080p", series)).containsExactly(series.copy(season = 1, episode = 2))
        assertThat(wanted("Kolu.Pabi.S01E02-E03.1080p", series)).containsExactly(series.copy(season = 1, episode = 2), series.copy(season = 1, episode = 3))
        // the queue added a pack for the season
        assertThat(wanted("Kolu.Pabi.Complete.1080p", series, season = 3)).containsExactly(series.copy(season = 3))
        assertThat(wanted("Kolu.Pabi.S04.1080p", series)).containsExactly(series.copy(season = 4))
        // not the whole series, nor a title which is unknown
        assertThat(wanted("Kolu.Pabi.S01-S04.1080p", series)).isEmpty()
        assertThat(wanted("Kolu.Pabi.S01E02", null)).isEmpty()
        // the season and episode of the matched title are not taken over
        assertThat(wanted("Daca.2021", movie.copy(season = 1, episode = 1))).containsExactly(movie)
    }
}
