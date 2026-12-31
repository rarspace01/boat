package boat.rename

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

internal class DuplicateCleanupServiceTest {

    @TempDir
    lateinit var library: File

    // the file with "1080p" in its name has the higher resolution
    private val service = DuplicateCleanupService(
        { _, _ ->
            DuplicateCleaner(
                videoProbe = { file ->
                    val height = if ("1080p" in file.name) 1080 else 720
                    ProbeResult.Read(VideoInfo("h264", height * 16 / 9, height, 4_000_000, if ("long" in file.name) 9000.0 else 5400.0))
                },
                probeThreads = 1,
                codecWeightPercent = 100,
                betterCodecMarginPercent = 20,
            )
        },
        { it.run() },
        { saves++ },
    )

    private var saves = 0

    private fun movie(name: String) = File(library, "Movies/A/$name").apply {
        parentFile.mkdirs()
        writeText(name)
    }

    private fun analysis(): DuplicateCleanupService.State.Analysed {
        service.analyse(library)
        return service.state as DuplicateCleanupService.State.Analysed
    }

    @Test
    fun shouldDeleteTheWorseVersionsOfTheSelectedDuplicatesOnly() {
        val better = movie("Arapef (2009) {tmdb-1}.1080p.mkv")
        val worse = movie("Arapef (2009) {tmdb-1}.720p.mkv")
        movie("Opave (2010) {tmdb-2}.1080p.mkv")
        val notSelected = movie("Opave (2010) {tmdb-2}.720p.mkv")
        val analysis = analysis()
        assertThat(worse).exists()
        assertThat(service.freed).isNull()
        val size = worse.length()
        // what was read is kept for the next run and the re-encode analysis
        assertThat(saves).isEqualTo(1)
        assertThat(analysis.libraryFolder).isEqualTo(library)

        val isStarted = service.clean(analysis.id, setOf(analysis.groups.indexOfFirst { it.keep.file == better }))

        assertThat(isStarted).isTrue
        assertThat(better).exists()
        assertThat(worse).doesNotExist()
        assertThat(notSelected).exists()
        assertThat((service.state as DuplicateCleanupService.State.Cleaned).report).contains("DELETE", worse.name)
        assertThat(service.freed?.last).isEqualTo(FreedSpace(1, size))
        analysis()
        assertThat(service.freed).isNull()
    }

    @Test
    fun shouldFindTheSubtitlesWhichAreThereMoreThanOnce() {
        val names = listOf("Opave (2010) {tmdb-2}.en.srt", "Opave (2010) {tmdb-2}.eng.srt")
        (names + "Opave (2010) {tmdb-2}.mkv").forEach { movie(it) }

        val analysis = analysis()

        assertThat(analysis.groups).isEmpty()
        assertThat(analysis.subtitles.duplicates.single().subtitles).isEqualTo(names.map { "Movies/A/$it" })
    }

    @Test
    fun shouldDeleteTheIdenticalSubtitlesAndKeepTheAnalysis() {
        movie("Opave (2010) {tmdb-2}.mkv")
        val kept = movie("Opave (2010) {tmdb-2}.en.srt").apply { writeText("same") }
        val copy = movie("Opave (2010) {tmdb-2}.eng.srt").apply { writeText("same") }
        val analysis = analysis()
        assertThat(copy).exists()

        assertThat(service.deleteIdenticalSubtitles("other")).isFalse
        assertThat(copy).exists()
        var deleted = emptyList<IdenticalSubtitles.Copy>()
        assertThat(service.deleteIdenticalSubtitles(analysis.id) { deleted = it }).isTrue

        assertThat(copy).doesNotExist()
        assertThat(kept).exists()
        assertThat(service.freed?.last).isEqualTo(FreedSpace(1, "same".length.toLong()))
        assertThat(deleted.map { it.subtitle }).containsExactly("Movies/A/${copy.name}")
        assertThat(service.state).isSameAs(analysis)
    }

    @Test
    fun shouldSolveTheUndecidedGroupsOfTheChosenMovieOnly() {
        val short = movie("Arapef (2009) {tmdb-1}.720p.mkv")
        val long = movie("Arapef (2009) {tmdb-1}.long.mkv")
        val subtitle = movie("Arapef (2009) {tmdb-1}.long.en.srt")
        val others = listOf(movie("Opave (2010) {tmdb-2}.720p.mkv"), movie("Opave (2010) {tmdb-2}.long.mkv"))
        val analysis = analysis()
        val work = "movie {tmdb-1} pt0"
        val freed = FreedSpace(2, long.length() + subtitle.length())
        assertThat(analysis.unsureGroups.map { it.work }).containsExactlyInAnyOrder(work, "movie {tmdb-2} pt0")

        assertThat(service.solve("other", work, UnsureSolution.DELETE_LONGER)).isFalse
        assertThat(long).exists()
        assertThat(service.solve(analysis.id, work, UnsureSolution.DELETE_LONGER)).isTrue

        assertThat(short).exists()
        assertThat(long).doesNotExist()
        // it doesn't fit the version which stays
        assertThat(subtitle).doesNotExist()
        assertThat(others).allMatch { it.isFile }
        assertThat(service.state).isSameAs(analysis)
        assertThat(analysis.openUnsureGroups().map { it.work }).containsExactly("movie {tmdb-2} pt0")
        // the other solution of a page which is still open deletes nothing more
        assertThat(service.freed?.last).isEqualTo(freed)
        service.solve(analysis.id, work, UnsureSolution.DELETE_SHORTER)
        assertThat(short).exists()
        assertThat(service.freed).isEqualTo(DuplicateCleanupService.Freed(FreedSpace.NONE, freed))
    }

    @Test
    fun shouldDeleteAndRenameTheSubtitlesOfAnotherRelease() {
        val name = "Opave (2010) {tmdb-2}"
        listOf("$name.mkv", "$name.en.srt", "$name.720p.en.srt", "$name.720p.de.srt", "$name.x265.de.srt", "$name.720p.srt").forEach { movie(it) }
        val analysis = analysis()
        fun names() = File(library, "Movies/A").list()!!.toList() - "$name.mkv"
        assertThat(service.changeLeftovers("other", LeftoverSubtitles.Action.DELETE_REPLACED)).isFalse

        var changed = emptyList<String>()
        assertThat(service.changeLeftovers(analysis.id, LeftoverSubtitles.Action.DELETE_REPLACED) { changed = it }).isTrue
        assertThat(changed).containsExactly("Movies/A/$name.720p.en.srt")
        assertThat(names()).doesNotContain("$name.720p.en.srt").contains("$name.en.srt").hasSize(4)
        val freed = service.freed
        assertThat(freed?.last).isEqualTo(FreedSpace(1, "$name.720p.en.srt".length.toLong()))

        service.changeLeftovers(analysis.id, LeftoverSubtitles.Action.RENAME_OTHERS)
        // the name is only free for the first one, nothing is overwritten
        assertThat(names()).containsExactlyInAnyOrder("$name.en.srt", "$name.de.srt", "$name.x265.de.srt", "$name.720p.srt")
        assertThat(File(library, "Movies/A/$name.de.srt")).hasContent("$name.720p.de.srt")
        // a rename frees nothing
        assertThat(service.freed).isEqualTo(freed)

        service.changeLeftovers(analysis.id, LeftoverSubtitles.Action.DELETE_OTHERS)
        assertThat(names()).containsExactlyInAnyOrder("$name.en.srt", "$name.de.srt")
    }

    @Test
    fun shouldKeepTheWorseVersionIfTheBetterOneIsGoneSinceTheAnalysis() {
        val better = movie("Arapef (2009) {tmdb-1}.1080p.mkv")
        val worse = movie("Arapef (2009) {tmdb-1}.720p.mkv")
        val analysis = analysis()
        better.delete()

        service.clean(analysis.id, setOf(0))

        assertThat(worse).exists()
        assertThat((service.state as DuplicateCleanupService.State.Cleaned).report).contains("SKIPPED")
        assertThat(service.freed?.last).isEqualTo(FreedSpace.NONE)
    }

    @Test
    fun shouldNotDeleteForAnotherAnalysisThanTheCurrentOne() {
        movie("Arapef (2009) {tmdb-1}.1080p.mkv")
        val worse = movie("Arapef (2009) {tmdb-1}.720p.mkv")
        val old = analysis()
        analysis()

        assertThat(service.clean(old.id, setOf(0))).isFalse
        assertThat(worse).exists()
    }
}
