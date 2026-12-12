package boat.info

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.io.File

class MediaProxyServiceCacheFileTest {

    @Test
    fun shouldKeepTheCacheFileInTheWorkingDirectoryWithoutACacheDir() {
        assertThat(MediaProxyService.cacheFilePath(null)).isEqualTo("mediaProxyCache")
        assertThat(MediaProxyService.cacheFilePath(" ")).isEqualTo("mediaProxyCache")
    }

    @Test
    fun shouldPutTheCacheFileIntoTheCacheDir() {
        assertThat(MediaProxyService.cacheFilePath("data")).isEqualTo(File("data", "mediaProxyCache").path)
    }
}
