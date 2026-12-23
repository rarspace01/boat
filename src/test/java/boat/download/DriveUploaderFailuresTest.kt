package boat.download

import boat.core.BoatSettings
import boat.core.TorrentFile
import boat.hoster.HosterGateway
import boat.hoster.HosterTransfer
import boat.library.CloudService
import boat.library.LibraryIndex
import boat.library.RcloneProgress
import boat.library.RcloneUploader
import boat.media.MediaItem
import boat.media.MediaProxyService
import boat.media.MediaType
import boat.transfer.Transfer
import boat.transfer.TransferLifecycle
import boat.transfer.TransferService
import boat.transfer.TransferStatus
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

/**
 * Uploads which fail or can't start: hosters without files or with errors, rclone failures, retries and giving up,
 * and files which are already in the drive.
 */
internal class DriveUploaderFailuresTest {

    private val hosters: HosterGateway = mockk(relaxed = true)
    private val transferService: TransferService = mockk(relaxed = true)
    private val cloudService: CloudService = mockk(relaxed = true)
    private val libraryIndex: LibraryIndex = mockk(relaxed = true)
    private val mediaProxyService: MediaProxyService = mockk(relaxed = true)
    private val rcloneUploader: RcloneUploader = mockk(relaxed = true)
    private val uploader = DriveUploader(
        hosters, transferService, cloudService, libraryIndex, mediaProxyService, rcloneUploader, BoatSettings.of(BoatSettings.RCLONE_DIR to "remote:")
    )

    private val transfer = Transfer(
        hosterName = "Kolu.Pabi.S01E02.1080p", source = "Premiumize", remoteId = "r1",
        transferStatus = TransferStatus.READY_TO_BE_DOWNLOADED,
    )
    private val hosterTransfer = HosterTransfer("Premiumize", name = "Kolu.Pabi.S01E02.1080p", remoteId = "r1", remoteStatusText = "finished")

    private fun episode(name: String? = "Kolu.Pabi.S01E02.1080p.mkv", size: Long = 1_000) =
        TorrentFile(id = "1", name = name, filesize = size, url = "https://dl.example/Kolu.Pabi.S01E02.1080p.mkv")

    @BeforeEach
    fun setUp() {
        every { transferService.getAll() } returns listOf(transfer)
        every { transferService.getById(transfer.id) } returns transfer
        every { hosters.hosterTransfers } returns listOf(hosterTransfer)
        every { hosters.getRemainingTrafficInMBByHoster() } returns mapOf("Premiumize" to 1_000_000.0)
        every { cloudService.freeSpaceInBytes } returns null
        every { cloudService.isTargetFolderReady } returns true
        every { cloudService.buildDestinationPath(any(), any()) } returns Pair("K", "remote:/Series-Shows/K/")
        every { rcloneUploader.isInstalled() } returns true
        every { rcloneUploader.copyUrl(any(), any(), any(), any()) } returns true
    }

    @Test
    fun shouldRetryATransferWithoutFilesAtTheHoster() {
        every { hosters.getFiles(any()) } returns emptyList()

        assertThat(uploader.checkForDownloadableTorrentsAndDownloadTheFirst()).isNull()

        assertThat(transfer.failedUploadsToDrive).isEqualTo(1)
        assertThat(transfer.transferStatus).isEqualTo(TransferStatus.READY_TO_BE_DOWNLOADED)
        assertThat(transfer.feedbackMessage).contains("no files found at the multifilehoster")
        verify(exactly = 0) { hosters.delete(any()) }
    }

    @Test
    fun shouldKeepTheFilesAtTheHosterIfAnUploadFails() {
        every { hosters.getFiles(any()) } returns listOf(episode())
        every { rcloneUploader.copyUrl(any(), any(), any(), any()) } returns false

        assertThat(uploader.checkForDownloadableTorrentsAndDownloadTheFirst()).isNull()

        assertThat(transfer.feedbackMessage).contains("upload to drive failed")
        verify(exactly = 0) { hosters.delete(any()) }
        verify(exactly = 0) { transferService.delete(any()) }
        verify { cloudService.forgetFreeSpace() }
        verify { hosters.forgetRemainingTraffic() }
    }

    @Test
    fun shouldGiveUpAfterTooManyFailedUploads() {
        every { hosters.getFiles(any()) } throws IllegalStateException("hoster is down")
        transfer.failedUploadsToDrive = 10

        uploader.checkForDownloadableTorrentsAndDownloadTheFirst()

        assertThat(transfer.transferStatus).isEqualTo(TransferStatus.UPLOAD_TO_DRIVE_FAILED)
        assertThat(transfer.feedbackMessage).contains("files kept on the multifilehoster")
    }

    @Test
    fun shouldDeleteATransferWhoseFilesWereAlreadyInTheDrive() {
        every { hosters.getFiles(any()) } returns listOf(episode())
        every { rcloneUploader.copyUrl(any(), any(), any(), any()) } answers {
            arg<(RcloneProgress) -> Unit>(3)(RcloneProgress.SKIPPED)
            true
        }

        assertThat(uploader.checkForDownloadableTorrentsAndDownloadTheFirst()).isEqualTo(transfer.id)

        verify { hosters.delete(hosterTransfer) }
        verify { transferService.delete(transfer) }
    }

    @Test
    fun shouldNameAFileWithoutNameByItsUrl() {
        every { hosters.getFiles(any()) } returns listOf(episode(name = null))

        uploader.checkForDownloadableTorrentsAndDownloadTheFirst()

        verify { rcloneUploader.copyUrl(any(), match { it.startsWith("remote:/Series-Shows/K/") && it.endsWith(".mkv") }, any(), any()) }
    }

    @Test
    fun shouldPutTheFilesOfAnUnknownReleaseIntoAFolderOfItsName() {
        every { cloudService.buildDestinationPath(any(), any()) } returns Pair("K", "remote:/Movies/K/")
        every { hosters.getFiles(any()) } returns listOf(episode(size = 500), episode(name = "Extra/Kolu.Pabi.Making.Of.mkv", size = 500))

        uploader.checkForDownloadableTorrentsAndDownloadTheFirst()

        verify { rcloneUploader.copyUrl(any(), "remote:/Movies/K/Kolu.Pabi.S01E02.1080p/Kolu.Pabi.S01E02.1080p.mkv", any(), any()) }
        verify { rcloneUploader.copyUrl(any(), "remote:/Movies/K/Kolu.Pabi.S01E02.1080p/Extra/Kolu.Pabi.Making.Of.mkv", any(), any()) }
    }

    @Test
    fun shouldNotUploadASecondFileForTheSameTargetInTheSeriesFolder() {
        // the file without a name is named by the same url, there is no other free target for it
        every { hosters.getFiles(any()) } returns listOf(episode(size = 500), episode(name = null, size = 400))

        uploader.checkForDownloadableTorrentsAndDownloadTheFirst()

        verify(exactly = 1) { rcloneUploader.copyUrl(any(), "remote:/Series-Shows/K/Kolu.Pabi.S01E02.1080p.mkv", 500, any()) }
        verify(exactly = 1) { rcloneUploader.copyUrl(any(), any(), any(), any()) }
    }

    @Test
    fun shouldSearchTheIdOfTheMediaIfItCannotBeResolved() {
        val show = MediaItem("Kolu Pabi", year = 2001, type = MediaType.Series, id = "{tvdb-5}")
        transfer.remoteMediaId = "{tvdb-5}"
        transfer.mediaType = MediaType.Series
        transfer.season = 3
        every { mediaProxyService.findByRemoteMediaId(any(), any(), any()) } returns null
        every { mediaProxyService.search("{tvdb-5}", MediaType.Series) } returns listOf(show)
        every { hosters.getFiles(any()) } returns listOf(episode(size = 500), episode(name = "Kolu.Pabi.S01E03.1080p.mkv", size = 500))

        uploader.checkForDownloadableTorrentsAndDownloadTheFirst()

        // the release counts from season 1, its episodes belong to the queued season
        verify { rcloneUploader.copyUrl(any(), "remote:/Series-Shows/K/Kolu Pabi {tvdb-5}/Season 3/Kolu Pabi.S03E02.1080p.mkv", any(), any()) }
        verify { rcloneUploader.copyUrl(any(), "remote:/Series-Shows/K/Kolu Pabi {tvdb-5}/Season 3/Kolu Pabi.S03E03.1080p.mkv", any(), any()) }
    }

    /** The names the [files] (path to size) of a transfer of the [item] are uploaded with, by the name of the file. */
    private fun uploadedNames(item: MediaItem, files: Map<String, Long>): List<String> {
        transfer.remoteMediaId = item.id
        transfer.mediaType = item.type
        every { mediaProxyService.findByRemoteMediaId(any(), any(), any()) } returns item
        every { hosters.getFiles(any()) } returns files.map { (name, size) -> TorrentFile(id = name, name = name, filesize = size, url = "https://dl.example/$name") }
        val uploaded = mutableListOf<String>()
        every { rcloneUploader.copyUrl(any(), capture(uploaded), any(), any()) } returns true

        assertThat(uploader.checkForDownloadableTorrentsAndDownloadTheFirst()).isEqualTo(transfer.id)
        return uploaded
    }

    @Test
    fun shouldPutTheSubtitlesOfATransferNextToTheirEpisodes() {
        val folder = "remote:/Series-Shows/K/Kolu Pabi {tvdb-5}/Season 1"
        val names = uploadedNames(MediaItem("Kolu Pabi", year = 2001, type = MediaType.Series, id = "{tvdb-5}"), mapOf(
            "Kolu.Pabi.S01E01.1080p.x265.mkv" to 5000L, "Kolu.Pabi.S01E02.1080p.x265.mkv" to 5000L,
            "Subs/Kolu.Pabi.S01E01.en.srt" to 1L, "Subs/Kolu.Pabi.S01E02/2_German.srt" to 1L, "Subs/Danish/Kolu.Pabi.S01E02.idx" to 1L,
        ))

        assertThat(names).containsExactlyInAnyOrder(
            "$folder/Kolu Pabi.S01E01.1080p.x265.mkv", "$folder/Kolu Pabi.S01E02.1080p.x265.mkv", "$folder/Kolu Pabi.S01E01.1080p.x265.en.srt",
            "$folder/Kolu Pabi.S01E02.1080p.x265.de.srt", "$folder/Kolu Pabi.S01E02.1080p.x265.da.idx",
        )
    }

    @Test
    fun shouldDownloadTheSubtitlesOfASingleMovieAsWell() {
        val movie = "remote:/Movies/T/Tabopi Dedu (2004) {tmdb-7}.1080p"
        val names = uploadedNames(MediaItem("Tabopi Dedu", year = 2004, type = MediaType.Movie, id = "{tmdb-7}"), mapOf(
            "Tabopi.Dedu.2004.1080p.mkv" to 100_000L, "Subs/2_English.srt" to 1L, "Subs/3.srt" to 1L, "Sample/Tabopi.sample.mkv" to 100L,
            "Sample/Tabopi.sample.en.srt" to 1L, "info.txt" to 1L,
        ))

        assertThat(names).containsExactlyInAnyOrder("$movie.mkv", "$movie.en.srt", "$movie.srt")
    }

    @Test
    fun shouldNotUploadWithoutRcloneAndNotLookForItAgainRightAway() {
        every { rcloneUploader.isInstalled() } returns false

        uploader.checkForDownloadableTorrentsAndDownloadTheFirst().let { }
        uploader.checkForDownloadableTorrentsAndDownload()
        uploader.checkForDownloadableTorrentsAndDownload()

        verify(exactly = 1) { rcloneUploader.isInstalled() }
        verify(exactly = 0) { rcloneUploader.copyUrl(any(), any(), any(), any()) }
    }

    @Test
    fun shouldNotUploadIfTheTargetFolderIsNotReady() {
        every { cloudService.isTargetFolderReady } returns false

        uploader.checkForDownloadableTorrentsAndDownload()

        verify(exactly = 0) { hosters.getFiles(any()) }
    }

    @Test
    fun shouldTellOfAReadyTransferWhichCannotBeUploaded() {
        transfer.sizeInBytes = 10L * 1024 * 1024 * 1024
        every { hosters.getRemainingTrafficInMBByHoster() } returns mapOf("Premiumize" to 1.0)

        assertThat(uploader.checkForDownloadableTorrentsAndDownloadTheFirst()).isNull()

        verify(exactly = 0) { hosters.getFiles(any()) }
        assertThat(transfer.transferStatus).isEqualTo(TransferStatus.WAITING_FOR_TRAFFIC)

        // nothing is saved while it waits
        uploader.checkForDownloadableTorrentsAndDownloadTheFirst()
        verify(exactly = 1) { transferService.save(any()) }

        every { hosters.getRemainingTrafficInMBByHoster() } returns mapOf("Premiumize" to 1_000_000.0)
        every { hosters.getFiles(any()) } returns listOf(episode())
        assertThat(uploader.checkForDownloadableTorrentsAndDownloadTheFirst()).isEqualTo(transfer.id)
    }

    @Test
    fun shouldNotCountAnUploadRefusedForTheTrafficAsFailed() {
        // the hoster only finds out when it is asked for the links, like TorBox at its daily limit
        transfer.failedUploadsToDrive = TransferLifecycle.MAX_UPLOAD_TO_DRIVE_RETRIES
        every { hosters.getFiles(any()) } answers {
            every { hosters.getRemainingTrafficInMBByHoster() } returns mapOf("Premiumize" to 0.0)
            emptyList()
        }

        assertThat(uploader.checkForDownloadableTorrentsAndDownloadTheFirst()).isNull()

        assertThat(transfer.transferStatus).isEqualTo(TransferStatus.WAITING_FOR_TRAFFIC)
        assertThat(transfer.failedUploadsToDrive).isEqualTo(TransferLifecycle.MAX_UPLOAD_TO_DRIVE_RETRIES)
        // its size is unknown, it isn't tried either as long as there is no traffic at all
        uploader.checkForDownloadableTorrentsAndDownloadTheFirst()
        verify(exactly = 1) { hosters.getFiles(any()) }
    }

    @Test
    fun shouldGoOnIfTheInterruptedUploadsCannotBeRead() {
        every { transferService.getAll() } throws IllegalStateException("no database")

        uploader.resumeInterruptedUploads()
    }

    @Test
    fun shouldForgetTheUploadStatusOfATransferWhichIsNotReadyAnymore() {
        every { hosters.getFiles(any()) } returns listOf(episode())
        every { rcloneUploader.copyUrl(any(), any(), any(), any()) } returns false
        uploader.checkForDownloadableTorrentsAndDownloadTheFirst()

        every { hosters.hosterTransfers } returns listOf(hosterTransfer.copy(remoteStatusText = "running"))
        uploader.refreshTransfersWithUploadStatus()
        assertThat(uploader.transfersWithUploadStatus.single().remoteStatusText).isEqualTo("running")

        every { hosters.hosterTransfers } returns emptyList()
        uploader.refreshTransfersWithUploadStatus()
        assertThat(uploader.transfersWithUploadStatus).isEmpty()
    }
}
