package boat.rename

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.io.File

class JunkDetectorSkipTest {

    @Test
    fun `should skip archives, disc images, flash and audio files as no media`() {
        listOf("swf", "mp3", "rar", "7z", "zip", "iso", "ZIP", "z01", "z02", "Z10", "z100", "nsp", "xci", "xyz").forEach {
            assertThat(JunkDetector.getSkipReason(File("~/Movies/Some Movie (2020)/Some Movie.$it"))).describedAs(it).isEqualTo("no media file")
        }
    }

    @Test
    fun `should not skip videos and subtitles`() {
        listOf("mkv", "mp4", "avi", "srt", "MKV", "rmvb", "3gp", "mts", "wtv", "ogv", "m2ts", "mpe", "m2v", "nsv", "ty", "xvid").forEach {
            assertThat(JunkDetector.getSkipReason(File("~/Movies/Some Movie (2020)/Some Movie.$it"))).describedAs(it).isNull()
        }
    }

    @Test
    fun `should detect non media extensions case insensitive`() {
        assertThat(isNonMediaExtension("Swf")).isTrue()
        assertThat(isNonMediaExtension("Z05")).isTrue()
        assertThat(isNonMediaExtension("mkv")).isFalse()
        assertThat(isNonMediaExtension("")).isFalse()
    }
}
