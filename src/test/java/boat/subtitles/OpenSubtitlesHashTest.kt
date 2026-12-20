package boat.subtitles

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

internal class OpenSubtitlesHashTest {

    @Test
    fun `should hash a file like the reference implementation of OpenSubtitles`(@TempDir base: File) {
        // the value of the python implementation of the OpenSubtitles wiki for the same bytes
        val file = File(base, "video.mkv").apply { writeBytes(ByteArray(200_000) { i -> ((i * 31 + i / 7) % 256).toByte() }) }

        assertThat(OpenSubtitlesHash.of(file)).isEqualTo("de5b6c81061e89f8")
    }

    @Test
    fun `should not hash a file below 128 KiB`(@TempDir base: File) {
        assertThat(OpenSubtitlesHash.of(File(base, "small.mkv").apply { writeBytes(ByteArray(131_071)) })).isNull()
        assertThat(OpenSubtitlesHash.of(File(base, "zeros.mkv").apply { writeBytes(ByteArray(131_072)) })).isEqualTo("0000000000020000")
    }
}
