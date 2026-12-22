package boat.web.admin

import boat.core.BoatSettings
import boat.library.CloudFileService
import boat.library.LibraryIndex
import boat.rename.DuplicateCleaner
import boat.rename.DuplicateCleanupService
import boat.rename.SubtitleDuplicates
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
    private val libraryIndex: LibraryIndex = spyk(LibraryIndex(cloudFileService, BoatSettings { null })) {
        every { letterFolders(any()) } returns emptyList()
    }
    private val duplicateCleanup: DuplicateCleanupService = mockk(relaxed = true) {
        every { state } returns DuplicateCleanupService.State.Idle
    }
    private var libraryRoot: String? = "remote:Library"
    private val controller = DuplicateController(
        cloudFileService, libraryIndex, duplicateCleanup, BoatSettings { key -> libraryRoot.takeIf { key == BoatSettings.RCLONE_DIR } },
    )

    private fun page(): String = MockHttpServletResponse().also { controller.duplicates(it) }.contentAsString

    private fun isRedirectToTheDuplicates(response: ResponseEntity<Void>) {
        assertThat(response.statusCode).isEqualTo(HttpStatus.SEE_OTHER)
        assertThat(response.headers.getFirst(HttpHeaders.LOCATION)).isEqualTo("./duplicates")
    }

    private fun version(file: File, height: Int) = DuplicateCleaner.Version(file, VideoInfo("h264", height * 16 / 9, height, 1_000_000, 2520.0))

    @Test
    fun shouldShowEachStateOfTheCleanupOnTheOnePage(@TempDir library: File) {
        libraryRoot = library.path
        val listedByName = "0 duplicate(s), 0 files"
        assertThat(page()).contains("Analyse for cleanup", listedByName)

        every { duplicateCleanup.state } returns DuplicateCleanupService.State.Running("analysing the videos", Instant.parse("2026-02-01T12:00:00Z"))
        assertThat(page()).contains("analysing the videos since", "this page reloads itself", "http-equiv=\"refresh\"")
            .doesNotContain(listedByName, "Analyse for cleanup")

        every { duplicateCleanup.state } returns DuplicateCleanupService.State.Failed("the library is gone")
        assertThat(page()).contains("the library is gone", listedByName)

        every { duplicateCleanup.state } returns DuplicateCleanupService.State.Cleaned("deleted 2 files")
        assertThat(page()).contains("<pre style=\"white-space:pre-wrap\">deleted 2 files</pre>", listedByName)

        // the analysis replaces the list by name, a duplicate isn't shown twice
        every { duplicateCleanup.state } returns DuplicateCleanupService.State.Analysed("id", emptyList(), emptyList(), library)
        assertThat(page()).contains("No clear cases.", "Analyse for cleanup").doesNotContain("Delete the worse versions", listedByName)
    }

    @Test
    fun shouldShowTheSubtitlesOfTheAnalysisWhichAreStillThere(@TempDir library: File) {
        libraryRoot = library.path
        val names = listOf("Opave.mkv", "Opave.en.srt", "Opave.eng.srt", "Arapef.mkv", "Arapef.de.srt", "Arapef.ger.srt")
        File(library, "Movies/A").mkdirs()
        val paths = names.map { "Movies/A/$it" }.onEach { File(library, it).writeText("x") }
        every { duplicateCleanup.state } returns
                DuplicateCleanupService.State.Analysed("id", emptyList(), emptyList(), library, SubtitleDuplicates.find(paths))
        assertThat(page()).contains("Duplicate subtitles [2]")

        File(library, "Movies/A/Arapef.ger.srt").delete()

        assertThat(page()).contains("Duplicate subtitles [1]", "name=\"path\" value=\"Movies/A/Opave.eng.srt\"").doesNotContain("Arapef")
    }

    @Test
    fun shouldPreviewTheGroupsWithWhatIsKeptAndWhatIsDeleted(@TempDir library: File) {
        libraryRoot = library.path
        val folder = File(library, "Movies/A").also { it.mkdirs() }
        val (better, worse, worst) = listOf("Arapef.1080p.mkv", "Arapef.720p.mkv", "Arapef.480p.mkv").map { File(folder, it) }
        val group = DuplicateCleaner.DuplicateGroup(
            "movie {tmdb-1}", version(better, 1080), listOf(version(worse, 720), version(worst, 480)), mapOf(worst to "much smaller"),
        )
        every { duplicateCleanup.state } returns DuplicateCleanupService.State.Analysed("analysis-1", listOf(group), emptyList(), library)

        val page = page()

        assertThat(page).contains("1 clear case(s)", "name=\"id\" value=\"analysis-1\"", "name=\"group\" value=\"0\" checked")
        assertThat(page).contains("KEEP Movies/A/Arapef.1080p.mkv (1080p")
        assertThat(page).contains("DELETE Movies/A/Arapef.720p.mkv (720p")
        assertThat(page.substringAfter("DELETE Movies/A/Arapef.720p.mkv").substringBefore("<br>")).doesNotContain(" - ")
        assertThat(page.substringAfter("DELETE Movies/A/Arapef.480p.mkv").substringBefore("<br>")).endsWith(" - much smaller")
    }

    @Test
    fun shouldNotShowAnAnalysisOfAnotherLibrary(@TempDir library: File, @TempDir otherLibrary: File) {
        // the library moved since the analysis
        val group = DuplicateCleaner.UnsureGroup("movie {tmdb-1}", listOf(File(otherLibrary, "Arapef.mkv")), "different runtimes", emptyList())
        every { duplicateCleanup.state } returns DuplicateCleanupService.State.Analysed("id", emptyList(), listOf(group), otherLibrary)

        for (root in listOf("remote:Library", library.path)) {
            libraryRoot = root
            assertThat(page()).contains("0 duplicate(s), 0 files").doesNotContain("different runtimes")
        }
    }

    @Test
    fun shouldAnalyseOnlyALocalLibrary(@TempDir library: File) {
        isRedirectToTheDuplicates(controller.analyseDuplicates())
        libraryRoot = null
        isRedirectToTheDuplicates(controller.analyseDuplicates())
        verify(exactly = 0) { duplicateCleanup.analyse(any()) }

        libraryRoot = library.path
        isRedirectToTheDuplicates(controller.analyseDuplicates())
        verify(exactly = 1) { duplicateCleanup.analyse(library) }
    }

    @Test
    fun shouldDeleteOnlyTheTickedGroupsOfALocalLibraryAndForgetTheirListings(@TempDir library: File) {
        isRedirectToTheDuplicates(controller.cleanDuplicates("id", listOf(0), null))
        libraryRoot = library.path
        isRedirectToTheDuplicates(controller.cleanDuplicates("id", null, null))
        isRedirectToTheDuplicates(controller.cleanDuplicates("id", emptyList(), null))
        verify(exactly = 0) { duplicateCleanup.clean(any(), any(), any()) }

        val afterwards = slot<(List<DuplicateCleaner.DuplicateGroup>) -> Unit>()
        every { duplicateCleanup.clean("id", setOf(0, 2), capture(afterwards)) } returns true
        isRedirectToTheDuplicates(controller.cleanDuplicates("id", listOf(0, 2, 2), null))

        val worse = File(library, "Movies/A/Arapef.720p.mkv")
        afterwards.captured(listOf(DuplicateCleaner.DuplicateGroup("movie {tmdb-1}", version(File(library, "Movies/A/Arapef.1080p.mkv"), 1080), listOf(version(worse, 720)))))
        verify { libraryIndex.forget(match { it.trimEnd('/').endsWith("Movies/A") }) }
    }

    @Test
    fun shouldOfferTheCleanupOnlyForALocalLibrary(@TempDir library: File) {
        assertThat(page()).contains("disabled=\"disabled\">Analyse for cleanup", "needs RCLONEDIR to be a local folder")

        libraryRoot = library.path
        assertThat(page()).contains("Reads the videos to find the better versions", "0 duplicate(s), 0 files")

        libraryRoot = " "
        assertThat(page()).contains("RCLONEDIR is not set")
    }
}
