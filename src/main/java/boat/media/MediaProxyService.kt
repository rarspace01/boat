package boat.media

import boat.core.Workers
import boat.core.Caches
import boat.core.ExpiringMap
import boat.core.BoatSettings
import boat.core.LoggerDelegate
import boat.core.Parallel
import boat.core.Parallel.await
import jakarta.annotation.PreDestroy
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.data.mongodb.core.MongoTemplate
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Service
import java.util.concurrent.TimeUnit
import java.time.LocalDate
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs

/**
 * The lookups of movies and series at TMDB and TVDB: searches (through the [MediaCache], ranked by [MediaRanking]),
 * titles by their id, and the details which are asked for separately (seasons, IMDb ids, theatrical years).
 */
@Service
class MediaProxyService(
    private val theMovieDataBaseService: TheMovieDataBaseService,
    private val theTVDBService: TheTVDBService,
    internal val mediaCache: MediaCache = MediaCache(),
    private val workers: Workers = Workers.SHARED,
) {
    @Autowired
    constructor(
        theMovieDataBaseService: TheMovieDataBaseService,
        theTVDBService: TheTVDBService,
        settings: BoatSettings,
        workers: Workers,
        template: MongoTemplate,
    ) : this(theMovieDataBaseService, theTVDBService, MediaCache(MediaCache.store(template), MediaCache.file(settings.cacheDir), settings), workers)

    companion object {
        private val REMOTE_MEDIA_ID_PATTERN = "\\{?(tmdb|tvdb)-(\\d+)}?".toRegex(RegexOption.IGNORE_CASE)
        private val TRAILING_YEAR_PATTERN = "^(.*\\S)\\s+\\(?((?:19|20)\\d{2})\\)?$".toRegex()
        private const val SAVE_INTERVAL_MINUTES = 10L
        const val REFRESH_ENTRIES_PER_SECOND = 10

        /**
         * The episodes (season to episode, no specials) of the series [remoteMediaId] (`{tvdb-123}` or `tmdb-123`) which
         * have aired by [today], null if the database doesn't know the series. The aired order of TVDB, which the
         * renaming follows: a TMDB series is looked up by its TVDB id, TMDB numbers the seasons of some series
         * differently. An episode without an air date is not out yet (TBA).
         */
        fun airedEpisodes(
            theMovieDataBaseService: TheMovieDataBaseService, theTVDBService: TheTVDBService, remoteMediaId: String, today: LocalDate,
        ): Set<Pair<Int, Int>>? =
            episodeTable(theMovieDataBaseService, theTVDBService, remoteMediaId)
                ?.filter { episode -> episode.aired?.let { !it.isAfter(today) } == true }
                ?.map { it.season to it.episode }?.toSet()
                ?.ifEmpty { null }

        /**
         * All episodes (no specials) of the series [remoteMediaId] which TVDB lists, aired or not, in the aired order of
         * TVDB (see [airedEpisodes]). Null if the database doesn't know the series.
         */
        fun episodeTable(
            theMovieDataBaseService: TheMovieDataBaseService, theTVDBService: TheTVDBService, remoteMediaId: String,
        ): List<TheTVDBService.EpisodeNumbers>? {
            val (provider, id) = REMOTE_MEDIA_ID_PATTERN.matchEntire(remoteMediaId.trim())?.destructured ?: return null
            val tvdbId = if (provider.lowercase() == "tvdb") id else theMovieDataBaseService.tvdbIdOfSeries(id) ?: return null
            return theTVDBService.episodeNumberTable(tvdbId).ifEmpty { null }
        }
    }

    /** The aired episodes of the series [remoteMediaId], see [Companion.airedEpisodes]. */
    fun airedEpisodes(remoteMediaId: String, today: LocalDate = LocalDate.now()): Set<Pair<Int, Int>>? =
        airedEpisodes(theMovieDataBaseService, theTVDBService, remoteMediaId, today)

    /** The lengths in minutes by episode of a [season] of the series [remoteMediaId], numbered like [airedEpisodes], empty if unknown. */
    fun episodeRuntimes(remoteMediaId: String, season: Int): Map<Int, Int> {
        val (provider, id) = REMOTE_MEDIA_ID_PATTERN.matchEntire(remoteMediaId.trim())?.destructured ?: return emptyMap()
        val tvdbId = if (provider.lowercase() == "tvdb") id else theMovieDataBaseService.tvdbIdOfSeries(id) ?: return emptyMap()
        return theTVDBService.episodeRuntimes(tvdbId, season)
    }

    /** All listed episodes of the series [remoteMediaId], aired or not, see [Companion.episodeTable]. */
    fun episodeTable(remoteMediaId: String): List<TheTVDBService.EpisodeNumbers>? =
        episodeTable(theMovieDataBaseService, theTVDBService, remoteMediaId)

    private val logger by LoggerDelegate()

    /** The time of the cache and of the details kept for a day, replaceable in tests. */
    internal var clock: () -> Long
        get() = mediaCache.clock
        set(value) {
            mediaCache.clock = value
        }

    /** How many lookups are cached, e.g. to tell that the cache was found. */
    val cachedEntries: Int get() = mediaCache.size

    fun cacheStatistics(): MediaCache.Statistics = mediaCache.statistics()

    /** How many searches weren't in the media cache since the start and asked TMDB/TVDB. */
    val onlineSearches: Int get() = mediaCache.fetches.get()

    /** Writes what changed in the cache. */
    fun saveCache() = mediaCache.save()

    /** Removes all cached media items, in memory and in MongoDB. Returns the number of removed cache entries. */
    fun clearCache(): Int = mediaCache.clear()

    /** Writes what changed in the cache, so a restart doesn't lose what was looked up. */
    @Scheduled(fixedDelay = SAVE_INTERVAL_MINUTES, initialDelay = SAVE_INTERVAL_MINUTES, timeUnit = TimeUnit.MINUTES)
    @PreDestroy
    fun saveCacheIfChanged() {
        mediaCache.save()
    }

    /**
     * Searches the services again for every cached search string and remote media id, so the cache keeps its keys but
     * gets current results. An entry keeps its results if the services find nothing for it anymore, so a transient API
     * failure doesn't wipe the cache. The entries are refreshed on [Workers.mediaLookups], starting at most
     * [entriesPerSecond] entries per second to stay within the API rate limits. Returns the number of updated cache entries.
     * Entries are also refreshed one by one when they are asked for after their ttl, this is for refreshing all of them.
     */
    fun refreshCache(entriesPerSecond: Int = REFRESH_ENTRIES_PER_SECOND): Int {
        val updatedEntries = AtomicInteger()
        val startIntervalNanos = TimeUnit.SECONDS.toNanos(1) / entriesPerSecond
        val nextStart = AtomicLong(System.nanoTime())
        // keys of a later version are kept as they are
        mediaCache.entries.entries.toList().mapNotNull { (text, cachedEntry) -> MediaCacheKey.parse(text)?.let { it to cachedEntry } }.map { (cacheKey, cachedEntry) ->
            workers.mediaLookups.submit {
                val waitNanos = nextStart.getAndAdd(startIntervalNanos) - System.nanoTime()
                if (waitNanos > 0) TimeUnit.NANOSECONDS.sleep(waitNanos)
                val refreshed = try {
                    fetchFor(cacheKey, cachedEntry.items)
                } catch (e: Exception) {
                    logger.warn("Failed to refresh media cache entry $cacheKey", e)
                    null
                }
                if (refreshed != null && refreshed.complete && refreshed.items.isNotEmpty()) {
                    if (refreshed.items != cachedEntry.items) updatedEntries.incrementAndGet()
                    mediaCache.put(cacheKey, refreshed.items)
                }
            }
        }.forEach { it.get() }
        return updatedEntries.get()
    }

    private fun fetchFor(key: MediaCacheKey, cachedResults: List<MediaItem>): FetchResult = when (key) {
        is MediaCacheKey.YearSearch -> fetchByYear(key.name, key.year, key.type)
        is MediaCacheKey.RemoteId -> {
            val cachedItem = cachedResults.firstOrNull()
            val item = fetchByRemoteMediaId(key.remoteMediaId, cachedItem?.title, cachedItem?.type)
            FetchResult(listOfNotNull(item), complete = item != null)
        }
        is MediaCacheKey.OriginalLanguage -> fetchOriginalLanguage(key.remoteMediaId, key.type)
        is MediaCacheKey.SearchWithYear -> fetch(key.name, key.year)
        is MediaCacheKey.SearchWithType -> fetch(key.name, key.type)
        is MediaCacheKey.Search -> fetch(key.name)
    }

    private fun distinctKey(item: MediaItem): String = item.title + item.year + item.type

    /** Two movies can have the same title and year, only their id tells them apart. For a series see [combine]. */
    private fun distinctKeyWithMovieId(item: MediaItem): String =
        item.id?.takeIf { item.type == MediaType.Movie } ?: distinctKey(item)

    fun search(name: String?): List<MediaItem> = rankedSearch(name).items

    /**
     * The ranked results of [search], incomplete if the services couldn't be asked. [forSelection] ranks them for a
     * user who picks one ([MediaRanking.rankForSelection]), not for a caller which takes the first one.
     */
    private fun rankedSearch(name: String?, forSelection: Boolean = false): FetchResult {
        if (name.isNullOrBlank()) return FetchResult(emptyList())
        val result = mediaCache.lookUp(MediaCacheKey.Search(name)) { fetch(name) }
        return FetchResult(rank(name, result.items, null, forSelection), result.complete)
    }

    private fun rank(name: String, items: List<MediaItem>, year: Int?, forSelection: Boolean): List<MediaItem> =
        if (forSelection) MediaRanking.rankForSelection(name, items, year)
        else MediaRanking.rankResults(name, items.distinctBy(::distinctKey), year)

    /**
     * The results of both, a series is kept once (same title and year), a movie by its id. For a series both know TVDB is preferred,
     * its seasons are like the releases name them (TMDB splits some series into two with their own seasons, TVDB has
     * one with all of them). The TVDB series takes the place of the TMDB one, so the order of the rest doesn't change.
     */
    private fun combine(tmdbResults: List<MediaItem>?, tvdbResults: List<MediaItem>?): FetchResult {
        val tvdbSeries = (tvdbResults ?: emptyList()).filter { it.type == MediaType.Series }.associateBy(::distinctKey)
        val items = (tmdbResults ?: emptyList()).map { item -> tvdbSeries[distinctKey(item)].takeIf { item.type == MediaType.Series } ?: item }
            .plus(tvdbResults ?: emptyList()).distinctBy(::distinctKeyWithMovieId)
        return FetchResult(items, complete = tmdbResults != null && tvdbResults != null)
    }

    private fun fetch(name: String): FetchResult =
        searchBoth({ theMovieDataBaseService.search(name) }, { theTVDBService.search(name) })

    /** Asks TMDB and TVDB at the same time and combines their results. */
    private fun searchBoth(tmdb: () -> List<MediaItem>?, tvdb: () -> List<MediaItem>?): FetchResult {
        val tvdbResults = Parallel.async(tvdb)
        return combine(tmdb(), tvdbResults.await())
    }

    /**
     * Searches user input like "Pevusizas 2025". TMDB and TVDB treat a year in the query as part of the title, so a
     * trailing year is also searched as release year of the name before it. The input as typed is still searched, for
     * titles like "Bubes Rutepe 2049". The results are ranked for a user who selects one of them.
     */
    fun searchWithTrailingYear(query: String?): List<MediaItem> {
        if (query.isNullOrBlank()) return emptyList()
        val match = TRAILING_YEAR_PATTERN.find(query.trim()) ?: return rankedSearch(query, forSelection = true).items
        val name = match.groupValues[1]
        val year = match.groupValues[2].toInt()
        val results = Parallel.all(
            listOf({ search(name, year, MediaType.Movie, forSelection = true) }, { search(name, year, MediaType.Series, forSelection = true) },
                { rankedSearch(query, forSelection = true).items })
        )
        return results.flatten().distinctBy(::distinctKeyWithMovieId)
    }

    /** The details asked for one by one, each kept for [Caches.MEDIA_DETAILS]. */
    private fun <V : Any> details() = ExpiringMap<String, V>(Caches.MEDIA_DETAILS) { clock() }

    private val seasonNames = details<Map<Int, String>>()

    /**
     * The names of the seasons of the series [remoteMediaId] (`{tvdb-123}`) by their number, empty if unknown. Only kept
     * in memory: they are asked for rarely, for the files whose title names a part of the show.
     */
    fun seasonNames(remoteMediaId: String): Map<Int, String> {
        val (provider, id) = REMOTE_MEDIA_ID_PATTERN.find(remoteMediaId.trim())?.destructured ?: return emptyMap()
        val key = "${provider.lowercase()}-$id"
        return seasonNames.get(key) {
            try {
                (if (provider.lowercase() == "tvdb") theTVDBService.seasonNames(id) else theMovieDataBaseService.seasonNames(id))
                    .takeIf { it.isNotEmpty() }
            } catch (e: Exception) {
                logger.warn("couldn't get the seasons of {}: {}", remoteMediaId, e.message)
                null
            }
        } ?: emptyMap()
    }

    /**
     * Resolves a remote media id like `{tmdb-27205}` or `{tvdb-81189}`. TMDB ids are only unique per
     * media type, so [mediaType] restricts the lookup if known. Otherwise, if both a movie and a series
     * match, [nameHint] (e.g. the torrent name) picks one, from the cache like from the databases.
     */
    fun findByRemoteMediaId(remoteMediaId: String?, nameHint: String? = null, mediaType: MediaType? = null): MediaItem? {
        if (remoteMediaId.isNullOrBlank()) return null
        val cached = mediaCache.itemsWithId(remoteMediaId)
            .filter { mediaType == null || it.type == mediaType }.distinctBy { it.type }
        if (cached.isNotEmpty()) return pickByName(cached, nameHint)
        val mediaItem = fetchByRemoteMediaId(remoteMediaId, nameHint, mediaType) ?: return null
        // only cache hits, so a transient API failure doesn't stick
        mediaCache.put(MediaCacheKey.RemoteId(remoteMediaId), listOf(mediaItem))
        return mediaItem
    }

    private fun fetchByRemoteMediaId(remoteMediaId: String, nameHint: String?, mediaType: MediaType?): MediaItem? {
        val match = REMOTE_MEDIA_ID_PATTERN.find(remoteMediaId.trim())
        if (match == null) {
            logger.warn("couldn't parse remote media id: $remoteMediaId")
            return null
        }
        val (provider, id) = match.destructured
        val mediaItem = when (provider.lowercase()) {
            "tvdb" -> theTVDBService.findById(id)
            else -> {
                val typesToQuery = mediaType?.let { listOf(it) } ?: listOf(MediaType.Movie, MediaType.Series)
                typesToQuery.mapNotNull { theMovieDataBaseService.findById(id, it) }.takeIf { it.isNotEmpty() }?.let { pickByName(it, nameHint) }
            }
        }
        if (mediaItem == null) {
            logger.warn("couldn't find media item with remote media id: $remoteMediaId")
        }
        return mediaItem
    }

    /** The one of the [candidates] (a movie and a series of the same TMDB id) [nameHint] names best, else the first. */
    private fun pickByName(candidates: List<MediaItem>, nameHint: String?): MediaItem =
        if (candidates.size > 1 && !nameHint.isNullOrBlank()) MediaRanking.rankResults(nameHint, candidates).firstOrNull() ?: candidates.first()
        else candidates.first()

    private val germanTitles = details<List<String>>()

    /** The German titles of the movie or series [remoteMediaId], as the German broadcasters call it. Empty if there are none or they couldn't be asked for. */
    fun germanTitles(remoteMediaId: String, mediaType: MediaType): List<String> {
        val (provider, id) = REMOTE_MEDIA_ID_PATTERN.matchEntire(remoteMediaId.trim())?.destructured ?: return emptyList()
        return germanTitles.get("${provider.lowercase()}-$id-$mediaType") {
            when {
                provider.lowercase() != "tvdb" -> theMovieDataBaseService.germanTitles(id, mediaType)
                mediaType == MediaType.Series -> theTVDBService.germanNames(id)
                else -> emptyList()
            }.takeIf { it.isNotEmpty() }
        } ?: emptyList()
    }

    private val episodeTitles = details<List<TheTVDBService.EpisodeTitle>>()

    /**
     * The episodes of the series [remoteMediaId] with their names in the aired order of TVDB (see [Companion.airedEpisodes]),
     * empty if they are unknown or couldn't be asked for.
     */
    fun episodeTitles(remoteMediaId: String): List<TheTVDBService.EpisodeTitle> {
        val (provider, id) = REMOTE_MEDIA_ID_PATTERN.matchEntire(remoteMediaId.trim())?.destructured ?: return emptyList()
        return episodeTitles.get("${provider.lowercase()}-$id") {
            val tvdbId = if (provider.lowercase() == "tvdb") id else theMovieDataBaseService.tvdbIdOfSeries(id)
            tvdbId?.let { theTVDBService.episodeTitles(it) }?.takeIf { it.isNotEmpty() }
        } ?: emptyList()
    }

    private val seriesNames = details<List<String>>()

    /**
     * The names the series [remoteMediaId] (`{tvdb-123}`) is known under: its title, original title and the aliases of
     * TVDB, or the alternative titles of TMDB. Empty if the series is unknown or the database couldn't be asked; only a
     * found series is kept, for a day.
     */
    fun seriesNames(remoteMediaId: String): List<String> {
        val (provider, id) = REMOTE_MEDIA_ID_PATTERN.find(remoteMediaId.trim())?.destructured ?: return emptyList()
        val key = "${provider.lowercase()}-$id"
        return seriesNames.get(key) {
            try {
                val names = if (provider.lowercase() == "tvdb") {
                    theTVDBService.findById(id)?.let { listOfNotNull(it.title, it.originalTitle) + it.aliases.orEmpty() }
                } else {
                    theMovieDataBaseService.findById(id, MediaType.Series)
                        ?.let { listOfNotNull(it.title, it.originalTitle) + theMovieDataBaseService.seriesAlternativeTitles(id) }
                }
                names?.filter { it.isNotBlank() }?.distinct()?.takeIf { it.isNotEmpty() }
            } catch (e: Exception) {
                logger.warn("couldn't get the names of {}: {}", remoteMediaId, e.message)
                null
            }
        } ?: emptyList()
    }

    private val imdbIds = details<String>()

    /**
     * The IMDb id of a series, for the search engines. Null for movies: the only engine using it (EZTV) has none. TVDB
     * ids are series and TheTVDB tells their IMDb id, often already with the search results. TMDB needs the [mediaType]
     * and a request of its own. Null if it can't be told.
     */
    fun seriesImdbIdOf(remoteMediaId: String?, mediaType: MediaType?): String? {
        if (mediaType == MediaType.Movie) return null
        val match = remoteMediaId?.let { REMOTE_MEDIA_ID_PATTERN.find(it.trim()) } ?: return null
        val (provider, id) = match.destructured
        val isTvdb = provider.lowercase() == "tvdb"
        if (isTvdb) {
            mediaCache.items()
                .firstOrNull { it.id == remoteMediaId && it.imdbId != null }?.let { return it.imdbId }
        }
        val cacheKey = "${provider.lowercase()}-$id"
        // a TMDB id is a movie or a series, without the type it can't be told
        if (!isTvdb && mediaType == null) return null
        return imdbIds.get(cacheKey) {
            try {
                when {
                    isTvdb -> theTVDBService.findById(id)?.imdbId
                    mediaType == MediaType.Series -> theMovieDataBaseService.imdbId(id)
                    else -> null
                }
            } catch (e: Exception) {
                logger.warn("Failed to look up the IMDb id of $remoteMediaId: ${e.message}")
                null
            }
        }
    }

    /**
     * The language the title [remoteMediaId] (`{tvdb-123}` in the name of its folder) was made in, a two letter code, for
     * a series that of all its episodes. From the cache, which keeps what is asked for here, else from its database. Null
     * if that doesn't know it or can't be asked.
     */
    fun originalLanguageOf(remoteMediaId: String, mediaType: MediaType): String? {
        val (provider, number) = REMOTE_MEDIA_ID_PATTERN.find(remoteMediaId.trim())?.destructured ?: return null
        val id = "{${provider.lowercase()}-$number}"
        // a search may have told it already
        mediaCache.itemsWithId(id).firstOrNull { it.type == mediaType && it.originalLanguage != null }?.let { return it.originalLanguage }
        return mediaCache.lookUp(MediaCacheKey.OriginalLanguage(id, mediaType)) { fetchOriginalLanguage(id, mediaType) }.items.firstOrNull()?.originalLanguage
    }

    /** The language in an item without an id, so nobody takes it for the title. */
    private fun fetchOriginalLanguage(remoteMediaId: String, mediaType: MediaType): FetchResult {
        val (provider, id) = REMOTE_MEDIA_ID_PATTERN.find(remoteMediaId)?.destructured ?: return FetchResult(emptyList(), complete = false)
        // a title without a language is an answer, too: it is only asked for again after a while
        var isAnswered = false
        val language = try {
            when {
                provider != "tvdb" -> theMovieDataBaseService.findById(id, mediaType)?.also { isAnswered = true }?.originalLanguage
                mediaType == MediaType.Movie -> theTVDBService.movieOriginalLanguage(id)
                else -> theTVDBService.findById(id)?.also { isAnswered = true }?.originalLanguage
            }
        } catch (e: Exception) {
            logger.warn("couldn't get the original language of {}: {}", remoteMediaId, e.message)
            null
        }
        val items = listOfNotNull(language?.let { MediaItem(remoteMediaId, type = mediaType).apply { originalLanguage = it } })
        return FetchResult(items, complete = isAnswered || items.isNotEmpty())
    }

    private val theatricalYears = details<List<Int>>()

    /**
     * The years of the premiere and theatrical releases of a TMDB movie which lie at most 3 years before TMDB's release
     * date of it (and not after), ascending: "Casablanca" is 1943 at TMDB but premiered in 1942, "The Evil Dead" is
     * 1983 but premiered in 1981. The release groups and IMDb name the premiere year. Empty for everything which is not
     * a TMDB movie or if the lookup fails; kept for a day.
     */
    fun theatricalYearsOf(mediaItem: MediaItem): List<Int> {
        val mainYear = mediaItem.year ?: return emptyList()
        return allTheatricalYearsOf(mediaItem).near(mainYear)
    }

    /**
     * True if a TMDB movie was in the theaters again in [year], years after its release, e.g. a restored or extended
     * cut. Release groups name such a release by the year of the re-release. False if the lookup fails.
     */
    fun isRereleasedIn(mediaItem: MediaItem, year: Int): Boolean {
        val mainYear = mediaItem.year ?: return false
        return year > mainYear && year in allTheatricalYearsOf(mediaItem)
    }

    /** The years of all premieres and theatrical releases of a TMDB movie, ascending, empty for everything else. */
    private fun allTheatricalYearsOf(mediaItem: MediaItem): List<Int> {
        if (mediaItem.type != MediaType.Movie) return emptyList()
        val remoteMediaId = mediaItem.id?.takeIf { it.isNotBlank() } ?: return emptyList()
        val (provider, id) = REMOTE_MEDIA_ID_PATTERN.find(remoteMediaId.trim())?.destructured ?: return emptyList()
        if (provider.lowercase() != "tmdb") return emptyList()
        val years = theatricalYears.get(id) {
            try {
                theMovieDataBaseService.movieTheatricalYears(id).takeIf { it.isNotEmpty() }
            } catch (e: Exception) {
                logger.warn("Failed to look up the release years of $remoteMediaId: ${e.message}")
                null
            }
        }
        return years.orEmpty()
    }

    /**
     * The other years a TMDB movie was in the theaters, at most 3 before or after its [MediaItem.year], the closest first
     * and the earlier of two. Releases may be named by one of them. Empty like [theatricalYearsOf].
     */
    fun otherYearsOf(mediaItem: MediaItem): List<Int> {
        val mainYear = mediaItem.year ?: return emptyList()
        return allTheatricalYearsOf(mediaItem).filter { it != mainYear && abs(it - mainYear) <= 3 }.sortedWith(compareBy({ abs(it - mainYear) }, { it }))
    }

    private fun List<Int>.near(mainYear: Int) = filter { it in (mainYear - 3)..mainYear }

    private val seasonCounts = details<Int>()

    /**
     * The number of seasons of a series. The searches don't tell it, the details of the series do (one request per
     * series, kept for a day). Null for everything which is not a series, without id or if the lookup fails.
     */
    fun seasonCountOf(mediaItem: MediaItem): Int? {
        if (mediaItem.type != MediaType.Series) return null
        mediaItem.seasonCount?.let { return it }
        val remoteMediaId = mediaItem.id?.takeIf { it.isNotBlank() } ?: return null
        val (provider, id) = REMOTE_MEDIA_ID_PATTERN.find(remoteMediaId.trim())?.destructured ?: return null
        return seasonCounts.get(remoteMediaId) {
            try {
                when (provider.lowercase()) {
                    "tvdb" -> theTVDBService.findById(id)?.seasonCount
                    else -> theMovieDataBaseService.findById(id, MediaType.Series)?.seasonCount
                }
            } catch (e: Exception) {
                logger.warn("Failed to look up the seasons of $remoteMediaId: ${e.message}")
                null
            }
        }
    }

    /**
     * The best result which is called [title] (or known under that name) and, with a [year], is from that year; the
     * year might be part of the title (e.g. "Space 1999"). Null otherwise: the first result of a search can be anything
     * which shares a word with the title, too little to download it unattended.
     */
    fun findExactMatch(title: String, year: Int?): MediaItem? = lookUpExactMatch(title, year).item

    /**
     * What [findExactMatch] found. [complete] is false if TMDB or TVDB couldn't be asked (and nothing was cached), then
     * a missing [item] doesn't mean there is no such title.
     */
    data class ExactMatch(val item: MediaItem?, val complete: Boolean = true)

    /** Like [findExactMatch], it also tells whether the services could be asked, see [ExactMatch]. */
    fun lookUpExactMatch(title: String, year: Int?): ExactMatch {
        if (year == null) {
            val results = rankedSearch(title)
            return ExactMatch(results.items.firstOrNull { MediaRanking.isCalled(it, title) }, results.complete)
        }
        val withYear = rankedSearch(title, year)
        withYear.items.firstOrNull { it.year == year && MediaRanking.isCalled(it, title) }?.let { return ExactMatch(it) }
        val yearInTitle = rankedSearch("$title $year")
        return ExactMatch(yearInTitle.items.firstOrNull { MediaRanking.isCalled(it, "$title $year") }, withYear.complete && yearInTitle.complete)
    }

    fun search(name: String?, year: Int): List<MediaItem> = rankedSearch(name, year).items

    private fun rankedSearch(name: String?, year: Int): FetchResult {
        if (name.isNullOrBlank()) return FetchResult(emptyList())
        val result = mediaCache.lookUp(MediaCacheKey.SearchWithYear(name, year)) { fetch(name, year) }
        return FetchResult(rank(name, result.items, year, forSelection = false), result.complete)
    }

    private fun fetch(name: String, year: Int): FetchResult =
        searchBoth({ theMovieDataBaseService.search(name, year) }, { theTVDBService.search(name, year) })

    fun search(name: String?, type: MediaType?): List<MediaItem> {
        if (name.isNullOrBlank()) return emptyList()
        val cacheKey = MediaCacheKey.SearchWithType(name, type)
        val results = mediaCache.lookUp(cacheKey) { fetch(name, type) }.items
        return rank(name, results, null, forSelection = false)
    }

    private fun fetch(name: String, type: MediaType?): FetchResult = when (type) {
        MediaType.Movie -> theMovieDataBaseService.search(name).let { tmdb ->
            FetchResult(tmdb?.filter { it.type == MediaType.Movie } ?: emptyList(), complete = tmdb != null)
        }
        MediaType.Series -> searchBoth({ theMovieDataBaseService.search(name)?.filter { it.type == MediaType.Series } }, { theTVDBService.search(name) })
        else -> fetch(name)
    }

    fun search(name: String?, year: Int, type: MediaType?): List<MediaItem> = search(name, year, type, forSelection = false)

    private fun search(name: String?, year: Int, type: MediaType?, forSelection: Boolean): List<MediaItem> {
        if (name.isNullOrBlank()) return emptyList()
        // typed TMDB searches filter by year, they don't share cache entries with the former search/multi results nor
        // with the former typed searches, which were cached after ranking and so missed titles like "Self/less"
        val cacheKey = MediaCacheKey.YearSearch(name, year, type)
        val results = mediaCache.lookUp(cacheKey) { fetchByYear(name, year, type) }.items
            .let { items -> if (forSelection) items else items.distinctBy(::distinctKey) }
        val ranked = rank(name, results, year, forSelection)
        // TMDB also finds movies by alternative titles ("I Spit on Your Grave" is "Dar of the Wzeki"), they come after the
        // ranked ones. Short names like "Daca" or "nde" match too many unrelated titles.
        val isDistinctiveName = name.count { it.isLetter() } >= 8
        return if (type == MediaType.Movie && isDistinctiveName) ranked + results.filter { it !in ranked } else ranked
    }

    private fun fetchByYear(name: String, year: Int, type: MediaType?): FetchResult = when (type) {
        MediaType.Movie -> theMovieDataBaseService.search(name, year, MediaType.Movie).let { FetchResult(it ?: emptyList(), complete = it != null) }
        MediaType.Series -> searchBoth({ theMovieDataBaseService.search(name, year, MediaType.Series) }, { theTVDBService.search(name, year) })
        else -> fetch(name, year)
    }
}
