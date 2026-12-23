package boat.media

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

class MediaProxyServiceCacheFileTest {

    @Test
    fun shouldFindTheOldCacheFileInTheCacheDirElseInTheWorkingDirectory(@TempDir dir: File) {
        assertThat(MediaCache.file(null).name).startsWith("mediaProxyCache")
        assertThat(MediaCache.file(" ").parentFile).isNull()
        assertThat(MediaCache.file(dir.path)).isEqualTo(File(dir, "mediaProxyCache"))
        File(dir, "mediaProxyCache.json").writeText("{}")
        assertThat(MediaCache.file(dir.path)).isEqualTo(File(dir, "mediaProxyCache.json"))
    }
}
