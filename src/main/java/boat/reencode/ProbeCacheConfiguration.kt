package boat.reencode

import boat.core.BoatSettings
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration

/**
 * The one [ProbeCache] of the re-encode analysis and the duplicate cleanup, in `CACHE_DIR`. It is saved when boat stops
 * as well (`docker stop`, an update of the container), a run which is stopped with it keeps what it read.
 */
@Configuration
class ProbeCacheConfiguration {

    @Bean(destroyMethod = "save")
    fun probeCache(settings: BoatSettings): ProbeCache = ProbeCache(ProbeCache.file(settings.cacheDir))
}
