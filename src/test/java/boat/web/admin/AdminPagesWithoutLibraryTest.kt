package boat.web.admin

import boat.core.BoatSettings
import boat.library.CloudFileService
import boat.library.LibraryIndex
import boat.media.MediaProxyService
import boat.queue.QueueService
import boat.rename.ContentRenamer
import boat.rename.RenameRunService
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.NullSource
import org.junit.jupiter.params.provider.ValueSource
import org.junit.jupiter.api.Test
import org.springframework.http.HttpHeaders
import org.springframework.http.ResponseEntity
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken
import java.net.URLDecoder
import java.nio.charset.StandardCharsets

/** Each page and action of the library without the library: RCLONEDIR not set, a path outside of it, a remote one. */
internal class AdminPagesWithoutLibraryTest {

    private val cloudFileService: CloudFileService = mockk()
    private val libraryIndex = LibraryIndex(cloudFileService, BoatSettings { null })
    private val renameRun: RenameRunService = mockk(relaxed = true) { every { state } returns RenameRunService.State.Idle }
    private var libraryRoot: String? = null
    private val settings = BoatSettings { key -> libraryRoot.takeIf { key == BoatSettings.RCLONE_DIR } }
    private val fileBrowser = FileBrowserController(cloudFileService, libraryIndex, mockk<ContentRenamer>(), settings)
    private val libraryCleanup = LibraryCleanupController(cloudFileService, libraryIndex, mockk<MediaProxyService>(), mockk<QueueService>(), settings)
    private val renameRunController = RenameRunController(libraryIndex, renameRun, settings)
    private val admin = UsernamePasswordAuthenticationToken("admin", "p")

    private fun location(response: ResponseEntity<Void>): String =
        URLDecoder.decode(response.headers.getFirst(HttpHeaders.LOCATION)!!, StandardCharsets.UTF_8)

    private fun streamed(page: (MockHttpServletResponse) -> Unit): String = MockHttpServletResponse().also(page).contentAsString

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = ["", " "])
    fun shouldTellOnEveryPageThatTheLibraryIsNotSet(root: String?) {
        libraryRoot = root
        listOf(
            fileBrowser.files(null, null), fileBrowser.reidentify("Movies/A/Arapef.mkv"), streamed(fileBrowser::missingIds),
            libraryCleanup.emptyFoldersPage(), libraryCleanup.orphanSubtitlesPage(), libraryCleanup.unwantedFilesPage(), libraryCleanup.largeFilesPage(),
            streamed(renameRunController::renameRunPage), streamed { libraryCleanup.deleteUnwantedFiles(it, admin, listOf("clpi")) },
        ).forEach { assertThat(it).contains("RCLONEDIR is not set") }
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = ["", " "])
    fun shouldChangeNothingWithoutTheLibrary(root: String?) {
        libraryRoot = root
        listOf(
            fileBrowser.deleteFile("Movies/A/Arapef.mkv", admin), fileBrowser.deleteSeriesFolder("Series-Shows/A/Arapef", admin),
            fileBrowser.renameFile("Movies/A/Arapef.mkv", "Movies/A/Opave.mkv", admin),
            libraryCleanup.deleteEmptyFolders(admin), libraryCleanup.deleteOrphanSubtitles(admin, true), libraryCleanup.deleteAndQueue("Movies/A/Arapef.mkv", admin),
        ).forEach { assertThat(location(it)).contains("RCLONEDIR is not set") }
        verify(exactly = 0) { cloudFileService.deleteFile(any()) }
        verify(exactly = 0) { cloudFileService.deleteDirectory(any()) }
    }

    @Test
    fun shouldNotTouchAPathOutsideOfTheLibrary() {
        libraryRoot = "remote:Library"
        listOf("", "/", "../Other", "Movies/../../Other").forEach { path ->
            assertThat(location(fileBrowser.deleteFile(path, admin))).describedAs(path).contains("invalid path")
            assertThat(location(fileBrowser.deleteSeriesFolder(path, admin))).describedAs(path).contains("invalid path")
            assertThat(location(libraryCleanup.deleteAndQueue(path, null))).describedAs(path).contains("invalid path")
            assertThat(location(fileBrowser.renameFile(path, "Movies/A/Opave.mkv", null))).describedAs(path).contains("invalid path")
            assertThat(location(fileBrowser.renameFile("Movies/A/Arapef.mkv", path, null))).describedAs(path).contains("invalid path")
            assertThat(fileBrowser.reidentify(path)).describedAs(path).contains("invalid path")
        }
    }

    @Test
    fun shouldShowTheMessageOfAnActionAboveTheFiles() {
        assertThat(fileBrowser.files(null, "deleted [x]")).contains("<b>deleted [x]</b>")
        assertThat(fileBrowser.files(null, " ")).doesNotContain("<b> </b>")
    }

    @Test
    fun shouldRenameOnlyInALocalLibrary() {
        libraryRoot = "remote:Library"
        listOf(
            renameRunController.previewRename(true, true), renameRunController.renameFiles("run-1", listOf(0), admin),
            renameRunController.renameAllFiles("run-1", admin),
        ).forEach { assertThat(location(it)).isEqualTo("./renameRun") }
        verify(exactly = 0) { renameRun.preview(any(), any(), any()) }
        verify(exactly = 0) { renameRun.rename(any(), any(), any()) }
        verify(exactly = 0) { renameRun.renameAll(any(), any()) }
    }
}
