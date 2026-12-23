package boat.reencode

import boat.core.InMemoryCacheStore
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

internal class ProbeCacheTest {

    @Test
    fun `should keep a file written before the subtitles were read, without its subtitles`(@TempDir base: File) {
        val file = File(base, ProbeCache.FILE_NAME).apply {
            writeText("""{"version":2,"entries":{"Series-Shows/D/Dobi/Dobi.S01E01.mkv":{"size":1,"modified":2,""" +
                    """"streams":{"videoCodec":"h264","width":1920,"height":1080,"audio":[],"durationSeconds":60.0}}}}""")
        }

        val streams = ProbeCache(InMemoryCacheStore(), file).get("Series-Shows/D/Dobi/Dobi.S01E01.mkv", 1, 2)

        assertThat(streams?.videoCodec).isEqualTo("h264")
        // the duplicate cleanup still takes it, the subtitle check reads the file again
        assertThat(streams?.subtitles).isNull()
    }

    @Test
    fun `should keep the subtitles after a restart`() {
        val store = InMemoryCacheStore<ProbeCache.Entry>()
        val streams = MediaStreams("hevc", 1920, 1080, null, emptyList(), 60.0, subtitles = listOf(SubtitleStream("subrip", "eng", forced = true)))
        ProbeCache(store).apply { put("Movies/A/Abo (2001) {tmdb-1}.mkv", 1, 2, streams) }.save()

        assertThat(ProbeCache(store).get("Movies/A/Abo (2001) {tmdb-1}.mkv", 1, 2)).isEqualTo(streams)
    }
}
