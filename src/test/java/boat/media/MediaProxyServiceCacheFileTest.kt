package boat.media

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.io.File

class MediaProxyServiceCacheFileTest {

    @Test
    fun shouldKeepTheCacheFileInTheWorkingDirectoryWithoutACacheDir() {
        assertThat(MediaCache.filePath(null)).isEqualTo("mediaProxyCache")
        assertThat(MediaCache.filePath(" ")).isEqualTo("mediaProxyCache")
    }

    @Test
    fun shouldPutTheCacheFileIntoTheCacheDir() {
        assertThat(MediaCache.filePath("data")).isEqualTo(File("data", "mediaProxyCache").path)
    }
}
