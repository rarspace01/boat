package boat.web.admin

import boat.core.BoatSettings
import boat.library.CloudFileService
import boat.library.LibraryIndex
import boat.rename.DuplicateCleaner
import boat.rename.DuplicateCleanupService
import boat.rename.FreedSpace
import boat.rename.IdenticalSubtitles
import boat.releases.QualityLevel
import boat.rename.SpaceSaving
import boat.rename.LeftoverSubtitles
import boat.rename.SubtitleDuplicates
import boat.rename.UnsureSolution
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
import java.io.File
import java.time.Instant

/** The cleanup of the duplicates: the analysis is started, shown in each of its states and its ticked groups deleted. */
internal class DuplicateControllerTest {

    private val cloudFileService: CloudFileService = mockk()
    private val libraryIndex: LibraryIndex = spyk(LibraryIndex(cloudFileService, BoatSettings { null }))
    private val duplicateCleanup: DuplicateCleanupService = mockk(relaxed = true) {
        every { state } returns DuplicateCleanupService.State.Idle
        every { freed } returns null
    }
    private var libraryRoot: String? = "remote:Library"
    private val controller = DuplicateController(
        libraryIndex, duplicateCleanup, BoatSettings { key -> libraryRoot.takeIf { key == BoatSettings.RCLONE_DIR } },
    )

    private fun page(): String = controller.duplicates()

    private fun isRedirectToTheDuplicates(response: ResponseEntity<Void>) {
        assertThat(response.statusCode).isEqualTo(HttpStatus.SEE_OTHER)
        assertThat(response.headers.getFirst(HttpHeaders.LOCATION)).isEqualTo("./duplicates")
    }

    private fun version(file: File, height: Int) = DuplicateCleaner.Version(file, VideoInfo("h264", height * 16 / 9, height, 1_000_000, 2520.0))

    @Test
    fun shouldShowEachStateOfTheCleanupOnTheOnePage(@TempDir library: File) {
        libraryRoot = library.path
        assertThat(page()).contains("Analyse for cleanup", "Nothing analysed yet.")

        every { duplicateCleanup.state } returns DuplicateCleanupService.State.Running("analysing the videos", Instant.parse("2026-02-01T12:00:00Z"))
        assertThat(page()).contains("analysing the videos since", "this page reloads itself", "http-equiv=\"refresh\"")
            .doesNotContain("Analyse for cleanup")

        every { duplicateCleanup.state } returns DuplicateCleanupService.State.Failed("the library is gone")
        assertThat(page()).contains("the library is gone")

        every { duplicateCleanup.state } returns DuplicateCleanupService.State.Cleaned("deleted 2 files")
        assertThat(page()).contains("<pre style=\"white-space:pre-wrap\">deleted 2 files</pre>")

        every { duplicateCleanup.state } returns DuplicateCleanupService.State.Analysed("id", emptyList(), emptyList(), library)
        assertThat(page()).contains("No clear cases.", "Analyse for cleanup").doesNotContain("Delete the worse versions")
    }

    @Test
    fun shouldShowTheSpaceWhichWasFreed(@TempDir library: File) {
        libraryRoot = library.path
        val states = listOf(
            DuplicateCleanupService.State.Cleaned("report"), DuplicateCleanupService.State.Analysed("id", emptyList(), emptyList(), library),
        )
        val last = FreedSpace(2, 3L shl 29)
        for (state in states) {
            every { duplicateCleanup.state } returns state
            every { duplicateCleanup.freed } returns null
            assertThat(page()).doesNotContain("freed")
            every { duplicateCleanup.freed } returns DuplicateCleanupService.Freed(last, last)
            assertThat(page()).contains("The last deletion freed: 2 file(s), 1.50 GB").doesNotContain("since the analysis")
            every { duplicateCleanup.freed } returns DuplicateCleanupService.Freed(last, last + FreedSpace(1, 1L shl 29))
            assertThat(page()).contains("2 file(s), 1.50 GB", "(since the analysis: 3 file(s), 2.00 GB)")
        }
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
    fun shouldOfferToDeleteTheIdenticalSubtitles(@TempDir library: File) {
        isRedirectToTheDuplicates(controller.deleteIdenticalSubtitles("id", null))
        verify(exactly = 0) { duplicateCleanup.deleteIdenticalSubtitles(any(), any()) }
        libraryRoot = library.path
        File(library, "Movies/A").mkdirs()
        val paths = listOf("Opave.mkv", "Opave.en.srt", "Opave.eng.srt").map { "Movies/A/$it" }.onEach { File(library, it).writeText("x") }
        val copy = IdenticalSubtitles.Copy(paths[2], paths[1])
        every { duplicateCleanup.state } returns DuplicateCleanupService.State.Analysed(
            "analysis-1", emptyList(), emptyList(), library, SubtitleDuplicates.find(paths), listOf(copy),
        )
        // not listed a second time among those which have to be checked
        assertThat(page()).contains("Identical subtitles [1]", "KEEP ${paths[1]}", "DELETE ${paths[2]}", "Duplicate subtitles [0]")

        val afterwards = slot<(List<IdenticalSubtitles.Copy>) -> Unit>()
        every { duplicateCleanup.deleteIdenticalSubtitles("analysis-1", capture(afterwards)) } returns true
        isRedirectToTheDuplicates(controller.deleteIdenticalSubtitles("analysis-1", null))
        afterwards.captured(listOf(copy))
        verify { libraryIndex.forget(match { it.trimEnd('/').endsWith("Movies/A") }) }

        File(library, paths[2]).delete()
        assertThat(page()).doesNotContain("Identical subtitles")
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
    fun shouldOfferToSelectAllGroupsAlsoThoseWithAWarning(@TempDir library: File) {
        libraryRoot = library.path
        fun group(id: Int, warning: String?) = DuplicateCleaner.DuplicateGroup(
            "movie {tmdb-$id}", version(File(library, "a$id.mkv"), 1080), listOf(version(File(library, "b$id.mkv"), 720)), warning = warning,
        )
        fun pageOf(vararg groups: DuplicateCleaner.DuplicateGroup): String {
            every { duplicateCleanup.state } returns DuplicateCleanupService.State.Analysed("id", groups.toList(), emptyList(), library)
            return page()
        }

        val page = pageOf(group(1, null), group(2, "no sound in: de"))
        assertThat(page).contains("<input type=\"checkbox\" onchange=\"${AdminPages.SELECT_ALL_DUPLICATES_SCRIPT}\"> select all, also the 1 with a ⚠ warning")
        assertThat(page).contains("name=\"group\" value=\"0\" checked").doesNotContain("name=\"group\" value=\"1\" checked")
        assertThat(pageOf(group(1, null))).contains(" select all</label>")
    }

    @Test
    fun shouldOfferASolutionForAllUndecidedEpisodesOfAShow(@TempDir library: File) {
        libraryRoot = library.path
        val folder = File(library, "Series-Shows/D/Dobi {tvdb-1}/Season 1").also { it.mkdirs() }
        val groups = (1..2).map { episode ->
            val (short, long) = listOf("a", "b").map { version(File(folder, "Dobi.S01E0$episode.$it.mkv").apply { writeText("x") }, 720) }
            DuplicateCleaner.UnsureGroup(
                "series {tvdb-1} S01E0$episode", listOf(short.file, long.file), "not equally long", listOf(short, long),
                solutions = listOf(UnsureSolution("Delete the longer versions", DuplicateCleaner.DuplicateGroup("k", short, listOf(long)))),
            )
        }
        every { duplicateCleanup.state } returns DuplicateCleanupService.State.Analysed("analysis-1", emptyList(), groups, library)

        val page = page()
        assertThat(page).contains(
            "series {tvdb-1} Dobi {tvdb-1} [2]", "action=\"./solveDuplicates\"", "name=\"work\" value=\"series {tvdb-1}\"",
            "(1) Delete the longer versions</button> 2 file(s)",
        )
        assertThat(page.substringAfter("Season 1/Dobi.S01E01.b.mkv").substringBefore("<br>")).contains("<b>(1)</b>")
        assertThat(page.substringAfter("Season 1/Dobi.S01E01.a.mkv").substringBefore("<br>")).doesNotContain("<b>(1)</b>")

        val afterwards = slot<(List<DuplicateCleaner.DuplicateGroup>) -> Unit>()
        every { duplicateCleanup.solve("analysis-1", "series {tvdb-1}", "Delete the longer versions", capture(afterwards)) } returns true
        isRedirectToTheDuplicates(controller.solveDuplicates("analysis-1", "series {tvdb-1}", "Delete the longer versions", null))
        afterwards.captured(groups.map { it.solutions.single().group })
        verify { libraryIndex.forget(match { "Series-Shows/D" in it }) }

        // one file is left of the first episode
        File(folder, "Dobi.S01E01.b.mkv").delete()
        assertThat(page()).contains("Dobi {tvdb-1} [1]").doesNotContain("Dobi.S01E01.a.mkv")
    }

    @Test
    fun shouldOfferToChangeTheSubtitlesOfAnotherReleaseAtOnce(@TempDir library: File) {
        isRedirectToTheDuplicates(controller.leftoverSubtitles("id", LeftoverSubtitles.Action.DELETE_REPLACED, null))
        verify(exactly = 0) { duplicateCleanup.changeLeftovers(any(), any(), any()) }
        libraryRoot = library.path
        File(library, "Movies/O").mkdirs()
        val movie = "Movies/O/Opave (2010) {tmdb-2}"
        val paths = listOf("$movie.mkv", "$movie.en.srt", "$movie.720p.en.srt", "$movie.720p.de.srt").onEach { File(library, it).writeText("x") }
        every { duplicateCleanup.state } returns
                DuplicateCleanupService.State.Analysed("analysis-1", emptyList(), emptyList(), library, SubtitleDuplicates.find(paths))

        assertThat(page()).contains(
            "Subtitles of another release [2]", "name=\"action\" value=\"DELETE_REPLACED\"", "name=\"action\" value=\"DELETE_OTHERS\"",
            "Name 1 like their video", "→ Opave (2010) {tmdb-2}.de.srt",
        )

        val afterwards = slot<(List<String>) -> Unit>()
        every { duplicateCleanup.changeLeftovers("analysis-1", LeftoverSubtitles.Action.RENAME_OTHERS, capture(afterwards)) } returns true
        isRedirectToTheDuplicates(controller.leftoverSubtitles("analysis-1", LeftoverSubtitles.Action.RENAME_OTHERS, null))
        afterwards.captured(listOf(paths.last()))
        verify { libraryIndex.forget(match { it.trimEnd('/').endsWith("Movies/O") }) }
    }

    @Test
    fun shouldMarkTheVersionsBelowTheQualitySmall(@TempDir library: File) {
        libraryRoot = library.path
        fun episode(name: String, codec: String, bitrate: Long?) =
            DuplicateCleaner.Version(File(library, "Series-Shows/A/$name"), VideoInfo(codec, 1920, 1080, bitrate, 2520.0))
        val group = DuplicateCleaner.DuplicateGroup(
            "series {tvdb-1} S01E01", episode("kept.mkv", "h264", 10_000_000),
            listOf(episode("low.mkv", "hevc", 2_000_000), episode("enough.mkv", "hevc", 2_700_000), episode("unknown.mkv", "hevc", null)),
        )
        val low = episode("unsure.mkv", "h264", 3_000_000)
        val unsure = DuplicateCleaner.UnsureGroup("series {tvdb-1} S01E02", listOf(low.file), "different runtimes", listOf(low))
        // a group is only shown while more than one of its files is there
        val other = File(library, "Series-Shows/A/other.mkv")
        val unsure2 = DuplicateCleaner.UnsureGroup(unsure.key, unsure.files + other, unsure.reason, unsure.versions)
        File(library, "Series-Shows/A").mkdirs()
        unsure2.files.forEach { it.writeText("x") }
        every { duplicateCleanup.state } returns DuplicateCleanupService.State.Analysed("id", listOf(group), listOf(unsure2), library)

        val page = page()

        fun lineOf(name: String) = page.substringAfter("Series-Shows/A/$name").substringBefore("<br>")
        assertThat(lineOf("low.mkv")).contains("⚠ below the quality", "video 2.0 of 2.6 Mbit/s")
        assertThat(lineOf("unsure.mkv")).contains("⚠ below the quality", "video 3.0 of 4.0 Mbit/s")
        listOf("kept.mkv", "enough.mkv", "unknown.mkv").forEach { assertThat(lineOf(it)).doesNotContain("⚠") }
    }

    @Test
    fun shouldMarkTheVersionsBelowTheChosenQualityWhereItCounts(@TempDir library: File) {
        libraryRoot = library.path
        fun episode(name: String, bitrate: Long) =
            DuplicateCleaner.Version(File(library, "Series-Shows/A/$name"), VideoInfo("av1", 1920, 1080, bitrate, 2520.0))
        val groups = listOf(
            DuplicateCleaner.DuplicateGroup("series {tvdb-1} S01E01", episode("kept.mkv", 2_500_000), listOf(episode("middle.mkv", 1_500_000), episode("low.mkv", 1_100_000))),
            DuplicateCleaner.DuplicateGroup("movie {tmdb-1}", episode("movie.mkv", 2_500_000), listOf(episode("lowmovie.mkv", 1_500_000))),
        )
        fun linesWith(level: QualityLevel): (String) -> String {
            every { duplicateCleanup.state } returns
                DuplicateCleanupService.State.Analysed("id", groups, emptyList(), library, spaceSaving = SpaceSaving(level = level))
            val page = page()
            return { name -> page.substringAfter("Series-Shows/A/$name").substringBefore("<br>") }
        }

        val verySmall = linesWith(QualityLevel.VERY_SMALL)
        assertThat(verySmall("low.mkv")).contains("very small", "video 1.1 of 1.4 Mbit/s")
        listOf("kept.mkv", "middle.mkv").forEach { assertThat(verySmall(it)).doesNotContain("⚠") }
        val balanced = linesWith(QualityLevel.BALANCED)
        assertThat(balanced("kept.mkv")).contains("balanced", "video 2.5 of 3.0 Mbit/s")
        // the movies aren't decided by the rule
        assertThat(balanced("movie.mkv")).doesNotContain("⚠")
        assertThat(balanced("lowmovie.mkv")).contains("video 1.5 of 2.0 Mbit/s")
    }

    @Test
    fun shouldNotShowAnAnalysisOfAnotherLibrary(@TempDir library: File, @TempDir otherLibrary: File) {
        // the library moved since the analysis
        val group = DuplicateCleaner.UnsureGroup("movie {tmdb-1}", listOf(File(otherLibrary, "Arapef.mkv")), "different runtimes", emptyList())
        every { duplicateCleanup.state } returns DuplicateCleanupService.State.Analysed("id", emptyList(), listOf(group), otherLibrary)

        for (root in listOf("remote:Library", library.path)) {
            libraryRoot = root
            assertThat(page()).contains("Nothing analysed yet.").doesNotContain("different runtimes")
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
    fun shouldAnalyseAndShowTheRuleOfTheSmallVersions(@TempDir library: File) {
        libraryRoot = library.path
        controller.analyseDuplicates("SMALL_ALL", 720, "HIGH")
        verify { duplicateCleanup.analyse(library, SpaceSaving(720, QualityLevel.HIGH, includesMovies = true)) }
        // values which are not offered are the defaults
        controller.analyseDuplicates("SMALL_EPISODES", 5, "x")
        verify { duplicateCleanup.analyse(library, SpaceSaving()) }

        val folder = File(library, "Movies/A").also { it.mkdirs() }
        val group = DuplicateCleaner.DuplicateGroup(
            "movie {tmdb-1}", version(File(folder, "a.mkv"), 1080), listOf(version(File(folder, "b.mkv"), 2160)), warning = "no sound in: de",
        )
        every { duplicateCleanup.state } returns DuplicateCleanupService.State.Analysed(
            "analysis-1", listOf(group), emptyList(), library, spaceSaving = SpaceSaving(720, QualityLevel.HIGH, includesMovies = true),
        )
        assertThat(page()).contains("⚠ no sound in: de", "at least 720p", "name=\"group\" value=\"0\">", "value=\"SMALL_ALL\" selected", "value=\"HIGH\" selected")
        assertThat(controller.duplicates("SMALL_EPISODES", 1080, "SMALL")).contains("value=\"SMALL_EPISODES\" selected", "value=\"SMALL\" selected")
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
        assertThat(page()).contains("Reads the videos to find the better versions")

        libraryRoot = " "
        assertThat(page()).contains("RCLONEDIR is not set")
    }
}
