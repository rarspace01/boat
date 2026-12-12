package boat.rename

import boat.media.MediaItem
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

/**
 * The lookups of the duplicate cleaner which fail or don't apply (ids of the same series, names of the show, the
 * official runtime), files ffprobe can't read, and how versions are described and compared.
 */
internal class DuplicateCleanerLookupsTest {

    private val infos = mutableMapOf<String, ProbeResult>()
    private val probe = VideoProbe { file -> infos[file.name] ?: ProbeResult.Broken("no video") }

    private fun video(height: Int = 1080, codec: String? = "h264", seconds: Double? = 1500.0) =
        VideoInfo(codec, height * 16 / 9, height, 5_000_000, seconds)

    private fun file(base: File, path: String, info: VideoInfo? = video(), result: ProbeResult? = null) = File(base, path).apply {
        parentFile.mkdirs()
        writeText("x")
        infos[name] = result ?: info?.let { ProbeResult.Read(it) } ?: ProbeResult.Broken("no video")
    }

    private fun cleaner(
        runtimeLookup: RuntimeLookup? = null, showNames: ShowNames? = null, seriesIdUnifier: SeriesIdUnifier? = null,
    ) = DuplicateCleaner(probe, probeThreads = 1, runtimeLookup = runtimeLookup, showNames = showNames, seriesIdUnifier = seriesIdUnifier)

    @Test
    fun shouldCompareTheIdsAsTheyAreIfTheSameSeriesCannotBeLookedUp(@TempDir base: File) {
        val failing = object : SeriesIdLookup {
            override fun tvdbIdOf(tmdbId: String): String = throw IllegalStateException("offline")
            override fun tmdbSeries(tmdbId: String): MediaItem? = null
            override fun tvdbSeries(tvdbId: String): MediaItem? = null
        }
        file(base, "Series-Shows/K/Kolu Pabi {tmdb-1}/Season 1/Kolu Pabi.S01E01.720p.mkv", video(720))
        file(base, "Series-Shows/K/Kolu Pabi {tvdb-9}/Season 1/Kolu Pabi.S01E01.1080p.mkv")

        val result = cleaner(seriesIdUnifier = SeriesIdUnifier(failing)).findDuplicates(base.path)

        assertThat(result.groups).isEmpty()
        assertThat(result.unsureGroups).isEmpty()
    }

    @Test
    fun shouldNotDecideDifferentTitlesIfTheNamesOfTheShowCannotBeLookedUp(@TempDir base: File) {
        val show = "Series-Shows/K/Kolu Pabi {tvdb-5}/Season 1"
        file(base, "$show/Kolu Pabi.S01E01.720p.mkv", video(720, seconds = 1500.0))
        file(base, "$show/Wobe Lada.S01E01.1080p.mkv", video(seconds = 1400.0))

        val result = cleaner(showNames = { throw IllegalStateException("offline") }).findDuplicates(base.path)

        assertThat(result.unsureGroups.single().reason).startsWith("different titles")
    }

    @Test
    fun shouldNotLookUpTheRuntimeOfAPartOfAMovie(@TempDir base: File) {
        val asked = mutableListOf<String>()
        val lookup = RuntimeLookup { id, season, episode -> asked += "$id $season $episode"; null }
        file(base, "Movies/K/Kuvelo (2010) {tmdb-7} - pt1.720p.mkv", video(720, seconds = 3000.0))
        file(base, "Movies/K/Kuvelo (2010) {tmdb-7} - pt1.1080p.mkv", video(seconds = 3600.0))
        file(base, "Movies/T/Tabopi (2004) {tmdb-8}.720p.mkv", video(720, seconds = 3000.0))
        file(base, "Movies/T/Tabopi (2004) {tmdb-8}.1080p.mkv", video(seconds = 3600.0))

        val result = cleaner(runtimeLookup = lookup).findDuplicates(base.path)

        // the whole movie is looked up, it is not known: the lengths decide, they differ
        assertThat(asked).containsExactly("tmdb-8 null null")
        assertThat(result.unsureGroups.map { it.reason }).allMatch { it.startsWith("the versions are not equally long") }
    }

    @Test
    fun shouldTellWhichFileFfprobeCouldNotRead(@TempDir base: File) {
        val show = "Series-Shows/K/Kolu Pabi {tvdb-5}/Season 1"
        file(base, "$show/Kolu Pabi.S01E01.720p.mkv", video(720))
        val unreadable = file(base, "$show/Kolu Pabi.S01E01.1080p.mkv", result = ProbeResult.Failed("timeout after 60s"))
        val log = File(base, "duplicates.log")

        val result = cleaner().processFilesFromDirectory(base.path, log, isTestRun = true)

        assertThat(result.unsureGroups.single().reason).isEqualTo("ffprobe could not read 'Kolu Pabi.S01E01.1080p.mkv' (timeout after 60s)")
        // a file without a version is listed without what it is
        assertThat(log.readLines()).contains("  '${unreadable.path}'")
    }

    @Test
    fun shouldNotDecideAVersionWithoutALength(@TempDir base: File) {
        val show = "Series-Shows/K/Kolu Pabi {tvdb-5}/Season 1"
        file(base, "$show/Kolu Pabi.S01E01.720p.mkv", video(720))
        file(base, "$show/Kolu Pabi.S01E01.1080p.mkv", video(seconds = null))

        assertThat(cleaner(runtimeLookup = { _, _, _ -> 25.0 }).findDuplicates(base.path).unsureGroups.single().reason)
            .isEqualTo("the length of a version is not known")
    }

    @Test
    fun shouldFindNothingOutsideOfTheMoviesAndShowsOrWithoutAnId(@TempDir base: File) {
        file(base, "Other/Kuvelo (2010) {tmdb-7}.720p.mkv")
        file(base, "Other/Kuvelo (2010) {tmdb-7}.1080p.mkv")
        file(base, "Series-Shows/K/Kolu Pabi/Season 1/Kolu Pabi.S01E01.720p.mkv")
        file(base, "Series-Shows/K/Kolu Pabi/Season 1/Kolu Pabi.S01E01.1080p.mkv")
        file(base, "Series-Shows/K/Kolu Pabi {tvdb-5}/Extras/Kolu Pabi Making Of.mkv")
        file(base, "Series-Shows/K/Kolu Pabi {tvdb-5}/Extras/Kolu Pabi Making Of.1080p.mkv")

        val result = cleaner().findDuplicates(base.path)

        assertThat(result.groups).isEmpty()
        assertThat(result.unsureGroups).isEmpty()
    }

    @Test
    fun shouldDescribeAVersionOfWhichLittleIsKnown(@TempDir base: File) {
        val version = DuplicateCleaner.Version(File(base, "missing.mkv"), VideoInfo(null, null, null, null, null))

        assertThat(version.description()).isEqualTo("?, ?, ? Mbit/s, ?, 0.00 GB")
        assertThat(version.score(100, 20)).isZero
    }

    @Test
    fun shouldTakeAnOddPictureSizeAsItIs() {
        assertThat(DuplicateCleaner.resolutionClassOf(VideoInfo("h264", null, null, null, null))).isZero
        assertThat(DuplicateCleaner.resolutionClassOf(VideoInfo("h264", 160, 120, null, null))).isEqualTo(120)
        assertThat(DuplicateCleaner.resolutionClassOf(VideoInfo("h264", 1920, null, null, null))).isEqualTo(1080)
    }

    @Test
    fun shouldTellTheProbeStatisticsOfARunWithoutFiles() {
        val stats = DuplicateCleaner.ProbeStats(0, 0, 1, 0, emptyList())

        assertThat(stats.toString()).contains("0 files", "median 0 ms", "95% under 0 ms", "max 0 ms")
        assertThat(DuplicateCleaner.ProbeStats(3, 0, 1, 1000, listOf(30, 10, 20)).toString()).contains("avg 20 ms", "median 20 ms", "max 30 ms")
    }

    private fun group(key: String, official: Double?, vararg seconds: Double) = DuplicateCleaner.UnsureGroup(
        key, emptyList(), "the versions are not equally long",
        seconds.mapIndexed { index, length -> DuplicateCleaner.Version(File("/mock/$key-$index.mkv"), video(seconds = length)) }, official
    )

    @Test
    fun shouldOnlyMarkAnOddOneWhichIsClearlyFurtherOff() {
        assertThat(group("series {tvdb-5} S01E01", null, 1500.0, 1000.0).oddOneOut()).isNull()
        assertThat(group("series {tvdb-5} S01E01", 1500.0, 1500.0).oddOneOut()).isNull()
        // both are as far off
        assertThat(group("series {tvdb-5} S01E01", 1500.0, 1400.0, 1600.0).oddOneOut()).isNull()
        assertThat(group("series {tvdb-5} S01E01", 1500.0, 1500.0, 1000.0).oddOneOut()?.info?.durationSeconds).isEqualTo(1000.0)
    }

    @Test
    fun shouldMarkTheOddOnesOfMoviesAndOfOtherSeasons() {
        val movie = group("movie {tmdb-7} pt0", 6000.0, 6000.0, 1000.0)
        val otherMovie = group("movie {tmdb-8} pt0", 6000.0, 6000.0, 1000.0)
        val season1 = group("series {tvdb-5} S01E01", 1500.0, 1500.0, 1000.0)
        val season2 = group("series {tvdb-5} S02E01", 1500.0, 1500.0, 1000.0)

        val marked = DuplicateCleaner.UnsureGroup.markedOddOnes(listOf(movie, otherMovie, season1, season2))

        assertThat(marked.keys).containsExactlyInAnyOrder(movie, otherMovie, season1, season2)
    }
}
