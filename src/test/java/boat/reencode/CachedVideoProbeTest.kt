package boat.reencode

import boat.rename.ProbeResult
import boat.rename.VideoInfo
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

/** The duplicate cleanup reads the videos through the probe cache of the re-encode analysis. */
internal class CachedVideoProbeTest {

    @TempDir
    lateinit var library: File

    private val streams = MediaStreams("hevc", 1920, 1080, 3_000_000, emptyList(), 1500.0, videoStreamBitrate = null, containerBitrate = 3_400_000)
    private val probed = mutableListOf<String>()
    private var answer: StreamProbeResult = StreamProbeResult.Read(streams)
    private val cache = ProbeCache(null)
    private val probe by lazy { CachedVideoProbe({ file -> probed += file.name; answer }, cache, library) }

    private fun video(path: String) = File(library, path).apply {
        parentFile.mkdirs()
        writeText(path)
    }

    @Test
    fun shouldReadAVideoOnlyOnceWhileItIsTheSameFile() {
        val video = video("Series-Shows/A/Abo {tvdb-1}/Season 1/Abo.S01E01.mkv")

        val first = probe.probe(video)
        val second = probe.probe(video)

        // the bitrate of the whole file if the stream tells none, like ffprobe for the duplicates always read it
        assertThat(first).isEqualTo(ProbeResult.Read(VideoInfo("hevc", 1920, 1080, 3_400_000, 1500.0, 3_000_000, emptyList())))
        assertThat(second).isEqualTo(first)
        assertThat(probed).hasSize(1)
        assertThat(cache.get("Series-Shows/A/Abo {tvdb-1}/Season 1/Abo.S01E01.mkv", video.length(), video.lastModified())).isEqualTo(streams)

        // replaced by another file
        video.writeText("another, longer content")
        probe.probe(video)
        assertThat(probed).hasSize(2)
    }

    @Test
    fun shouldTakeWhatTheReencodeAnalysisRead() {
        val video = video("Movies/A/Abo (2001) {tmdb-1}.mkv")
        cache.put("Movies/A/Abo (2001) {tmdb-1}.mkv", video.length(), video.lastModified(), streams.copy(videoStreamBitrate = 2_900_000))

        assertThat(probe.probe(video)).isEqualTo(ProbeResult.Read(VideoInfo("hevc", 1920, 1080, 2_900_000, 1500.0, 3_000_000, emptyList())))
        assertThat(probed).isEmpty()
    }

    @Test
    fun shouldKeepOnlyWhatWasRead() {
        val video = video("Movies/A/Abo (2001) {tmdb-1}.mkv")

        answer = StreamProbeResult.Unreadable("Invalid data found when processing input", broken = true)
        assertThat(probe.probe(video)).isEqualTo(ProbeResult.Broken("Invalid data found when processing input"))
        answer = StreamProbeResult.Unreadable("timeout after 60s")
        assertThat(probe.probe(video)).isEqualTo(ProbeResult.Failed("timeout after 60s"))

        assertThat(cache.size).isZero()
        assertThat(probed).hasSize(2)
    }

    @Test
    fun shouldReadAVideoOutsideTheLibraryWithoutTheCache() {
        val outside = File(library.parentFile, "elsewhere-${library.name}.mkv").apply { writeText("x"); deleteOnExit() }

        probe.probe(outside)
        probe.probe(outside)

        assertThat(probed).hasSize(2)
        assertThat(cache.size).isZero()
    }
}
