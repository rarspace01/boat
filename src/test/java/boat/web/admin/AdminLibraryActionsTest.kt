package boat.web.admin

import boat.core.BoatSettings
import boat.library.CloudFileService
import boat.library.LibraryIndex
import boat.media.MediaItem
import boat.media.MediaProxyService
import boat.media.MediaType
import boat.queue.QueueService
import boat.rename.ContentRenamer
import boat.rename.RenameRunService
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.springframework.http.HttpHeaders
import org.springframework.http.ResponseEntity
import org.springframework.mock.web.MockHttpServletResponse
import java.io.File
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.time.Instant

/**
 * The actions of the library pages which fail or find nothing: listings which fail, deletes and moves the remote
 * refuses, titles which can't be queued, and the states of the rename run.
 */
internal class AdminLibraryActionsTest {

    private val cloudFileService: CloudFileService = mockk(relaxed = true)
    private val libraryIndex = LibraryIndex(cloudFileService, BoatSettings { null })
    private val mediaProxyService: MediaProxyService = mockk()
    private val queueService: QueueService = mockk(relaxed = true)
    private val contentRenamer: ContentRenamer = mockk()
    private val renameRun: RenameRunService = mockk(relaxed = true)
    private var libraryRoot: String = "remote:Library"
    private val settings = BoatSettings { key -> libraryRoot.takeIf { key == BoatSettings.RCLONE_DIR } }
    private val fileBrowser = FileBrowserController(cloudFileService, libraryIndex, contentRenamer, settings)
    private val libraryCleanup = LibraryCleanupController(cloudFileService, libraryIndex, mediaProxyService, queueService, settings)
    private val renameRunController = RenameRunController(libraryIndex, renameRun, settings).also { it.renameProgressPollMillis = 1 }

    private fun location(response: ResponseEntity<Void>): String =
        URLDecoder.decode(response.headers.getFirst(HttpHeaders.LOCATION)!!, StandardCharsets.UTF_8)

    private fun file(name: String) = CloudFileService.RemoteEntry(name, false, 1, null)

    private fun folder(name: String) = CloudFileService.RemoteEntry(name, true, -1, null)

    @Test
    fun shouldTellThatAFolderIsEmpty() {
        every { cloudFileService.listDirectory("remote:Library/Movies/A") } returns emptyList()

        assertThat(fileBrowser.files("Movies/A", null)).contains("empty folder")
    }

    @Test
    fun shouldTellThatTheFolderOfAFileToReidentifyCannotBeListed() {
        every { cloudFileService.listDirectory("remote:Library/Movies/A") } returns null

        assertThat(fileBrowser.reidentify("Movies/A/a.mkv")).contains("the folder can't be listed")
    }

    @Test
    fun shouldShowWhatWasFoundEvenWithoutYearTypeOrId() {
        every { cloudFileService.listDirectory("remote:Library/Movies/A") } returns listOf(file("a.mkv"), folder("Extras"))
        every { contentRenamer.suggestRename("Movies/A/a.mkv", listOf("a.mkv"), any()) } returns ContentRenamer.RenameSuggestion(null, MediaItem("Arapef"))

        val html = fileBrowser.reidentify("Movies/A/a.mkv")

        assertThat(html).contains("found: Arapef<br>", "no suggestion").doesNotContain("check")
    }

    @Test
    fun shouldOfferASureRename() {
        every { cloudFileService.listDirectory("remote:Library/Movies/A") } returns listOf(file("a.mkv"))
        every { contentRenamer.suggestRename(any(), any(), any()) } returns ContentRenamer.RenameSuggestion("Movies/A/Arapef (2009).mkv")

        assertThat(fileBrowser.reidentify("Movies/A/a.mkv")).contains("suggested: ", "renameFile").doesNotContain("unsure")
    }

    @Test
    fun shouldNotRenameAFileToItsOwnNameOrIfTheMoveFails() {
        assertThat(location(fileBrowser.renameFile("Movies/A/a.mkv", "/Movies/A/a.mkv/", null))).contains("it already has this name")

        every { cloudFileService.exists(any()) } returns false
        every { cloudFileService.moveFile(any(), any()) } returns "permission denied"
        assertThat(location(fileBrowser.renameFile("Movies/A/a.mkv", "Movies/A/b.mkv", null))).contains("could not rename", "permission denied")
    }

    @Test
    fun shouldTellWhichLetterFoldersOfTheSeriesCouldNotBeCheckedForIds() {
        every { cloudFileService.listDirectory("remote:Library/Movies") } returns listOf(file("Loose Movie.mkv"))
        every { cloudFileService.listDirectory("remote:Library/Series-Shows") } returns listOf(folder("A"))
        every { cloudFileService.listDirectory("remote:Library/Series-Shows/A") } returns null
        val response = MockHttpServletResponse()

        fileBrowser.missingIds(response)

        assertThat(response.contentAsString).contains("Loose Movie.mkv", "A can't be listed", "1 letter folder(s) not checked", "Done.")
    }

    @Test
    fun shouldTellThatTheLibraryCannotBeListedForEmptyFolders() {
        every { cloudFileService.listDirectoriesRecursively("remote:Library") } returns null
        assertThat(libraryCleanup.emptyFoldersPage()).contains("the library can't be listed")
        assertThat(location(libraryCleanup.deleteEmptyFolders(null))).contains("nothing deleted")

        every { cloudFileService.listDirectoriesRecursively("remote:Library") } returns listOf("Movies/A/Arapef")
        every { cloudFileService.listFilesRecursively("remote:Library") } returns null
        assertThat(libraryCleanup.emptyFoldersPage()).contains("the library can't be listed")
    }

    @Test
    fun shouldListTheEmptyFoldersOrTellThereAreNone() {
        every { cloudFileService.listDirectoriesRecursively("remote:Library") } returns listOf("Movies", "Movies/A", "Movies/A/Arapef", "Movies/A/Opave", "Movies/A/Full")
        every { cloudFileService.listFilesRecursively("remote:Library") } returns listOf("Movies/A/Full/f.mkv")
        assertThat(libraryCleanup.emptyFoldersPage()).contains("delete 2 empty folder(s)", "Movies/A/Arapef", "<br>Movies/A/Opave").doesNotContain("Movies/A/Full ")

        every { cloudFileService.listFilesRecursively("remote:Library") } returns listOf("Movies/A/Arapef/a.mkv", "Movies/A/Opave/o.mkv", "Movies/A/Full/f.mkv")
        assertThat(libraryCleanup.emptyFoldersPage()).contains("No empty folders found.")
    }

    @Test
    fun shouldTellWhichEmptyFoldersCouldNotBeDeleted() {
        every { cloudFileService.listDirectoriesRecursively("remote:Library") } returns listOf("Movies/A/Arapef", "Movies/A/Opave")
        every { cloudFileService.listFilesRecursively("remote:Library") } returns emptyList()
        every { cloudFileService.deleteEmptyDirectory("remote:Library/Movies/A/Arapef") } returns "not empty"
        every { cloudFileService.deleteEmptyDirectory("remote:Library/Movies/A/Opave") } returns null

        assertThat(location(libraryCleanup.deleteEmptyFolders(null))).contains("deleted 1 empty folder(s), 1 failed, first: [Movies/A/Arapef]")
    }

    @Test
    fun shouldListTheCertainAndTheUnclearOrphanSubtitles() {
        every { cloudFileService.listFilesRecursively("remote:Library/Movies") } returns listOf(
            "A/Arapef (2009) {tmdb-1}.en.srt", "O/Opave (2010) {tmdb-2}/Subs/3_English.srt", "O/Opave (2010) {tmdb-2}/Opave (2010) {tmdb-2}.mkv"
        )
        every { cloudFileService.listFilesRecursively("remote:Library/Series-Shows") } returns null

        val html = libraryCleanup.orphanSubtitlesPage()

        assertThat(html).contains("Series-Shows can't be listed, not checked", "Their movie or episode is gone [1]", "Dead weight, no video of the same name [1]")
    }

    @Test
    fun shouldTellThatThereAreNoOrphanSubtitles() {
        every { cloudFileService.listFilesRecursively(any()) } returns listOf("A/Arapef (2009) {tmdb-1}.mkv")

        assertThat(libraryCleanup.orphanSubtitlesPage()).contains("No subtitles without a video found.")
    }

    @Test
    fun shouldTellWhichOrphanSubtitlesCouldNotBeDeleted() {
        every { cloudFileService.listFilesRecursively("remote:Library/Movies") } returns listOf("A/Arapef (2009) {tmdb-1}.en.srt", "A/Opave (2010) {tmdb-2}.en.srt")
        every { cloudFileService.listFilesRecursively("remote:Library/Series-Shows") } returns emptyList()
        every { cloudFileService.deleteFile("remote:Library/Movies/A/Arapef (2009) {tmdb-1}.en.srt") } returns "locked"
        every { cloudFileService.deleteFile("remote:Library/Movies/A/Opave (2010) {tmdb-2}.en.srt") } returns null

        assertThat(location(libraryCleanup.deleteOrphanSubtitles(null))).contains("deleted 1 subtitle(s) without a video, 1 failed")
    }

    private fun givenUnwantedFiles() {
        every { cloudFileService.listFilesRecursively("remote:Library/Movies") } returns listOf("A/00000.clpi", "A/00001.clpi", "A/cover.jpg", "A/Arapef (2009) {tmdb-1}.mkv")
        every { cloudFileService.listFilesRecursively("remote:Library/Series-Shows") } returns null
    }

    private fun deleteUnwantedFiles(vararg kinds: String): String =
        MockHttpServletResponse().also { libraryCleanup.deleteUnwantedFiles(it, null, kinds.toList()) }.contentAsString

    @Test
    fun shouldListTheUnwantedFilesByTheirType() {
        givenUnwantedFiles()

        assertThat(libraryCleanup.unwantedFilesPage())
            .contains("Series-Shows can't be listed, not checked", "clpi [2]", "<details open=\"open\">", "Movies/A/00001.clpi", "jpg [1]", "onsubmit=\"${AdminPages.CONFIRM_DELETE_UNWANTED_FILES_SCRIPT}\"")
            .doesNotContain("Arapef")
    }

    @Test
    fun shouldDeleteOnlyTheUnwantedFilesOfTheTickedTypes() {
        givenUnwantedFiles()
        every { cloudFileService.deleteFile("remote:Library/Movies/A/00000.clpi") } returns null
        every { cloudFileService.deleteFile("remote:Library/Movies/A/00001.clpi") } returns "locked"

        // a type which isn't unwanted deletes nothing, whatever the form says
        assertThat(deleteUnwantedFiles("clpi", "mkv")).contains("could not delete Movies/A/00001.clpi: locked", "deleted 1 file(s), 1 failed")
        verify(exactly = 2) { cloudFileService.deleteFile(any()) }
    }

    @Test
    fun shouldDeleteNoUnwantedFilesWithoutATickedType() {
        givenUnwantedFiles()

        assertThat(deleteUnwantedFiles()).contains("deleted 0 file(s)")
        verify(exactly = 0) { cloudFileService.deleteFile(any()) }
    }

    @Test
    fun shouldListTheLargeFilesOrTellThereAreNone() {
        every { cloudFileService.listFilesWithSizeRecursively("remote:Library") } returns null
        assertThat(libraryCleanup.largeFilesPage()).contains("<h3>Files above 40 GB</h3>", "the library can't be listed")

        every { cloudFileService.listFilesWithSizeRecursively("remote:Library") } returns listOf(CloudFileService.RemoteFile("Movies/A/a.mkv", 1))
        assertThat(libraryCleanup.largeFilesPage()).contains("<h3>Files above 40 GB [0]</h3>", "No files above")

        val huge = 50L * 1024 * 1024 * 1024
        every { cloudFileService.listFilesWithSizeRecursively("remote:Library") } returns listOf(
            CloudFileService.RemoteFile("Movies/A/a.mkv", huge), CloudFileService.RemoteFile("Movies/B/b.mkv", huge + 1)
        )
        assertThat(libraryCleanup.largeFilesPage()).contains("<h3>Files above 40 GB [2]</h3>", "50.0 GB Movies/B/b.mkv", "<br>50.0 GB Movies/A/a.mkv")
    }

    @Test
    fun shouldQueueTheMovieOfTheIdOfADeletedFile() {
        val movie = MediaItem("Arapef", year = 2009, type = MediaType.Movie, id = "{tmdb-1}")
        every { mediaProxyService.findByRemoteMediaId("{tmdb-1}", any(), null) } returns movie
        every { cloudFileService.deleteFile(any()) } returns null

        assertThat(location(libraryCleanup.deleteAndQueue("Movies/A/Arapef (2009) {tmdb-1}.mkv", null))).contains("queued [Arapef (2009)]")
        verify { queueService.add(movie) }
    }

    @Test
    fun shouldQueueTheTitleOfAFileWithoutYear() {
        every { cloudFileService.deleteFile(any()) } returns null

        assertThat(location(libraryCleanup.deleteAndQueue("Movies/A/Arapef.mkv", null))).contains("queued [Arapef]")
    }

    @Test
    fun shouldNotDeleteWhatCannotBeQueued() {
        every { mediaProxyService.findByRemoteMediaId("{tvdb-3}", any(), null) } returns MediaItem("Ivakisaka", type = MediaType.Series)

        assertThat(location(libraryCleanup.deleteAndQueue("Series-Shows/I/Ivakisaka {tvdb-3}/x.mkv", null))).contains("only movies can be queued")
        assertThat(location(libraryCleanup.deleteAndQueue("Movies/A/.mkv", null))).contains("only movies can be queued")
        verify(exactly = 0) { cloudFileService.deleteFile(any()) }
    }

    @Test
    fun shouldNotQueueAFileWhichCouldNotBeDeleted() {
        every { cloudFileService.deleteFile(any()) } returns "locked"

        assertThat(location(libraryCleanup.deleteAndQueue("Movies/A/Arapef.mkv", null))).contains("could not delete", "not queued")
        verify(exactly = 0) { queueService.add(any()) }
    }

    private fun renameRunPage(): String = MockHttpServletResponse().also(renameRunController::renameRunPage).contentAsString

    private fun preview(library: File, result: ContentRenamer.RunResult = ContentRenamer.RunResult(), includedTransfer: Boolean = false) =
        RenameRunService.State.Previewed("p1", library, result, checkedRenamedFiles = true, includedTransfer = includedTransfer)

    @Test
    fun shouldShowTheStatesOfTheRenameRun(@TempDir library: File) {
        libraryRoot = library.path

        every { renameRun.state } returns RenameRunService.State.Failed("the library is gone")
        assertThat(renameRunPage()).contains("the library is gone")

        every { renameRun.state } returns RenameRunService.State.Renamed("moved 3 files")
        assertThat(renameRunPage()).contains("moved 3 files")

        every { renameRun.state } returns RenameRunService.State.Running("renaming", Instant.now())
        assertThat(renameRunPage()).contains("this page reloads itself")

        every { renameRun.state } returns preview(library, includedTransfer = true)
        assertThat(renameRunPage()).contains("Nothing to rename.", "checked all files, transfer included")
    }

    @Test
    fun shouldShowTheFilesOfARunningPreviewUntilItFails(@TempDir library: File) {
        libraryRoot = library.path
        val result = ContentRenamer.RunResult().apply {
            moves += ContentRenamer.Move(File(library, "Movies/a.mkv"), File(library, "Movies/A/Arapef (2009).mkv"))
            currentFolder = File(library, "Movies")
        }
        val running = RenameRunService.State.Running("previewing", Instant.now(), preview(library, result))
        every { renameRun.state } returnsMany listOf(running, running, running, RenameRunService.State.Failed("stopped"))

        assertThat(renameRunPage()).contains("Movies/a.mkv", "→ Movies/A/Arapef (2009).mkv", "stopped")
    }

    @Test
    fun shouldOfferAReloadIfAnotherRunFollowsTheRunningPreview(@TempDir library: File) {
        libraryRoot = library.path
        val running = RenameRunService.State.Running("previewing", Instant.now(), preview(library))
        every { renameRun.state } returnsMany listOf(running, running, RenameRunService.State.Idle)

        assertThat(renameRunPage()).contains("reload")
    }

    @Test
    fun shouldRenameNothingWithoutASelection(@TempDir library: File) {
        libraryRoot = library.path

        renameRunController.renameFiles("p1", null, null)
        renameRunController.renameFiles("p1", emptyList(), null)

        verify(exactly = 0) { renameRun.rename(any(), any(), any()) }
    }
}
