package boat.subtitles

import boat.core.BoatSettings
import boat.core.LoggerDelegate
import boat.media.MediaProxyService
import boat.media.MediaType
import boat.reencode.ReencodeAnalysisService
import jakarta.annotation.PreDestroy
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.data.mongodb.core.MongoTemplate
import org.springframework.stereotype.Service
import java.io.File
import io.github.resilience4j.circuitbreaker.CircuitBreaker
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Looks the videos without subtitles up on OpenSubtitles by their hash ([OpenSubtitlesHash]), for the admin page of the
 * missing subtitles. Nothing is downloaded and nothing in the library changes: it only tells which videos have a
 * subtitle which was timed on that very file. For a language without one it searches by the id of the movie or episode
 * ([SubtitleQueries]): those subtitles were timed on another release and have to be synced ([SubtitleSync]).
 *
 * For the languages OpenSubtitles has no hash match in, the other [providers] are asked: those which know the hash
 * first ([SubtitleProvider.searchByHash]), then, for a language still without a hash match, those which know the movie
 * or episode ([SubtitleProvider.searchById]); the providers of each step at the same time. Without
 * `OPENSUBTITLES_APIKEY` only they are asked.
 *
 * Several videos at a time, the requests of each service paced by its client, on threads of their own and stoppable.
 * What was found is kept in the [SubtitleLookupCache] (in MongoDB), a video is only asked for again when it
 * changed or after a while.
 */
@Service
class SubtitleLookupService internal constructor(
    private val openSubtitles: OpenSubtitles,
    private val cache: SubtitleLookupCache,
    private val executor: Executor,
    private val clock: () -> Instant,
    private val hash: (File) -> String?,
    private val query: (String) -> SubtitleQuery? = { null },
    private val workers: Int = 1,
    private val providers: List<SubtitleProvider> = emptyList(),
    /** What a video boat wrote its language into was before ([SpokenLanguages.original]), by its hash now. */
    private val original: (File, String) -> SpokenLanguages.Original? = { _, _ -> null },
) {
    /** One for each of the [providers], kept from one lookup to the next, until the day ends ([breakersOfToday]). */
    private val breakers: Map<String, CircuitBreaker> = providers.associate { provider ->
        provider.name to SubtitleProviders.circuitBreaker(provider.name, object : Clock() {
            override fun getZone(): ZoneId = ZoneOffset.UTC
            override fun withZone(zone: ZoneId?): Clock = this
            override fun instant(): Instant = clock()
        })
    }

    private class ProviderFailed(reason: String) : Exception(reason, null, false, false)

    /** The day (UTC) the [breakers] were closed last. */
    @Volatile
    private var breakersDay: java.time.LocalDate? = null

    /**
     * The [breakers], all closed again at the first search of a day (UTC): the daily limits of the providers start
     * again then, and one which didn't answer yesterday is worth a try, however long its break would still be.
     */
    private fun breakersOfToday(): Map<String, CircuitBreaker> {
        val today = clock().atOffset(ZoneOffset.UTC).toLocalDate()
        if (breakersDay != today) synchronized(breakers) {
            if (breakersDay != today) {
                if (breakersDay != null) breakers.values.filter { it.state != CircuitBreaker.State.CLOSED }.forEach { breaker ->
                    logger.info("subtitle lookup: a new day, {} is asked again", breaker.name)
                }
                breakers.values.forEach { it.reset() }
                breakersDay = today
            }
        }
        return breakers
    }

    @Autowired
    constructor(openSubtitles: OpenSubtitles, settings: BoatSettings, mediaProxyService: MediaProxyService, providers: OtherSubtitleProviders, spokenLanguages: SpokenLanguages, analysis: ReencodeAnalysisService, template: MongoTemplate) : this(
        openSubtitles,
        SubtitleLookupCache(SubtitleLookupCache.store(template), SubtitleLookupCache.file(settings.cacheDir)),
        Executor { Thread.ofVirtual().start(it) },
        Instant::now,
        OpenSubtitlesHash::of,
        { relativePath -> SubtitleQueries.of(relativePath) { mediaProxyService.seriesImdbIdOf(it, MediaType.Series) } },
        WORKERS,
        providers.all,
        spokenLanguages::original,
    ) {
        spokenLanguages.onChanged = { before, sizeBefore, after, hash ->
            settings.rcloneDir?.let(::File)?.takeIf { before.startsWith(it) && after.startsWith(it) }?.let { root ->
                cache.follow(before.relativeTo(root).path, sizeBefore, after.relativeTo(root).path, after.length(), after.lastModified(), hash)
            }
        }
        // a video boat wrote while the library was listed isn't in the list, but it is there
        analysis.onListed = { root, categories, videos ->
            cache.retainOnly(categories, videos) { !File(root, it).exists() }
            cache.save()
        }
    }

    private val providerNames = providers.map { it.name }

    sealed interface State {
        data object Idle : State

        /** [sources] the names of the services asked, OpenSubtitles ([OPENSUBTITLES]) first. */
        class Running(val since: Instant, val total: Int, val languages: List<String>, val sources: List<String> = emptyList()) : State {
            internal val doneCount = AtomicInteger()
            internal val fromCacheCount = AtomicInteger()
            internal val failedCount = AtomicInteger()
            val done: Int get() = doneCount.get()
            val fromCache: Int get() = fromCacheCount.get()
            val failed: Int get() = failedCount.get()

            /**
             * The other providers which refused or asked for a break (a daily limit): not asked again in this run. One
             * which fails is left out by its circuit breaker instead ([SubtitleProviders.circuitBreaker]).
             */
            internal val resting: MutableSet<String> = ConcurrentHashMap.newKeySet()

            private val sourceNanos = ConcurrentHashMap<String, AtomicLong>()
            private val sourceSearches = ConcurrentHashMap<String, AtomicInteger>()

            internal fun asked(source: String, nanos: Long) {
                sourceNanos.computeIfAbsent(source) { AtomicLong() }.addAndGet(nanos)
                sourceSearches.computeIfAbsent(source) { AtomicInteger() }.incrementAndGet()
            }

            /** How long a search of each of the [sources] took on average (its turn included), those asked so far. */
            val sourceMillis: Map<String, Long> get() = sources.mapNotNull { source ->
                val searches = sourceSearches[source]?.get()?.takeIf { it > 0 } ?: return@mapNotNull null
                source to sourceNanos.getValue(source).get() / searches / 1_000_000
            }.toMap()

            private val hashNanos = AtomicLong()
            private val hashes = AtomicInteger()
            private val searchNanos = AtomicLong()
            private val searches = AtomicInteger()

            internal fun hashed(nanos: Long) { hashNanos.addAndGet(nanos); hashes.incrementAndGet() }
            internal fun searched(nanos: Long) { searchNanos.addAndGet(nanos); searches.incrementAndGet() }

            /** How long reading the hash of a video took on average, null before the first. */
            val hashMillis: Long? get() = hashes.get().takeIf { it > 0 }?.let { hashNanos.get() / it / 1_000_000 }

            /** How long the searches of a video took on average (waiting for their turn included), null before the first. */
            val searchMillis: Long? get() = searches.get().takeIf { it > 0 }?.let { searchNanos.get() / it / 1_000_000 }

            @Volatile
            var stopRequested = false
                internal set
        }

        /** [problem] if it ended early because OpenSubtitles can't be asked, [failed] videos got no answer. */
        class Done(
            val finishedAt: Instant,
            val total: Int,
            val done: Int,
            val fromCache: Int,
            val failed: Int,
            val languages: List<String>,
            val stopped: Boolean,
            val problem: String?,
            val hashMillis: Long? = null,
            val searchMillis: Long? = null,
            val sourceMillis: Map<String, Long> = emptyMap(),
        ) : State
    }

    @Volatile
    private var currentState: State = State.Idle

    val state: State get() = currentState

    /** Whether anything can be asked: OpenSubtitles with its api key, or one of the other providers. */
    val isConfigured: Boolean get() = openSubtitles.isConfigured || providers.isNotEmpty()

    /** Whether OpenSubtitles is asked, it needs `OPENSUBTITLES_APIKEY`. */
    val usesOpenSubtitles: Boolean get() = openSubtitles.isConfigured

    /** The other providers asked, by their [SubtitleProvider.name]. */
    val otherProviders: List<String> get() = providerNames

    /** What is known of the video at [relativePath] of [sizeBytes], null if it wasn't looked up (as it is now). */
    fun result(relativePath: String, sizeBytes: Long): SubtitleLookupCache.Lookup? = cache.get(relativePath)?.takeIf { it.size == sizeBytes }

    /** The hash of the [video] at [relativePath] if it was read before and the video is still the same, else null. */
    fun knownHash(relativePath: String, video: File): String? =
        cache.get(relativePath)?.takeIf { it.size == video.length() && it.modified == video.lastModified() }?.hash

    /**
     * Looks the [videos] (paths below [libraryFolder]) up in [languages] (two letter codes). False if a lookup is
     * running, there is nothing to look up or no api key.
     */
    fun lookup(libraryFolder: File, videos: List<String>, languages: List<String>): Boolean = lookup(libraryFolder, videos.associateWith { languages })

    /** Looks each of the [videos] up in the languages of its own. */
    @Synchronized
    fun lookup(libraryFolder: File, videos: Map<String, List<String>>): Boolean {
        val languages = videos.values.flatten().distinct()
        if (state is State.Running || languages.isEmpty() || !isConfigured) return false
        val running = State.Running(clock(), videos.size, languages, listOfNotNull(OPENSUBTITLES.takeIf { usesOpenSubtitles }) + providerNames)
        currentState = running
        executor.execute {
            currentState = try {
                run(libraryFolder, videos.toList(), running)
            } catch (e: Exception) {
                logger.error("the subtitle lookup failed", e)
                done(running, "the subtitle lookup failed: ${e.message}")
            } finally {
                cache.save()
            }
        }
        return true
    }

    /** Looks one video up at once, also while others are looked up. False if it got no answer. */
    fun lookupNow(libraryFolder: File, relativePath: String, languages: List<String>): Boolean {
        if (!isConfigured) return false
        val running = State.Running(clock(), 1, languages, listOfNotNull(OPENSUBTITLES.takeIf { usesOpenSubtitles }) + providerNames)
        lookUp(libraryFolder, relativePath, languages, running, AtomicInteger())
        cache.save()
        return result(relativePath, File(libraryFolder, relativePath).length())?.languages?.containsAll(languages) == true
    }

    /** Stops the running lookup after the video being looked up, what was found is kept. False if none is running. */
    fun stop(): Boolean {
        val running = state as? State.Running ?: return false
        running.stopRequested = true
        return true
    }

    @PreDestroy
    fun save() = cache.save()

    private fun done(running: State.Running, problem: String?) = State.Done(
        clock(), running.total, running.done, running.fromCache, running.failed, running.languages, running.stopRequested, problem,
        running.hashMillis, running.searchMillis, running.sourceMillis,
    )

    private fun run(libraryFolder: File, videos: List<Pair<String, List<String>>>, running: State.Running): State {
        val next = AtomicInteger()
        val failedInARow = AtomicInteger()
        val problem = AtomicReference<String?>()
        // several videos at a time: one mostly waits for the mount (the hash) or for the answer of OpenSubtitles, the
        // requests of all of them still keep to the pace of OpenSubtitles
        val worker = {
            while (!running.stopRequested && problem.get() == null) {
                val index = next.getAndIncrement()
                if (index >= videos.size) break
                val (relativePath, languages) = videos[index]
                lookUp(libraryFolder, relativePath, languages, running, failedInARow)?.let { problem.compareAndSet(null, it) }
                running.doneCount.incrementAndGet()
            }
        }
        if (workers <= 1) worker() else {
            val threads = (1..workers).map { Thread.ofVirtual().start(worker) }
            threads.forEach { it.join() }
        }
        problem.get()?.let { return done(running, it) }
        logger.info("subtitle lookup: {} of {} videos, {} from the cache, {} failed{}, hashing {} ms and asking {} ms a video on average, a search {}",
            running.done, running.total, running.fromCache, running.failed, if (running.stopRequested) ", stopped" else "",
            running.hashMillis, running.searchMillis, running.sourceMillis.entries.joinToString(", ") { "${it.key} ${it.value} ms" })
        return done(running, null)
    }

    /** Looks one video up. Why the whole lookup has to stop, if it has to. */
    private fun lookUp(libraryFolder: File, relativePath: String, languages: List<String>, running: State.Running, failedInARow: AtomicInteger): String? {
        val file = File(libraryFolder, relativePath)
        if (!file.isFile) return null
        val size = file.length()
        val modified = file.lastModified()
        val cached = cache.get(relativePath)
        if (cached?.isValid(size, modified, languages, clock(), providerNames) == true) {
            running.fromCacheCount.incrementAndGet()
            return null
        }
        // only the languages the cache doesn't tell, the others stay as they are in it
        val missing = languages.filterNot { cached?.isValid(size, modified, listOf(it), clock(), providerNames) == true }
        // of these the ones which only lack the answer of some providers: only they are asked
        val incomplete = missing.filter { cached?.isValid(size, modified, listOf(it), clock()) == true }
        fun keep(lookup: SubtitleLookupCache.Lookup) = cache.put(relativePath, cache.get(relativePath)?.let(lookup::with) ?: lookup)
        val hashStart = System.nanoTime()
        // a file which can't be read on the mount often can the second time
        val hash = knownHash(relativePath, file) ?: runCatching { hash(file) }.recoverCatching { hash(file) }.getOrElse { e ->
            logger.warn("the hash of {} can't be read: {}", relativePath, e.message)
            running.failedCount.incrementAndGet()
            return null
        }
        running.hashed(System.nanoTime() - hashStart)
        if (hash == null) {
            // too small to be hashed, nobody has it
            keep(SubtitleLookupCache.Lookup(size, modified, null, missing, clock().toEpochMilli(), emptyList(), providers = providerNames))
            return null
        }
        val searchStart = System.nanoTime()
        // the services know the video as it was released, not with the language boat wrote into it
        val released = original(file, hash) ?: SpokenLanguages.Original(hash, size)
        incomplete.groupBy { cached!!.unanswered(it, providerNames) }.forEach { (unanswered, wanted) ->
            askAgain(relativePath, released, wanted, unanswered, running)
        }
        val searched = missing - incomplete.toSet()
        if (searched.isEmpty()) {
            running.searched(System.nanoTime() - searchStart)
            return null
        }
        val (search, answered) = search(relativePath, released.hash, released.size, searched, running)
        running.searched(System.nanoTime() - searchStart)
        return when (search) {
            is SubtitleSearch.Found -> {
                failedInARow.set(0)
                keep(SubtitleLookupCache.Lookup(size, modified, hash, searched, clock().toEpochMilli(), search.matches, providers = answered))
                null
            }
            is SubtitleSearch.Refused -> "OpenSubtitles refused the api key (HTTP ${search.status}), check OPENSUBTITLES_APIKEY"
            is SubtitleSearch.RateLimited -> "OpenSubtitles refused more requests for now, try again later"
            is SubtitleSearch.Failed -> {
                logger.warn("the subtitle lookup of {} failed: {}", relativePath, search.reason)
                running.failedCount.incrementAndGet()
                if (failedInARow.incrementAndGet() >= MAX_FAILED_IN_A_ROW) {
                    "${if (usesOpenSubtitles) "OpenSubtitles" else "the subtitle providers"} didn't answer $MAX_FAILED_IN_A_ROW times in a row (${search.reason}), try again later"
                } else null
            }
        }
    }

    /** Asks only the [unanswered] providers for [languages], and adds what they have to what the cache tells of these. */
    private fun askAgain(relativePath: String, released: SpokenLanguages.Original, languages: List<String>, unanswered: List<String>, running: State.Running) {
        val known = cache.get(relativePath)?.matches.orEmpty().filter { it.language in languages }
        val (search, answered) = search(relativePath, released.hash, released.size, languages, running, providers.filter { it.name in unanswered }, known)
        if (search !is SubtitleSearch.Found || answered.isEmpty()) return
        cache.get(relativePath)?.let { cache.put(relativePath, it.completed(languages, search.matches, answered)) }
    }

    /**
     * The hash matches in [languages], and for the languages without one the best subtitles of the movie or episode (by
     * its id, if the path tells it), with the names of the other providers which answered. OpenSubtitles first
     * ([searchOpenSubtitles]), its failure is one of the lookup (it is looked up again); then the [providers] for the
     * languages still without a hash match, a failure of one of them only leaves it out (it is asked again next time).
     * Without OpenSubtitles the lookup failed if none of them answered. With what is [known] already OpenSubtitles isn't
     * asked, only the [providers].
     */
    private fun search(
        relativePath: String, hash: String, size: Long, languages: List<String>, running: State.Running,
        providers: List<SubtitleProvider> = this.providers, known: List<SubtitleMatch>? = null,
    ): Pair<SubtitleSearch, List<String>> {
        val id = runCatching { query(relativePath) }.getOrNull()
        val fromOpenSubtitles = if (known != null || !usesOpenSubtitles) SubtitleSearch.Found(known.orEmpty()) else {
            val start = System.nanoTime()
            searchOpenSubtitles(hash, id, languages).also { running.asked(OPENSUBTITLES, System.nanoTime() - start) }
        }
        if (fromOpenSubtitles !is SubtitleSearch.Found) return fromOpenSubtitles to emptyList()
        val byHash = fromOpenSubtitles.matches.filter { it.hashMatch }.toMutableList()
        val byId = fromOpenSubtitles.matches.filter { !it.hashMatch }.toMutableList()
        fun missing() = languages.filter { language -> byHash.none { it.language == language } }
        // written by the providers asked at the same time
        val failed = java.util.concurrent.ConcurrentHashMap<String, String>()
        fun ask(provider: SubtitleProvider, search: () -> SubtitleSearch): List<SubtitleMatch> {
            if (failed.containsKey(provider.name)) return emptyList()
            if (provider.name in running.resting) return emptyList<SubtitleMatch>().also { failed[provider.name] = "it is resting until the next lookup" }
            fun rest(reason: String) {
                failed[provider.name] = reason
                if (running.resting.add(provider.name)) logger.warn("subtitle lookup: {} {}, it isn't asked again until the next lookup", provider.name, reason)
            }
            // one which doesn't answer costs every video its timeout: its circuit breaker leaves it out for a while
            val breaker = breakersOfToday().getValue(provider.name)
            if (!breaker.tryAcquirePermission()) return emptyList<SubtitleMatch>().also { failed[provider.name] = "it is taking a break, it failed too often" }
            val start = System.nanoTime()
            val result = runCatching(search).getOrElse { SubtitleSearch.Failed(it.message ?: it.javaClass.simpleName) }
            val nanos = System.nanoTime() - start
            running.asked(provider.name, nanos)
            if (result is SubtitleSearch.Failed) {
                val before = breaker.state
                breaker.onError(nanos, TimeUnit.NANOSECONDS, ProviderFailed(result.reason))
                if (breaker.state == CircuitBreaker.State.OPEN && before != CircuitBreaker.State.OPEN) {
                    logger.warn("subtitle lookup: {} failed too often ({}), it takes a break of {} minutes and more each time it fails after one",
                        provider.name, result.reason, SubtitleProviders.PROVIDER_BREAK.toMinutes())
                }
            } else {
                // refusing or asking to slow down is an answer: the provider is there
                breaker.onSuccess(nanos, TimeUnit.NANOSECONDS)
            }
            return when (result) {
                is SubtitleSearch.Found -> result.matches
                is SubtitleSearch.Failed -> emptyList<SubtitleMatch>().also { failed[provider.name] = result.reason }
                is SubtitleSearch.RateLimited -> emptyList<SubtitleMatch>().also { rest("asked to slow down (a daily limit?)") }
                is SubtitleSearch.Refused -> emptyList<SubtitleMatch>().also { rest("refused (HTTP ${result.status}), a wrong api key or a daily limit") }
            }
        }
        // the hash first: a subtitle timed on this very file needs no syncing. The providers of a step are asked at
        // the same time, each for all that is still missing: one may ask for a language another has a hash match in
        missing().takeIf { it.isNotEmpty() }?.let { wanted ->
            val found = inParallel(providers) { provider -> ask(provider) { provider.searchByHash(hash, size, wanted) } }.flatten()
                .filter { it.language in wanted }
            byHash += found.filter { it.hashMatch }
            // made for a file of the same size: likely the same release, synced all the same
            byId += found.filter { !it.hashMatch }
        }
        // a language with enough candidates for syncing (from OpenSubtitles or the step by hash) isn't asked for again
        val needed = missing().filter { language -> byId.count { it.language == language } < MAX_ID_MATCHES }
        if (id != null && needed.isNotEmpty()) {
            byId += inParallel(providers) { provider -> ask(provider) { provider.searchById(id, needed) } }.flatten()
                .filter { !it.hashMatch && it.language in needed }
        }
        failed.forEach { (provider, reason) -> logger.info("subtitle lookup of {}: {} failed, it is asked again next time: {}", relativePath, provider, reason) }
        if (!usesOpenSubtitles && providers.isNotEmpty() && providers.all { failed.containsKey(it.name) }) {
            return SubtitleSearch.Failed(failed.values.first()) to emptyList()
        }
        val withoutHashMatch = missing().toSet()
        // a page of OpenSubtitles has up to 50, only the best few are candidates for syncing (and the cache stays small)
        // a provider which failed in its second step may give again what is known of its first
        val best = byId.distinctBy { it.provider to (it.fileId ?: it.url ?: it) }.filter { it.language in withoutHashMatch }.groupBy { it.language }.values
            .flatMap { SubtitleQueries.rankedById(it, relativePath.substringAfterLast('/')).take(MAX_ID_MATCHES) }
        return SubtitleSearch.Found(byHash + best) to providers.map { it.name }.filter { !failed.containsKey(it) }
    }

    /**
     * [block] of each of the [providers] at the same time, each on a virtual thread of its own (they mostly wait for an
     * answer, each provider keeps to its own pace), the results in the order of [providers].
     */
    private fun <T> inParallel(providers: List<SubtitleProvider>, block: (SubtitleProvider) -> T): List<T> {
        if (providers.size <= 1) return providers.map(block)
        val results = arrayOfNulls<Any?>(providers.size)
        providers.mapIndexed { index, provider -> Thread.ofVirtual().start { results[index] = block(provider) } }.forEach { it.join() }
        // join: each thread wrote its result before
        @Suppress("UNCHECKED_CAST")
        return results.toList() as List<T>
    }

    /**
     * The hash matches of OpenSubtitles in [languages] and the other subtitles of the movie or episode [id], both with
     * one request; only when the answer was cut (a movie with more than 50 subtitles) and a language has no hash match
     * is it asked for by the hash alone as well, the hash match may be among those cut.
     */
    private fun searchOpenSubtitles(hash: String, id: SubtitleQuery?, languages: List<String>): SubtitleSearch {
        if (id == null) return openSubtitles.searchByHash(hash, languages)
        val combined = when (val search = openSubtitles.searchByHashAndId(hash, id, languages)) {
            is SubtitleSearch.Found -> search
            else -> return search
        }
        var byHash = combined.matches.filter { it.hashMatch }
        fun missing() = languages.filter { language -> byHash.none { it.language == language } }
        if (!combined.complete && missing().isNotEmpty()) {
            when (val search = openSubtitles.searchByHash(hash, missing())) {
                is SubtitleSearch.Found -> {
                    val known = byHash.mapNotNull { it.fileId }.toSet()
                    byHash = byHash + search.matches.filter { it.fileId == null || it.fileId !in known }
                }
                else -> return search
            }
        }
        val known = byHash.mapNotNull { it.fileId }.toSet()
        return SubtitleSearch.Found(byHash + combined.matches.filter { !it.hashMatch && (it.fileId == null || it.fileId !in known) })
    }

    companion object {
        private val logger by LoggerDelegate()
        private const val MAX_FAILED_IN_A_ROW = 10
        /** The name OpenSubtitles has among the [State.Running.sources]. */
        const val OPENSUBTITLES = "opensubtitles"
        /** The subtitles found by id kept per language, see [SubtitleQueries.rankedById]. */
        internal const val MAX_ID_MATCHES = 5
        /** Videos looked up at the same time. */
        internal const val WORKERS = 4
    }
}
