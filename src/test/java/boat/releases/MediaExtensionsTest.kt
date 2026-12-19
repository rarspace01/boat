package boat.releases

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

internal class MediaExtensionsTest {

    @Test
    fun shouldTellAVideoByItsExtension() {
        assertThat(MediaExtensions.isVideo("dir/Kolu.Pabi.S01E02.1080p.MKV")).isTrue()
        assertThat(MediaExtensions.isVideo("Kolu%20Pabi%20S01E02.mp4")).isTrue()
        assertThat(MediaExtensions.isVideo("Kolu.Pabi.S01E02.1080p.exe")).isFalse()
        assertThat(MediaExtensions.isVideo("no-extension")).isFalse()
    }

    @Test
    fun shouldTellFilesWithoutAVideo() {
        assertThat(MediaExtensions.hasNoVideo(listOf("setup.exe", "readme.txt"))).isTrue()
        assertThat(MediaExtensions.hasNoVideo(listOf("episode.mkv", "codec.exe"))).isFalse()
        // nothing listed tells nothing
        assertThat(MediaExtensions.hasNoVideo(emptyList())).isFalse()
    }
}
