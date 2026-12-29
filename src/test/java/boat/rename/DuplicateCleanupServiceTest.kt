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
                    ProbeResult.Read(VideoInfo("h264", height * 16 / 9, height, 4_000_000, 5400.0))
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
        // what was read is kept for the next run and the re-encode analysis
        assertThat(saves).isEqualTo(1)
        assertThat(analysis.libraryFolder).isEqualTo(library)

        val isStarted = service.clean(analysis.id, setOf(analysis.groups.indexOfFirst { it.keep.file == better }))

        assertThat(isStarted).isTrue
        assertThat(better).exists()
        assertThat(worse).doesNotExist()
        assertThat(notSelected).exists()
        assertThat((service.state as DuplicateCleanupService.State.Cleaned).report).contains("DELETE", worse.name)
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
        assertThat(deleted.map { it.subtitle }).containsExactly("Movies/A/${copy.name}")
        assertThat(service.state).isSameAs(analysis)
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
