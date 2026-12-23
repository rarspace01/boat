package boat.reencode

import boat.core.BoatSettings
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.data.mongodb.core.MongoTemplate

/**
 * The one [ProbeCache] of the re-encode analysis and the duplicate cleanup, in MongoDB. It is saved when boat stops
 * as well (`docker stop`, an update of the container), a run which is stopped with it keeps what it read.
 */
@Configuration
class ProbeCacheConfiguration {

    @Bean(destroyMethod = "save")
    fun probeCache(template: MongoTemplate, settings: BoatSettings): ProbeCache =
        ProbeCache(ProbeCache.store(template), ProbeCache.file(settings.cacheDir))
}
