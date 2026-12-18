package boat.reencode

import boat.core.BoatSettings
import io.mockk.every
import io.mockk.mockk
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.springframework.context.annotation.AnnotationConfigApplicationContext
import java.io.File

internal class ProbeCacheConfigurationTest {

    @TempDir
    lateinit var cacheDir: File

    @Test
    fun shouldSaveTheProbeCacheWhenBoatStops() {
        val settings = mockk<BoatSettings> { every { cacheDir } returns this@ProbeCacheConfigurationTest.cacheDir.path }
        val context = AnnotationConfigApplicationContext()
        context.beanFactory.registerSingleton("boatSettings", settings)
        context.register(ProbeCacheConfiguration::class.java)
        context.refresh()
        context.getBean(ProbeCache::class.java).put("Movies/A/Abo (2001) {tmdb-1}.mkv", 1, 2, MediaStreams("hevc", 1920, 1080, null, emptyList(), 60.0))
        assertThat(File(cacheDir, ProbeCache.FILE_NAME)).doesNotExist()

        context.close()

        assertThat(ProbeCache(File(cacheDir, ProbeCache.FILE_NAME)).get("Movies/A/Abo (2001) {tmdb-1}.mkv", 1, 2)?.videoCodec).isEqualTo("hevc")
    }
}
