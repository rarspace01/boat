package boat.download

import boat.core.BoatSettings
import boat.core.TorrentFile
import boat.hoster.HosterGateway
import boat.hoster.HosterTransfer
import boat.library.CloudService
import boat.library.LibraryIndex
import boat.library.RcloneUploader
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
    private val uploader = DriveUploader(
        hosters, transferService, cloudService, mockk<LibraryIndex>(relaxed = true), mockk<MediaProxyService>(relaxed = true), rcloneUploader,
        BoatSettings.of(BoatSettings.RCLONE_DIR to "remote:"), fakeReleases,
    )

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
}
