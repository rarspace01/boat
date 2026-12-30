package boat.rename

import boat.releases.QualityLevel
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

/** The duplicates decided by [SpaceSaving]: the smallest version which is good enough stays. */
internal class DuplicateCleanerSpaceSavingTest {

    @TempDir
    lateinit var base: File

    private val infos = mutableMapOf<String, VideoInfo>()

    private fun decide(rule: SpaceSaving? = SpaceSaving(), vararg files: File): DuplicateCleaner.DuplicateGroup {
        val cleaner = DuplicateCleaner({ ProbeResult.Read(infos.getValue(it.name)) }, probeThreads = 1, spaceSaving = rule)
        return cleaner.findDuplicates(files.toList()).also { assertThat(it.unsureGroups).isEmpty() }.groups.single()
    }

    private fun video(codec: String, height: Int, megabits: Double, languages: List<String?>? = null) = VideoInfo(
        codec, height * 16 / 9, height, (megabits * 1_000_000).toLong(), 2700.0, (megabits * 1_000_000).toLong(), languages,
    )

    private fun file(path: String, info: VideoInfo, bytes: Int) = File(base, path).apply {
        parentFile.mkdirs()
        writeBytes(ByteArray(bytes))
        infos[name] = info
    }

    private fun episode(tags: String, info: VideoInfo, bytes: Int) =
        file("Series-Shows/D/Dobi {tvdb-1}/Season 1/Dobi.S01E01.$tags.mkv", info, bytes)

    @Test
    fun `should keep the smallest good enough version and tell why the better one goes`() {
        val uhd = episode("2160p", video("hevc", 2160, 20.0), 2000)
        val large = episode("1080p.x264", video("h264", 1080, 10.0), 1000)
        val small = episode("1080p.x265", video("hevc", 1080, 4.0), 400)
        // smaller, but not good enough: its bitrate is too low for balanced
        val tiny = episode("1080p.tiny", video("hevc", 1080, 1.5), 150)

        val group = decide(SpaceSaving(), uhd, large, small, tiny)

        assertThat(group.keep.file).isEqualTo(small)
        assertThat(group.reasons.keys).containsExactlyInAnyOrder(uhd, large)
        assertThat(decide(null, uhd, large, small, tiny).keep.file).isEqualTo(uhd)
        assertThat(decide(SpaceSaving(level = QualityLevel.HIGH), uhd, large, small, tiny).keep.file).isEqualTo(large)
        assertThat(decide(SpaceSaving(minimumHeight = 2160), uhd, large, small, tiny).keep.file).isEqualTo(uhd)
    }

    @Test
    fun `should keep a version below small only at the level very small`() {
        val large = episode("1080p.h264", video("h264", 1080, 10.0), 3000)
        val small = episode("1080p.x265", video("hevc", 1080, 2.0), 670)
        val tiny = episode("1080p.tiny", video("hevc", 1080, 1.5), 500)

        assertThat(decide(SpaceSaving(level = QualityLevel.SMALL), large, small, tiny).keep.file).isEqualTo(large)
        assertThat(decide(SpaceSaving(level = QualityLevel.VERY_SMALL), large, small, tiny).keep.file).isEqualTo(small)
    }

    @Test
    fun `should keep the smallest at any quality, of about the same size the most efficient codec`() {
        val hugeAv1 = episode("1080p.av1.huge", video("av1", 1080, 10.0), 4000)
        val hevc = episode("1080p.x265", video("hevc", 1080, 1.0), 400)
        val av1 = episode("1080p.av1", video("av1", 1080, 1.1), 430)
        val largerAv1 = episode("1080p.av1.larger", video("av1", 1080, 1.1), 435)
        val h264 = episode("1080p.x264", video("h264", 1080, 1.0), 395)
        val low = episode("720p.av1", video("av1", 720, 0.3), 50)
        val rule = SpaceSaving(level = QualityLevel.ANY)

        val group = decide(rule, hugeAv1, hevc, av1, largerAv1, h264, low)

        assertThat(group.keep.file).isEqualTo(av1)
        assertThat(group.reasons[hugeAv1]).contains("smaller version")
        assertThat(decide(rule, hugeAv1, hevc).keep.file).isEqualTo(hevc)
        assertThat(decide(rule, hevc, h264).keep.file).isEqualTo(hevc)
        // the resolution still counts
        assertThat(decide(rule, h264, low).keep.file).isEqualTo(h264)
    }

    @Test
    fun `should keep the best quality if no version is good enough`() {
        val better = episode("1080p", video("hevc", 1080, 2.0), 200)
        val worse = episode("720p", video("hevc", 720, 1.0), 100)

        assertThat(decide(SpaceSaving(), better, worse).keep.file).isEqualTo(better)
    }

    @Test
    fun `should take the better one of versions of about the same size`() {
        val smallest = episode("1080p.x264", video("h264", 1080, 6.1), 610)
        val better = episode("1080p.x265", video("hevc", 1080, 6.5), 650)

        assertThat(decide(SpaceSaving(), smallest, better).keep.file).isEqualTo(better)
    }

    @Test
    fun `should decide the movies by it only if asked to`() {
        val large = file("Movies/O/Opave (2010) {tmdb-2}.1080p.x264.mkv", video("h264", 1080, 10.0), 1000)
        val small = file("Movies/O/Opave (2010) {tmdb-2}.1080p.x265.mkv", video("hevc", 1080, 4.0), 400)

        assertThat(decide(SpaceSaving(), large, small).keep.file).isEqualTo(large)
        assertThat(decide(SpaceSaving(includesMovies = true), large, small).keep.file).isEqualTo(small)
    }

    @Test
    fun `should never keep a small dubbed version instead of the original`() {
        val original = episode("1080p.x264", video("h264", 1080, 10.0), 1000)
        val dubbed = episode("1080p.x265.dub-de", video("hevc", 1080, 4.0), 400)

        assertThat(decide(SpaceSaving(), original, dubbed).keep.file).isEqualTo(original)
    }

    @Test
    fun `should warn if the kept version lacks a language of the sound`() {
        val both = episode("1080p.x264", video("h264", 1080, 10.0, listOf("eng", "ger")), 1000)
        val english = episode("1080p.x265", video("hevc", 1080, 4.0, listOf("en")), 400)

        assertThat(decide(SpaceSaving(), both, english).warning).endsWith(": de")
        assertThat(decide(null, both, english).warning).isNull()
    }

    @Test
    fun `should need the bitrate of the video for its picture and codec`() {
        val rule = SpaceSaving(minimumHeight = 720)
        assertThat(rule.neededBitrate(1920, 1080, "h264")).isEqualTo(6_000_000.0)
        assertThat(rule.neededBitrate(1920, 1080, "hevc")).isEqualTo(3_900_000.0)
        assertThat(rule.neededBitrate(3840, 2160, "hevc")).isBetween(11_000_000.0, 11_100_000.0)
        assertThat(rule.neededBitrate(1280, 720, "av1")).isBetween(1_600_000.0, 1_700_000.0)
        // the sound doesn't count
        assertThat(rule.isGoodEnough(VideoInfo("h264", 1920, 1080, 8_000_000, 100.0, videoBitrate = 4_000_000))).isFalse()
        assertThat(rule.isGoodEnough(VideoInfo("h264", 1920, 1080, null, 100.0))).isFalse()
        // the bitrate a cropped picture needs is lower
        assertThat(rule.isGoodEnough(VideoInfo("hevc", 1920, 800, 3_200_000, 100.0))).isTrue()
    }
}
