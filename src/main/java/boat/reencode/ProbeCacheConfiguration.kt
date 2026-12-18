package boat.reencode

import boat.core.BoatSettings
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration

/** The one [ProbeCache] of the re-encode analysis and the duplicate cleanup, in `CACHE_DIR`. */
@Configuration
class ProbeCacheConfiguration {

    @Bean
    fun probeCache(settings: BoatSettings): ProbeCache = ProbeCache(ProbeCache.file(settings.cacheDir))
}
