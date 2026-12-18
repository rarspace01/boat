package boat.web.admin

import boat.core.BoatSettings
import boat.library.CloudFileService
import boat.library.LibraryIndex
import boat.rename.DuplicateCleaner
import boat.rename.DuplicateCleanupService
import boat.rename.VideoInfo
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.spyk
import io.mockk.verify
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.mock.web.MockHttpServletResponse
import java.io.File
import java.time.Instant

/** The cleanup of the duplicates: the analysis is started, shown in each of its states and its ticked groups deleted. */
internal class DuplicateControllerTest {

    private val cloudFileService: CloudFileService = mockk()
    private val libraryIndex: LibraryIndex = spyk(LibraryIndex(cloudFileService, BoatSettings { null }))
    private val duplicateCleanup: DuplicateCleanupService = mockk(relaxed = true) {
        every { state } returns DuplicateCleanupService.State.Idle
    }
    private var libraryRoot: String? = "remote:Library"
    private val controller = DuplicateController(
        cloudFileService, libraryIndex, duplicateCleanup, BoatSettings { key -> libraryRoot.takeIf { key == BoatSettings.RCLONE_DIR } },
    )

    private fun isRedirectToTheCleanup(response: ResponseEntity<Void>) {
        assertThat(response.statusCode).isEqualTo(HttpStatus.SEE_OTHER)
        assertThat(response.headers.getFirst(HttpHeaders.LOCATION)).isEqualTo("./duplicateCleanup")
    }

    private fun version(file: File, height: Int) = DuplicateCleaner.Version(file, VideoInfo("h264", height * 16 / 9, height, 1_000_000, 2520.0))

    @Test
    fun shouldShowEachStateOfTheCleanup() {
        assertThat(controller.duplicateCleanupPage()).contains("Nothing analysed yet.")

        every { duplicateCleanup.state } returns DuplicateCleanupService.State.Running("analysing the videos", Instant.parse("2026-02-01T12:00:00Z"))
        assertThat(controller.duplicateCleanupPage()).contains("analysing the videos since", "this page reloads itself", "http-equiv=\"refresh\"")

        every { duplicateCleanup.state } returns DuplicateCleanupService.State.Failed("the library is gone")
        assertThat(controller.duplicateCleanupPage()).contains("the library is gone")

        every { duplicateCleanup.state } returns DuplicateCleanupService.State.Cleaned("deleted 2 files")
        assertThat(controller.duplicateCleanupPage()).contains("<pre style=\"white-space:pre-wrap\">deleted 2 files</pre>")

        every { duplicateCleanup.state } returns DuplicateCleanupService.State.Analysed("id", emptyList(), emptyList(), java.io.File("library"))
        assertThat(controller.duplicateCleanupPage()).doesNotContain("Delete the worse versions")
    }

    @Test
    fun shouldPreviewTheGroupsWithWhatIsKeptAndWhatIsDeleted(@TempDir library: File) {
        libraryRoot = library.path
        val folder = File(library, "Movies/A").also { it.mkdirs() }
        val (better, worse, worst) = listOf("Arapef.1080p.mkv", "Arapef.720p.mkv", "Arapef.480p.mkv").map { File(folder, it) }
        val group = DuplicateCleaner.DuplicateGroup(
            "movie {tmdb-1}", version(better, 1080), listOf(version(worse, 720), version(worst, 480)), mapOf(worst to "much smaller"),
        )
        every { duplicateCleanup.state } returns DuplicateCleanupService.State.Analysed("analysis-1", listOf(group), emptyList(), java.io.File("library"))

        val page = controller.duplicateCleanupPage()

        assertThat(page).contains("1 clear case(s)", "name=\"id\" value=\"analysis-1\"", "name=\"group\" value=\"0\" checked")
        assertThat(page).contains("KEEP Movies/A/Arapef.1080p.mkv (1080p")
        assertThat(page).contains("DELETE Movies/A/Arapef.720p.mkv (720p")
        assertThat(page.substringAfter("DELETE Movies/A/Arapef.720p.mkv").substringBefore("<br>")).doesNotContain(" - ")
        assertThat(page.substringAfter("DELETE Movies/A/Arapef.480p.mkv").substringBefore("<br>")).endsWith(" - much smaller")
    }

    @Test
    fun shouldShowTheFullPathsOfAnAnalysisOfAnotherLibrary(@TempDir library: File) {
        // the library moved since the analysis
        libraryRoot = "remote:Library"
        val file = File(library, "Arapef.mkv")
        val group = DuplicateCleaner.UnsureGroup("movie {tmdb-1}", listOf(file), "different runtimes", emptyList())
        every { duplicateCleanup.state } returns DuplicateCleanupService.State.Analysed("id", emptyList(), listOf(group), java.io.File("library"))

        val page = controller.duplicateCleanupPage()

        assertThat(page).contains(file.path, "different runtimes").doesNotContain("official runtime", "name=\"path\"")
    }

    @Test
    fun shouldAnalyseOnlyALocalLibrary(@TempDir library: File) {
        isRedirectToTheCleanup(controller.analyseDuplicates())
        libraryRoot = null
        isRedirectToTheCleanup(controller.analyseDuplicates())
        verify(exactly = 0) { duplicateCleanup.analyse(any()) }

        libraryRoot = library.path
        isRedirectToTheCleanup(controller.analyseDuplicates())
        verify(exactly = 1) { duplicateCleanup.analyse(library) }
    }

    @Test
    fun shouldDeleteOnlyTheTickedGroupsOfALocalLibraryAndForgetTheirListings(@TempDir library: File) {
        isRedirectToTheCleanup(controller.cleanDuplicates("id", listOf(0), null))
        libraryRoot = library.path
        isRedirectToTheCleanup(controller.cleanDuplicates("id", null, null))
        isRedirectToTheCleanup(controller.cleanDuplicates("id", emptyList(), null))
        verify(exactly = 0) { duplicateCleanup.clean(any(), any(), any()) }

        val afterwards = slot<(List<DuplicateCleaner.DuplicateGroup>) -> Unit>()
        every { duplicateCleanup.clean("id", setOf(0, 2), capture(afterwards)) } returns true
        isRedirectToTheCleanup(controller.cleanDuplicates("id", listOf(0, 2, 2), null))

        val worse = File(library, "Movies/A/Arapef.720p.mkv")
        afterwards.captured(listOf(DuplicateCleaner.DuplicateGroup("movie {tmdb-1}", version(File(library, "Movies/A/Arapef.1080p.mkv"), 1080), listOf(version(worse, 720)))))
        verify { libraryIndex.forget(match { it.trimEnd('/').endsWith("Movies/A") }) }
    }

    @Test
    fun shouldOfferTheLastAnalysisAndTheCleanupOnlyForALocalLibrary(@TempDir library: File) {
        every { libraryIndex.letterFolders(any()) } returns emptyList()
        fun page() = MockHttpServletResponse().also { controller.duplicates(it) }.contentAsString

        assertThat(page()).contains("disabled=\"disabled\">Analyse for cleanup", "needs RCLONEDIR to be a local folder").doesNotContain("Show the last analysis")

        libraryRoot = library.path
        every { duplicateCleanup.state } returns DuplicateCleanupService.State.Cleaned("deleted")
        assertThat(page()).contains("Reads the videos to find the better versions", "Show the last analysis", "0 duplicate(s), 0 files")

        libraryRoot = " "
        assertThat(page()).contains("RCLONEDIR is not set")
    }
}
