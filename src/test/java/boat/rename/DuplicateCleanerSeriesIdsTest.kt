package boat.rename

import boat.media.MediaItem
import boat.media.MediaType
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Path

internal class DuplicateCleanerSeriesIdsTest {

    private class FakeLookup(val tvdbIds: Map<String, String>, val seasons: Map<String, Int>) : SeriesIdLookup {
        override fun tvdbIdOf(tmdbId: String) = tvdbIds[tmdbId]
        override fun tmdbSeries(tmdbId: String) = seasons["tmdb-$tmdbId"]?.let { series("tmdb-$tmdbId", it) }
        override fun tvdbSeries(tvdbId: String) = seasons["tvdb-$tvdbId"]?.let { series("tvdb-$tvdbId", it) }
        private fun series(id: String, seasonCount: Int) =
            MediaItem("Dobi", "Dobi", 2010, MediaType.Series, "{$id}").apply { this.seasonCount = seasonCount }
    }

    private val infos = mutableMapOf<String, VideoInfo>()
    private val probe = VideoProbe { file -> ProbeResult.Read(infos.getValue(file.name)) }

    private fun cleaner(lookup: FakeLookup?) =
        DuplicateCleaner(probe, probeThreads = 1, codecWeightPercent = 100, betterCodecMarginPercent = 20, seriesIdUnifier = lookup?.let { SeriesIdUnifier(it) })

    private fun episode(base: File, path: String, height: Int) = File(base, path).apply {
        parentFile.mkdirs()
        writeText("x")
        infos[name] = VideoInfo("h264", height * 16 / 9, height, 5_000_000, 1500.0)
    }

    @Test
    fun `should find the same episode in the tmdb and the tvdb folder of a series`(@TempDir tempDir: Path) {
        val base = tempDir.toFile()
        val tmdb = episode(base, "Series-Shows/D/Dobi {tmdb-1}/Season 1/Dobi.S01E01.720p.mkv", 720)
        val tvdb = episode(base, "Series-Shows/D/Dobi {tvdb-9}/Season 1/Dobi.S01E01.1080p.mkv", 1080)
        val lookup = FakeLookup(mapOf("1" to "9"), mapOf("tmdb-1" to 2, "tvdb-9" to 2))

        val result = cleaner(lookup).processFilesFromDirectory(base.absolutePath, null, isTestRun = false)

        assertThat(result.groups.map { it.keep.file }).containsExactly(tvdb)
        assertThat(tmdb).doesNotExist()
    }

    @Test
    fun `should not compare the ids without a lookup`(@TempDir tempDir: Path) {
        val base = tempDir.toFile()
        val tmdb = episode(base, "Series-Shows/D/Dobi {tmdb-1}/Season 1/Dobi.S01E01.720p.mkv", 720)
        val tvdb = episode(base, "Series-Shows/D/Dobi {tvdb-9}/Season 1/Dobi.S01E01.1080p.mkv", 1080)

        val result = cleaner(null).processFilesFromDirectory(base.absolutePath, null, isTestRun = false)

        assertThat(result.groups).isEmpty()
        assertThat(tmdb).exists()
        assertThat(tvdb).exists()
    }

    @Test
    fun `should not unify a series whose seasons differ`(@TempDir tempDir: Path) {
        val base = tempDir.toFile()
        val tmdb = episode(base, "Series-Shows/D/Dobi {tmdb-1}/Season 1/Dobi.S01E01.720p.mkv", 720)
        episode(base, "Series-Shows/D/Dobi {tvdb-9}/Season 1/Dobi.S01E01.1080p.mkv", 1080)
        val lookup = FakeLookup(mapOf("1" to "9"), mapOf("tmdb-1" to 1, "tvdb-9" to 3))

        val result = cleaner(lookup).processFilesFromDirectory(base.absolutePath, null, isTestRun = false)

        assertThat(result.groups).isEmpty()
        assertThat(tmdb).exists()
    }

    @Test
    fun `should not unify the series TMDB splits into several`() {
        val lookup = FakeLookup(mapOf("1" to "9", "2" to "9"), mapOf("tmdb-1" to 1, "tmdb-2" to 1, "tvdb-9" to 1))

        assertThat(SeriesIdUnifier(lookup).tvdbIdsOf(listOf("tmdb-1", "tmdb-2"))).isEmpty()
    }

    @Test
    fun `should tell the tvdb id of a tmdb series`() {
        val lookup = FakeLookup(mapOf("1" to "9", "3" to "7"), mapOf("tmdb-1" to 2, "tvdb-9" to 2))

        assertThat(SeriesIdUnifier(lookup).tvdbIdsOf(listOf("tmdb-1", "tmdb-3", "tmdb-4"))).isEqualTo(mapOf("tmdb-1" to "tvdb-9"))
    }
}
