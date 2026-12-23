package boat.web.admin

import boat.core.BoatSettings
import boat.library.CloudFileService
import boat.library.LibraryIndex
import boat.media.MediaItem
import boat.media.MediaType
import boat.queue.QueueService
import boat.transfer.Transfer
import boat.transfer.TransferService
import boat.transfer.TransferStatus
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.mockk.verifyOrder
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.mock.web.MockMultipartFile

internal class BackupControllerTest {

    private val cloudFileService: CloudFileService = mockk()
    private var libraryRoot: String? = "remote:Library"
    private val settings = BoatSettings { key -> libraryRoot.takeIf { key == BoatSettings.RCLONE_DIR } }
    private val queueService: QueueService = mockk(relaxed = true)
    private val transferService: TransferService = mockk(relaxed = true)
    private val libraryIndex = LibraryIndex(cloudFileService, settings)
    private val controller = BackupController(cloudFileService, libraryIndex, queueService, transferService, settings)

    private fun import(vararg lines: String): String {
        val response = MockHttpServletResponse()
        controller.importLibrary(MockMultipartFile("file", lines.joinToString("\n").toByteArray()), response)
        return response.contentAsString
    }

    private fun library(vararg files: String) {
        every { cloudFileService.listDirectory("remote:Library") } returns emptyList()
        every { cloudFileService.getFilesInPath(any()) } answers { files.map { "remote:Library/$it" }.filter { it.startsWith(firstArg<String>()) } }
    }

    private fun export(): String = MockHttpServletResponse().also(controller::exportLibrary).contentAsString

    private fun folder(name: String) = CloudFileService.RemoteEntry(name, true, -1, null)

    @Test
    fun shouldOfferTheDownloadAndShowAnError() {
        assertThat(controller.backupPage("no backup written")).contains("action=\"./exportLibrary\"", "no backup written")
    }

    @Test
    fun shouldReadTheWholeLibraryAndDownloadItsTitles() {
        every { cloudFileService.listDirectory("remote:Library") } returns listOf(folder("Movies"), folder("Series-Shows"), folder("transfer"))
        every { cloudFileService.listDirectory("remote:Library/Movies") } returns
            listOf(folder("É"), CloudFileService.RemoteEntry("Opave (2010) {tmdb-2}.mkv", false, 1, null))
        every { cloudFileService.listDirectory("remote:Library/Series-Shows") } returns listOf(folder("D"))
        every { cloudFileService.listFilesRecursively("remote:Library/Movies/É") } returns listOf("École (2009) {tmdb-1}.mkv")
        every { cloudFileService.listFilesRecursively("remote:Library/Series-Shows/D") } returns listOf("Dobi {tvdb-1}/Season 1/a.mkv", "Dobi {tvdb-1}/Season 2/a.mkv")
        assertThat(controller.downloadBackup().headers.getFirst(HttpHeaders.LOCATION)).contains("read+the+library+first")

        assertThat(export()).contains("2 movie(s), 2 season(s) of 1 series", "./downloadBackup")

        val response = controller.downloadBackup()
        assertThat(response.statusCode).isEqualTo(HttpStatus.OK)
        assertThat(response.headers.getFirst(HttpHeaders.CONTENT_DISPOSITION)).matches("attachment; filename=\"boat-library-\\d{4}-\\d{2}-\\d{2}\\.txt\"")
        assertThat(response.headers.contentType.toString()).isEqualTo("text/plain;charset=UTF-8")
        assertThat(response.body as String)
            .endsWith("\nMovie | {tmdb-2} | Opave (2010)\nMovie | {tmdb-1} | École (2009)\nSeries | {tvdb-1} | S01-S02 | Dobi\n")
    }

    @Test
    fun shouldWriteNoBackupWhichIsIncompleteOrEmpty() {
        every { cloudFileService.listDirectory(any()) } returns null
        assertThat(export()).contains("the library can't be listed").doesNotContain("downloadBackup")
        every { cloudFileService.listDirectory("remote:Library") } returns listOf(folder("Movies"))
        assertThat(export()).contains("Movies can't be listed").doesNotContain("downloadBackup")
        every { cloudFileService.listDirectory("remote:Library/Movies") } returns listOf(folder("A"), folder("K"))
        every { cloudFileService.listFilesRecursively("remote:Library/Movies/A") } returns listOf("Arapef {tmdb-1}.mkv")
        every { cloudFileService.listFilesRecursively("remote:Library/Movies/K") } returns null
        assertThat(export()).contains("Movies/K can't be listed").doesNotContain("downloadBackup")
        every { cloudFileService.listFilesRecursively(any()) } returns listOf("Kevu.mkv")
        assertThat(export()).contains("no titles with an id").doesNotContain("downloadBackup")
        libraryRoot = " "
        assertThat(export()).contains("RCLONEDIR is not set")
    }

    @Test
    fun shouldShowWhatIsMissingAndQueueNothingYet() {
        library("Movies/A/Arapef (2009) {tmdb-1}.mkv", "Series-Shows/D/Dobi {tvdb-1}/Season 1/Dobi.S01E01.mkv")
        every { queueService.getQueue() } returns listOf(MediaItem("Dobi", type = MediaType.Series, id = "{tvdb-1}", season = 2, episode = 4))
        every { transferService.getAll() } returns listOf(
            Transfer(remoteMediaId = "{tmdb-2}", mediaType = MediaType.Movie, transferStatus = TransferStatus.ADDED),
            Transfer(remoteMediaId = "{tmdb-3}", mediaType = MediaType.Movie, transferStatus = TransferStatus.ERROR),
        )

        val page = import(
            "Movie | {tmdb-1} | Arapef (2009)", "Movie | {tmdb-2} | Opave", "Movie | {tmdb-3} | Kevu", "<b>",
            "Series | {tvdb-1} | S01 | Dobi", "Series | {tvdb-1} | S02 | Dobi", "Series | {tvdb-1} | S03 | Dobi", "Series | {tmdb-1} | S01 | Lecu",
        )

        assertThat(page).contains(
            "in the file: 3 movie(s), 4 season(s)", "in the library already: 1 movie(s), 1 season(s)",
            "queued or downloading already: 1 movie(s), 1 season(s)", "missing: 1 movie(s), 2 season(s)", "queue all 3", "1 line(s) are no titles", "&lt;b&gt;",
            "Movie | {tmdb-3} | Kevu", "Series | {tvdb-1} | S03 | Dobi", "Series | {tmdb-1} | S01 | Lecu",
        ).doesNotContain("Opave")
        verify(exactly = 0) { queueService.addAll(any()) }
    }

    @Test
    fun shouldNotTakeTheOldListingAfterALoss() {
        library("Movies/A/Arapef (2009) {tmdb-1}.mkv")
        assertThat(import("Movie | {tmdb-1} | Arapef (2009)")).contains("Nothing to queue.")

        library()
        assertThat(import("Movie | {tmdb-1} | Arapef (2009)")).contains("missing: 1 movie(s)")
        assertThat(libraryIndex.findExistingFiles(listOf("{tmdb-1}"))).describedAs("the queue sees it too").isEmpty()
    }

    @Test
    fun shouldCompareNothingWithALibraryItCannotRead() {
        library()
        every { cloudFileService.getFilesInPath("remote:Library/Movies/B/") } returns null
        assertThat(import("Movie | {tmdb-1} | Arapef")).contains("1 folder(s) of the library can't be listed").doesNotContain("queueBackup")
        every { cloudFileService.listDirectory("remote:Library") } returns null
        assertThat(import("Movie | {tmdb-1} | Arapef")).contains("the library can't be listed").doesNotContain("queueBackup")
        assertThat(import("a list of something")).contains("no titles")
    }

    @Test
    fun shouldQueueOnlyTheChosenType() {
        val titles = "Movie | {tmdb-1} | Arapef (2009)\nSeries | {tvdb-1} | S02 | Dobi"
        val movie = MediaItem("Arapef", year = 2009, type = MediaType.Movie, id = "{tmdb-1}")
        val season = MediaItem("Dobi", type = MediaType.Series, id = "{tvdb-1}", season = 2)

        controller.queueBackup(titles, "Movie")
        controller.queueBackup(titles, "Series")
        controller.queueBackup(titles, "")
        verifyOrder {
            queueService.addAll(listOf(movie))
            queueService.addAll(listOf(season))
            queueService.addAll(listOf(movie, season))
        }
        every { queueService.getQueue() } returns listOf(movie)
        assertThat(controller.queueBackup(titles, "").headers.getFirst(HttpHeaders.LOCATION)).contains("queued+0+movie%28s%29%2C+1+season")
    }
}
