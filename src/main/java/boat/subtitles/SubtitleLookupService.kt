package boat.subtitles

import boat.core.BoatSettings
import boat.core.LoggerDelegate
import boat.media.MediaProxyService
import boat.media.MediaType
import jakarta.annotation.PreDestroy
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.stereotype.Service
import java.io.File
import java.time.Instant
import java.util.concurrent.Executor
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
 * What was found is kept in the [SubtitleLookupCache] (in `CACHE_DIR`), a video is only asked for again when it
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
) {
    @Autowired
    constructor(openSubtitles: OpenSubtitles, settings: BoatSettings, mediaProxyService: MediaProxyService, providers: OtherSubtitleProviders) : this(
        openSubtitles,
        SubtitleLookupCache(SubtitleLookupCache.file(settings.cacheDir)),
        Executor { Thread.ofVirtual().start(it) },
        Instant::now,
        OpenSubtitlesHash::of,
        { relativePath -> SubtitleQueries.of(relativePath) { mediaProxyService.seriesImdbIdOf(it, MediaType.Series) } },
        WORKERS,
        providers.all,
    )

    private val providerNames = providers.map { it.name }

    sealed interface State {
        data object Idle : State

        class Running(val since: Instant, val total: Int, val languages: List<String>) : State {
            internal val doneCount = AtomicInteger()
            internal val fromCacheCount = AtomicInteger()
            internal val failedCount = AtomicInteger()
            val done: Int get() = doneCount.get()
            val fromCache: Int get() = fromCacheCount.get()
            val failed: Int get() = failedCount.get()

            /** The other providers which refused or asked for a break (a daily limit): not asked again in this run. */
            internal val resting: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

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

    /**
     * Looks the [videos] (paths below [libraryFolder]) up in [languages] (two letter codes). False if a lookup is
     * running, there is nothing to look up or no api key.
     */
    @Synchronized
    fun lookup(libraryFolder: File, videos: List<String>, languages: List<String>): Boolean {
        if (state is State.Running || videos.isEmpty() || languages.isEmpty() || !isConfigured) return false
        val running = State.Running(clock(), videos.size, languages)
        currentState = running
        executor.execute {
            currentState = try {
                run(libraryFolder, videos, running)
            } catch (e: Exception) {
                logger.error("the subtitle lookup failed", e)
                done(running, "the subtitle lookup failed: ${e.message}")
            } finally {
                cache.save()
            }
        }
        return true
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
        running.hashMillis, running.searchMillis,
    )

    private fun run(libraryFolder: File, videos: List<String>, running: State.Running): State {
        val next = AtomicInteger()
        val failedInARow = AtomicInteger()
        val problem = AtomicReference<String?>()
        // several videos at a time: one mostly waits for the mount (the hash) or for the answer of OpenSubtitles, the
        // requests of all of them still keep to the pace of OpenSubtitles
        val worker = {
            while (!running.stopRequested && problem.get() == null) {
                val index = next.getAndIncrement()
                if (index >= videos.size) break
                lookUp(libraryFolder, videos[index], running, failedInARow)?.let { problem.compareAndSet(null, it) }
                running.doneCount.incrementAndGet()
            }
        }
        if (workers <= 1) worker() else {
            val threads = (1..workers).map { Thread.ofVirtual().start(worker) }
            threads.forEach { it.join() }
        }
        problem.get()?.let { return done(running, it) }
        logger.info("subtitle lookup: {} of {} videos, {} from the cache, {} failed{}, hashing {} ms and OpenSubtitles {} ms on average",
            running.done, running.total, running.fromCache, running.failed, if (running.stopRequested) ", stopped" else "",
            running.hashMillis, running.searchMillis)
        return done(running, null)
    }

    /** Looks one video up. Why the whole lookup has to stop, if it has to. */
    private fun lookUp(libraryFolder: File, relativePath: String, running: State.Running, failedInARow: AtomicInteger): String? {
        val file = File(libraryFolder, relativePath)
        if (!file.isFile) return null
        val size = file.length()
        val modified = file.lastModified()
        if (cache.get(relativePath)?.isValid(size, modified, running.languages, clock(), providerNames) == true) {
            running.fromCacheCount.incrementAndGet()
            return null
        }
        val hashStart = System.nanoTime()
        // a file which can't be read on the mount often can the second time
        val hash = runCatching { hash(file) }.recoverCatching { hash(file) }.getOrElse { e ->
            logger.warn("the hash of {} can't be read: {}", relativePath, e.message)
            running.failedCount.incrementAndGet()
            return null
        }
        running.hashed(System.nanoTime() - hashStart)
        if (hash == null) {
            // too small to be hashed, nobody has it
            cache.put(relativePath, SubtitleLookupCache.Lookup(size, modified, null, running.languages, clock().toEpochMilli(), emptyList(), providers = providerNames))
            return null
        }
        val searchStart = System.nanoTime()
        val (search, answered) = search(relativePath, hash, size, running.languages, running.resting)
        running.searched(System.nanoTime() - searchStart)
        return when (search) {
            is SubtitleSearch.Found -> {
                failedInARow.set(0)
                cache.put(relativePath, SubtitleLookupCache.Lookup(size, modified, hash, running.languages, clock().toEpochMilli(), search.matches, providers = answered))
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

    /**
     * The hash matches in [languages], and for the languages without one the best subtitles of the movie or episode (by
     * its id, if the path tells it), with the names of the other providers which answered. OpenSubtitles first
     * ([searchOpenSubtitles]), its failure is one of the lookup (it is looked up again); then the [providers] for the
     * languages still without a hash match, a failure of one of them only leaves it out (it is asked again next time).
     * Without OpenSubtitles the lookup failed if none of them answered.
     */
    private fun search(
        relativePath: String, hash: String, size: Long, languages: List<String>, resting: MutableSet<String> = HashSet(),
    ): Pair<SubtitleSearch, List<String>> {
        val id = runCatching { query(relativePath) }.getOrNull()
        val fromOpenSubtitles = if (usesOpenSubtitles) searchOpenSubtitles(hash, id, languages) else SubtitleSearch.Found(emptyList())
        if (fromOpenSubtitles !is SubtitleSearch.Found) return fromOpenSubtitles to emptyList()
        val byHash = fromOpenSubtitles.matches.filter { it.hashMatch }.toMutableList()
        val byId = fromOpenSubtitles.matches.filter { !it.hashMatch }.toMutableList()
        fun missing() = languages.filter { language -> byHash.none { it.language == language } }
        // written by the providers asked at the same time
        val failed = java.util.concurrent.ConcurrentHashMap<String, String>()
        fun ask(provider: SubtitleProvider, search: () -> SubtitleSearch): List<SubtitleMatch> {
            if (failed.containsKey(provider.name)) return emptyList()
            if (provider.name in resting) return emptyList<SubtitleMatch>().also { failed[provider.name] = "it is resting until the next lookup" }
            fun rest(reason: String) {
                failed[provider.name] = reason
                if (resting.add(provider.name)) logger.warn("subtitle lookup: {} {}, it isn't asked again until the next lookup", provider.name, reason)
            }
            return when (val result = runCatching(search).getOrElse { SubtitleSearch.Failed(it.message ?: it.javaClass.simpleName) }) {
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
        val best = byId.filter { it.language in withoutHashMatch }.groupBy { it.language }.values
            .flatMap { SubtitleQueries.rankedById(it, relativePath.substringAfterLast('/')).take(MAX_ID_MATCHES) }
        return SubtitleSearch.Found(byHash + best) to providerNames.filter { !failed.containsKey(it) }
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
        /** The subtitles found by id kept per language, see [SubtitleQueries.rankedById]. */
        internal const val MAX_ID_MATCHES = 5
        /** Videos looked up at the same time. */
        internal const val WORKERS = 4
    }
}
