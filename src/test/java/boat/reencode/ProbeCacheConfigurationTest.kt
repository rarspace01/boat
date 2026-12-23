package boat.reencode

import boat.app.InMemoryMongo
import boat.core.BoatSettings
import com.mongodb.client.MongoClients
import io.mockk.every
import io.mockk.mockk
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.springframework.context.annotation.AnnotationConfigApplicationContext
import org.springframework.data.mongodb.core.MongoTemplate
import java.io.File

internal class ProbeCacheConfigurationTest {

    @TempDir
    lateinit var cacheDir: File

    @Test
    fun shouldSaveTheProbeCacheWhenBoatStops() {
        val settings = mockk<BoatSettings> { every { cacheDir } returns this@ProbeCacheConfigurationTest.cacheDir.path }
        MongoClients.create(InMemoryMongo.uri).use { client ->
            val template = MongoTemplate(client, "boat-probe-cache-test")
            val context = AnnotationConfigApplicationContext()
            context.beanFactory.registerSingleton("boatSettings", settings)
            context.beanFactory.registerSingleton("mongoTemplate", template)
            context.register(ProbeCacheConfiguration::class.java)
            context.refresh()
            context.getBean(ProbeCache::class.java).put("Movies/A/Abo (2001) {tmdb-1}.mkv", 1, 2, MediaStreams("hevc", 1920, 1080, null, emptyList(), 60.0))
            assertThat(ProbeCache(ProbeCache.store(template)).size).isZero()

            context.close()

            assertThat(ProbeCache(ProbeCache.store(template)).get("Movies/A/Abo (2001) {tmdb-1}.mkv", 1, 2)?.videoCodec).isEqualTo("hevc")
        }
    }
}
