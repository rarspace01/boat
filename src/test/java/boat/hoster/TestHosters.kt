package boat.hoster

import boat.core.HttpHelper
import io.github.resilience4j.ratelimiter.RateLimiter
import io.github.resilience4j.ratelimiter.RateLimiterConfig
import java.time.Duration

/**
 * The hosters as the tests use them, with the real parsing but without the waits for the real ones: no turns of the
 * rate limiters (AllDebrid takes 8 requests a second) and no pauses before asking the hoster again.
 */
internal object TestHosters {

    /** As many requests as asked for, at once. */
    fun noRateLimit(name: String): RateLimiter = RateLimiter.of(
        name,
        RateLimiterConfig.custom().limitForPeriod(Int.MAX_VALUE).limitRefreshPeriod(Duration.ofSeconds(1)).timeoutDuration(Duration.ZERO).build(),
    )

    fun premiumize(httpHelper: HttpHelper) = Premiumize(httpHelper, pause = {})

    fun alldebrid(httpHelper: HttpHelper, apiKey: () -> String? = { "key" }) =
        Alldebrid(httpHelper, apiKey, delayedLinkPollMillis = 0, rateLimiter = noRateLimit("alldebrid-test"), pause = {})
}
