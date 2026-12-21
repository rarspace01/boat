package boat.subtitles

import boat.core.BoatSettings
import boat.core.HttpHelper
import boat.core.LoggerDelegate
import io.github.resilience4j.circuitbreaker.CircuitBreaker
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig
import io.github.resilience4j.core.IntervalFunction
import io.github.resilience4j.ratelimiter.RateLimiter
import io.github.resilience4j.ratelimiter.RateLimiterConfig
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.stereotype.Component
import java.time.Clock
import java.time.Duration
import java.util.Locale

/**
 * A subtitle service besides OpenSubtitles, asked for the languages OpenSubtitles has no hash match in. A hash provider
 * ([searchByHash]) knows subtitles by the hash of the file they were timed on (the one of OpenSubtitles,
 * [OpenSubtitlesHash]); an id provider ([searchById]) by the movie or episode, those were timed on another release and
 * are synced ([SubtitleSync]). Their matches carry [SubtitleMatch.provider] and the [SubtitleMatch.url] of the file:
 * there is no download step, the file is [fetch]ed as it is.
 */
interface SubtitleProvider {
    /** As kept in [SubtitleMatch.provider] and in the queue, never changed: "bsplayer". */
    val name: String

    /**
     * The hash matches ([SubtitleMatch.hashMatch]) in [languages] of the file of [size] bytes with the [hash]. A provider
     * may add subtitles which aren't hash matches (made for a file of the same size), those count as found by id.
     */
    fun searchByHash(hash: String, size: Long, languages: Collection<String>): SubtitleSearch = SubtitleSearch.Found(emptyList())

    /** The subtitles in [languages] of the movie or episode [query], of any release. */
    fun searchById(query: SubtitleQuery, languages: Collection<String>): SubtitleSearch = SubtitleSearch.Found(emptyList())

    /** The subtitle file at [url], which this provider found. */
    fun fetch(url: String): Fetched
}

/** What fetching a subtitle file gave. */
sealed interface Fetched {
    /** [fileName] if the provider tells it, for the format ("x.ass"). */
    class File(val bytes: ByteArray, val fileName: String? = null) : Fetched

    /** It isn't there anymore, or never was a subtitle (404, 410, an empty answer). */
    data object Gone : Fetched

    /** The provider wants a break (its daily limit, too many requests): none of its files is fetched for a while. */
    data class LimitReached(val reason: String) : Fetched

    /** No answer, or one which can't be read: maybe later. */
    data class Failed(val reason: String) : Fetched
}

/** How the providers talk to their services, a fake in the tests. */
internal interface ProviderTransport {
    fun get(url: String, headers: Map<String, String>): HttpHelper.PageResponse
    fun post(url: String, body: String, headers: Map<String, String>): HttpHelper.PageResponse
    /** The bytes of [url], null without an answer. */
    fun bytes(url: String, headers: Map<String, String>): HttpHelper.BinaryResponse?

    companion object {
        fun of(httpHelper: HttpHelper) = object : ProviderTransport {
            override fun get(url: String, headers: Map<String, String>) = httpHelper.getPageResponse(url, headers)
            override fun post(url: String, body: String, headers: Map<String, String>) = httpHelper.postPageResponse(url, body, headers)
            override fun bytes(url: String, headers: Map<String, String>) = runCatching { httpHelper.getBinary(url, headers = headers) }.getOrNull()
        }
    }
}

internal object SubtitleProviders {
    private val logger by LoggerDelegate()

    const val BSPLAYER = "bsplayer"
    const val SUBTIS = "subtis"
    const val SUBVAULT = "subvault"
    const val SUBDL = "subdl"

    /** All there are, the hash providers first: the order their subtitles are listed in. */
    val ALL = listOf(BSPLAYER, SUBTIS, SUBVAULT, SUBDL)

    /**
     * The providers named in `SUBTITLE_PROVIDERS` ("bsplayer,subvault", all if it isn't set, none for "none"), in the
     * order of [ALL]; an unknown name is logged and left out. SubDL needs an api key besides.
     */
    fun enabled(setting: String?): List<String> {
        val names = setting?.split(',', ' ')?.map { it.trim().lowercase() }?.filter { it.isNotEmpty() } ?: return ALL
        names.filter { it !in ALL && it != "none" }.forEach { logger.warn("SUBTITLE_PROVIDERS: there is no subtitle provider {}, it is left out", it) }
        return ALL.filter { it in names }
    }

    /** One request at a time, [perSecond] a second, waiting at most a minute for the turn. */
    fun rateLimiter(name: String, perSecond: Long): RateLimiter = RateLimiter.of(
        name,
        RateLimiterConfig.custom()
            .limitForPeriod(1)
            .limitRefreshPeriod(Duration.ofSeconds(1).dividedBy(perSecond))
            .timeoutDuration(Duration.ofMinutes(1))
            .build()
    )

    /** The first break of a provider which fails too often, twice as long each time it fails again after one. */
    val PROVIDER_BREAK: Duration = Duration.ofMinutes(10)
    private val LONGEST_BREAK: Duration = Duration.ofHours(8)

    /**
     * Leaves a provider out for a while once 3 of its last 5 searches failed (no answer within the timeout, an answer
     * which can't be read): each one costs a video its wait, and a provider which doesn't answer the address of boat at
     * all doesn't answer the next one either. After [PROVIDER_BREAK] one search is tried, its failure doubles the break
     * (up to [LONGEST_BREAK]), its answer ends it. Once in a while one fails, that leaves the breaker closed.
     */
    fun circuitBreaker(name: String, clock: Clock = Clock.systemUTC()): CircuitBreaker = CircuitBreaker.of(
        name,
        CircuitBreakerConfig.custom()
            .slidingWindow(5, 3, CircuitBreakerConfig.SlidingWindowType.COUNT_BASED)
            .failureRateThreshold(60f)
            .permittedNumberOfCallsInHalfOpenState(1)
            .waitIntervalFunctionInOpenState(IntervalFunction.ofExponentialBackoff(PROVIDER_BREAK, 2.0, LONGEST_BREAK))
            .clock(clock)
            .build()
    )

    /** "deu" for "de", the terminology code of ISO 639-2; null if Java knows none. */
    fun threeLetter(code: String): String? = runCatching { Locale.of(code).isO3Language }.getOrNull()?.takeIf { it.length == 3 }
}

/**
 * The [SubtitleProvider]s besides OpenSubtitles which `SUBTITLE_PROVIDERS` turns on (all if it isn't set; SubDL only
 * with `SUBDL_APIKEY`), one instance of each: the lookup and the downloads share their pace and their sessions.
 */
@Component
class OtherSubtitleProviders internal constructor(val all: List<SubtitleProvider>) {
    @Autowired
    constructor(settings: BoatSettings, httpHelper: HttpHelper) : this(
        SubtitleProviders.enabled(settings.subtitleProviders).mapNotNull { name ->
            when (name) {
                SubtitleProviders.BSPLAYER -> BsPlayerSubtitles(httpHelper)
                SubtitleProviders.SUBTIS -> SubtisSubtitles(httpHelper)
                SubtitleProviders.SUBVAULT -> SubvaultSubtitles(httpHelper)
                SubtitleProviders.SUBDL -> settings.subDlApiKey?.let { SubDlSubtitles(it, httpHelper) }
                else -> error("no subtitle provider $name")
            }
        }
    )

    /** The provider of that [SubtitleProvider.name], null if it isn't turned on. */
    fun named(name: String): SubtitleProvider? = all.firstOrNull { it.name == name }
}
