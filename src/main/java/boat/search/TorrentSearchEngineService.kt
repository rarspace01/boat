package boat.search

import boat.core.Workers
import boat.core.HttpHelper
import boat.core.LoggerDelegate
import boat.core.Parallel
import boat.releases.SeasonRelease
import org.springframework.stereotype.Service
import java.time.Duration
import java.time.Instant
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.stream.Collectors

@Service
class TorrentSearchEngineService(
    final val httpHelper: HttpHelper,
    /** The hosters, for which of them have a torrent cached. */
    private val cacheStateLookup: CacheStateLookup,
    val torrentInfoService: TorrentInfoService,
    searchEngines: List<TorrentSearchEngine>,
    workers: Workers = Workers.SHARED,
    /** The torrents found to be fakes, they are left out. */
    private val fakeReleases: FakeReleases = FakeReleases.NONE,
) {

    companion object {
        private val logger by LoggerDelegate()

        /** The most results a search returns, after everything is filtered and sorted. */
        const val MAX_SEARCH_RESULTS = 100

        /** The engines search at once and some fetch the pages of their torrents in parallel (in the same pool). */
    }

    // one pool for all searches, the parallel streams of the engines run in it too instead of the small common pool
    private val searchPool = workers.searches

    /** A search waits no longer than this for an engine. */
    internal var engineDeadline: Duration = Duration.ofSeconds(8)

    /** The engines are components (`boat.torrent.searchEngines`), in the order of their names. */
    private val allSearchEngines: List<TorrentSearchEngine> = searchEngines.sortedBy { it.javaClass.simpleName }
    // replaced as a whole, so searches running at the same time keep a consistent list
    @Volatile
    private var activeSearchEngines: List<TorrentSearchEngine> = allSearchEngines

    /** How long the availability check of an active engine took. */
    data class ResponseTime(val engine: String, val millis: Long)

    class ResponseTimes(val measuredAt: Instant, val engines: List<ResponseTime>)

    @Volatile
    private var lastResponseTimes: ResponseTimes? = null

    /** The times of the last refresh, the slowest first, null before the first one. Gone after a restart. */
    val responseTimes: ResponseTimes?
        get() = lastResponseTimes

    fun refreshTorrentSearchEngines() {
        val millisByEngine = ConcurrentHashMap<TorrentSearchEngine, Long>()
        activeSearchEngines = searchPool.submit(Callable {
            allSearchEngines.parallelStream()
                .filter { torrentSearchEngine: TorrentSearchEngine ->
                    val start = System.nanoTime()
                    val isAvailable = runCatching { torrentSearchEngine.isAvailable() }.getOrDefault(false)
                    if (isAvailable) millisByEngine[torrentSearchEngine] = Duration.ofNanos(System.nanoTime() - start).toMillis()
                    isAvailable
                }
                .collect(Collectors.toList())
        }).get()
        lastResponseTimes = ResponseTimes(
            Instant.now(),
            millisByEngine.map { (engine, millis) -> ResponseTime(engine.javaClass.simpleName, millis) }
                .sortedByDescending { it.millis }
        )
    }


    fun getActiveSearchEngines(): List<TorrentSearchEngine> {
        return activeSearchEngines
    }

    val inActiveSearchEngines: List<TorrentSearchEngine>
        get() {
            val currentActiveSearchEngines = activeSearchEngines
            return allSearchEngines.filter { torrentSearchEngine: TorrentSearchEngine -> !currentActiveSearchEngines.contains(torrentSearchEngine) }
        }

    /** The inactive engines whose site refuses boat with a bot check. */
    val blockedSearchEngines: List<TorrentSearchEngine>
        get() = inActiveSearchEngines.filter { httpHelper.isBlockedByBotCheck(it.baseUrl) }

    /**
     * [imdbId] of the wanted movie or series, if known: some engines only search by it. [mediaYear] is its year, if
     * known: releases of another year come last, they are probably another title of the same name. It is not part of
     * the search, most releases of a series have no year in their name.
     */
    fun searchTorrents(searchString: String, imdbId: String? = null, mediaYear: Int? = null): List<SearchHit> =
        search(searchString, imdbId, mediaYear).torrents

    /**
     * The torrents of a search, [couldSearch] is false if the search said nothing: no engine was active, or none of them
     * found anything and none of them answers at all right now (the network or the sites are down). Nothing found is
     * only certain if an engine could be asked.
     */
    class SearchResult(val torrents: List<SearchHit>, val couldSearch: Boolean)

    /** Like [searchTorrents], it also tells whether the engines could be asked at all, see [SearchResult]. */
    fun search(searchString: String, imdbId: String? = null, mediaYear: Int? = null): SearchResult =
        searchOnly(searchString, imdbId, mediaYear) { true }

    /**
     * Like [search], with only the torrents which are [wanted] by their name and size. The others are left out before the
     * hosters and trackers are asked, and before the list is cut to [MAX_SEARCH_RESULTS]: the rating prefers a higher bitrate.
     */
    fun searchOnly(searchString: String, imdbId: String?, mediaYear: Int?, wanted: (SearchHit) -> Boolean): SearchResult {
        val activeSearchEngines: List<TorrentSearchEngine> = getActiveSearchEngines()
        if (activeSearchEngines.isEmpty()) {
            logger.warn("no active search engines for [{}]", searchString)
            return SearchResult(emptyList(), couldSearch = false)
        }
        val searches = activeSearchEngines.map { torrentSearchEngine: TorrentSearchEngine ->
            torrentSearchEngine to searchPool.submit(Callable {
                val start = Instant.now()
                // one failing search engine doesn't drop the results of the others
                val torrents = runCatching { torrentSearchEngine.searchTorrents(searchString, imdbId) }
                    .onFailure { logger.error("{} failed for [{}]", torrentSearchEngine, searchString, it) }
                    .getOrDefault(emptyList())
                logger.info("{} took {}ms", torrentSearchEngine, Instant.now().toEpochMilli() - start.toEpochMilli())
                torrents
            })
        }
        val combineResults = resultsWithinDeadline(searches, searchString)
        // the engines return an empty list when their site can't be reached, so nothing at all might be an outage
        if (combineResults.isEmpty() && !isAnyEngineAnswering(activeSearchEngines)) {
            logger.warn("no search engine answers, [{}] couldn't be searched", searchString)
            return SearchResult(emptyList(), couldSearch = false)
        }
        val candidates = withoutFakes(refreshCacheStateAndStats(withoutKnownFakes(cleanDuplicates(prepareCandidates(combineResults, searchString, mediaYear).filter(wanted)))))

        // the search engines return as many results as they have, only now the list is cut to what is shown
        return SearchResult(cutToTheBest(rankResults(candidates, searchString, mediaYear), searchString), couldSearch = true)
    }

    /**
     * The best [MAX_SEARCH_RESULTS] of the [ranked] torrents. In the search for a season or an episode ("Title S02") all
     * releases of it stay and the others only fill up the list: the rating puts the small ones last, but a series is
     * taken as small as possible, and many cached single episodes would push out its packs.
     */
    internal fun cutToTheBest(ranked: List<SearchHit>, searchString: String): List<SearchHit> {
        if (ranked.size <= MAX_SEARCH_RESULTS) return ranked
        val season = SeasonRelease.seasonOf(searchString)
        val episode = SeasonRelease.episodesOf(searchString).singleOrNull()
        val wanted = ranked.filter { hit ->
            if (episode != null) SeasonRelease.isEpisode(hit.releaseName, episode.first, episode.second)
            else season != null && SeasonRelease.isSeason(hit.releaseName, season)
        }.toSet()
        var others = MAX_SEARCH_RESULTS - wanted.size
        return ranked.filter { it in wanted || others-- > 0 }
    }

    /** Whether one of the [engines] answers right now ([TorrentSearchEngine.isAvailable]), each gets [engineDeadline]. */
    private fun isAnyEngineAnswering(engines: List<TorrentSearchEngine>): Boolean {
        val checks = engines.map { engine -> searchPool.submit(Callable { runCatching { engine.isAvailable() }.getOrDefault(false) }) }
        val end = System.nanoTime() + engineDeadline.toNanos()
        return try {
            checks.any { check ->
                try {
                    check.get(maxOf(0, end - System.nanoTime()), TimeUnit.NANOSECONDS)
                } catch (e: TimeoutException) {
                    false
                } catch (e: ExecutionException) {
                    false
                }
            }
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        } finally {
            checks.forEach { it.cancel(true) }
        }
    }

    /** The results of the engines which answered within [engineDeadline], the search doesn't wait for the others. */
    private fun resultsWithinDeadline(
        searches: List<Pair<TorrentSearchEngine, Future<List<SearchHit>>>>,
        searchString: String
    ): List<SearchHit> {
        val end = System.nanoTime() + engineDeadline.toNanos()
        return searches.flatMap { (torrentSearchEngine, search) ->
            try {
                search.get(maxOf(0, end - System.nanoTime()), TimeUnit.NANOSECONDS)
            } catch (e: TimeoutException) {
                logger.warn("{} didn't answer within {}s for [{}]", torrentSearchEngine, engineDeadline.toSeconds(), searchString)
                search.cancel(true)
                emptyList()
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                logger.error("Parallel search execution failed", e)
                emptyList()
            } catch (e: ExecutionException) {
                logger.error("{} failed for [{}]", torrentSearchEngine, searchString, e)
                emptyList()
            }
        }
    }

    /**
     * Drops what is never wanted (explicit content for this search, bad quality, no size or magnet) before the
     * lookups at the multifilehosters and trackers, and rates the rest (the better of two duplicates is kept).
     */
    internal fun prepareCandidates(torrents: List<SearchHit>, searchString: String, mediaYear: Int? = null): List<SearchHit> =
        torrents
            .filterNot { TorrentRating.isExplicitContent(it, searchString) }
            .filter { TorrentRating.isValidTorrent(it, searchString) }
            .map { TorrentRating.evaluateRating(it, searchString, mediaYear = mediaYear) }

    /**
     * Asks the trackers for the seeders of the torrents, cached ones too (their real numbers are kept, a hoster without
     * the cache needs them), then drops the dead ones, rates and sorts the rest (cached ones first, each group by rating). A cached torrent stays without
     * seeders, it can come from the hoster which has it (or wait in the queue until that one has traffic again).
     */
    internal fun rateResults(torrents: List<SearchHit>, searchString: String, mediaYear: Int? = null): List<SearchHit> =
        rankResults(torrentInfoService.refreshTorrentStats(torrents), searchString, mediaYear)

    /** Like [rateResults] for torrents which have their seeders and cache state already. */
    private fun rankResults(torrents: List<SearchHit>, searchString: String, mediaYear: Int?): List<SearchHit> {
        val episodes = TorrentRating.episodesOfSeasons(torrents)
        return torrents.filter { torrent: SearchHit -> torrent.seeder > 0 || torrent.cached.isNotEmpty() }
            .map { torrent: SearchHit ->
                TorrentRating.evaluateRating(torrent, searchString, torrent.cached.isNotEmpty() && cacheStateLookup.canTakeCached(torrent), mediaYear,
                    SeasonRelease.seasonOf(torrent.releaseName)?.let { episodes[it] })
            }
            .let { TorrentRating.bestFirst(it, mediaYear) }
    }

    /**
     * The cache state at the multifilehosters and the seeders from the tracker, both at the same time: they don't
     * depend on each other (one adds [SearchHit.cached], the other the seeders). A hoster which can't tell its cache
     * (down, an answer which isn't JSON) leaves the torrents as not cached, the search goes on without it.
     *
     * Returns copies of the torrents, in the same order, with both.
     */
    fun refreshCacheStateAndStats(torrents: List<SearchHit>): List<SearchHit> {
        val (cachedState, withStats) = Parallel.all(listOf(
            {
                runCatching { cacheStateLookup.getCachedStateOfTorrents(torrents) }
                    .onFailure { logger.warn("the cache state of {} torrents is unknown: {}", torrents.size, it.toString()) }
                    .getOrDefault(torrents)
            },
            { torrentInfoService.refreshTorrentStats(torrents) },
        ))
        if (cachedState.size != withStats.size) {
            logger.warn("the cache state of {} torrents doesn't match them, it is left out", torrents.size)
            return withStats
        }
        return withStats.zip(cachedState) { stats, cache -> stats.copy(cached = cache.cached, fileNames = cache.fileNames) }
    }

    /** Leaves out the torrents already known as fakes ([FakeReleases]), before the hosters and trackers are asked for them. */
    internal fun withoutKnownFakes(torrents: List<SearchHit>): List<SearchHit> {
        val fakes = runCatching { fakeReleases.fakesOf(torrents.mapNotNull { it.infoHash?.lowercase() }) }
            .onFailure { logger.warn("the known fakes are unknown, none is left out: {}", it.toString()) }
            .getOrDefault(emptySet())
        if (fakes.isEmpty()) return torrents
        val (known, others) = torrents.partition { it.infoHash?.lowercase() in fakes }
        logger.info("left out {} known fakes: {}", known.size, known.map { it.name })
        return others
    }

    /**
     * Leaves out the torrents whose files a hoster listed and which have no video ([SearchHit.hasNoVideo]), they are
     * kept as fakes so that they are left out at once the next time, also where no hoster has them cached.
     */
    internal fun withoutFakes(torrents: List<SearchHit>): List<SearchHit> {
        val (fakes, others) = torrents.partition { it.hasNoVideo }
        fakes.forEach { fake ->
            val infoHash = fake.infoHash ?: return@forEach
            runCatching { fakeReleases.markFake(infoHash, fake.releaseName, "no video in the files listed by ${fake.cached}: ${fake.fileNames}") }
                .onFailure { logger.warn("could not keep [{}] as a fake: {}", fake.name, it.toString()) }
        }
        return others
    }

    /** The better rated one of torrents with the same info hash, in the order of the first one. */
    fun cleanDuplicates(combineResults: List<SearchHit>): List<SearchHit> {
        val cleanedTorrents = LinkedHashMap<SearchHit, SearchHit>()
        combineResults.forEach { result ->
            val existingTorrent = cleanedTorrents[result]
            if (existingTorrent == null || existingTorrent.searchRating < result.searchRating) {
                cleanedTorrents[result] = result
            }
        }
        return cleanedTorrents.values.toList()
    }

}
