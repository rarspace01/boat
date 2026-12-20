package boat.subtitles

import boat.core.BoatSettings
import boat.core.LoggerDelegate
import jakarta.annotation.PreDestroy
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.stereotype.Service
import java.io.File
import java.time.Duration
import java.time.Instant
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicInteger

/**
 * Looks the videos without subtitles up on OpenSubtitles by their hash ([OpenSubtitlesHash]), for the admin page of the
 * missing subtitles. Nothing is downloaded and nothing in the library changes: it only tells which videos have a
 * subtitle which was timed on that very file. One request at a time, paced below the limit of OpenSubtitles, on a thread
 * of its own and stoppable. What was found is kept in the [SubtitleLookupCache] (in `CACHE_DIR`), a video is only asked
 * for again when it changed or after a while.
 */
@Service
class SubtitleLookupService internal constructor(
    private val openSubtitles: OpenSubtitles,
    private val cache: SubtitleLookupCache,
    private val executor: Executor,
    private val pause: (Duration) -> Unit,
    private val clock: () -> Instant,
    private val hash: (File) -> String?,
) {
    @Autowired
    constructor(openSubtitles: OpenSubtitles, settings: BoatSettings) : this(
        openSubtitles,
        SubtitleLookupCache(SubtitleLookupCache.file(settings.cacheDir)),
        Executor { Thread.ofVirtual().start(it) },
        { Thread.sleep(it) },
        Instant::now,
        OpenSubtitlesHash::of,
    )

    sealed interface State {
        data object Idle : State

        class Running(val since: Instant, val total: Int, val languages: List<String>) : State {
            internal val doneCount = AtomicInteger()
            internal val fromCacheCount = AtomicInteger()
            internal val failedCount = AtomicInteger()
            val done: Int get() = doneCount.get()
            val fromCache: Int get() = fromCacheCount.get()
            val failed: Int get() = failedCount.get()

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
        ) : State
    }

    @Volatile
    private var currentState: State = State.Idle

    val state: State get() = currentState

    val isConfigured: Boolean get() = openSubtitles.isConfigured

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
    )

    private fun run(libraryFolder: File, videos: List<String>, running: State.Running): State {
        var failedInARow = 0
        for (relativePath in videos) {
            if (running.stopRequested) break
            val file = File(libraryFolder, relativePath)
            if (!file.isFile) { running.doneCount.incrementAndGet(); continue }
            val size = file.length()
            val modified = file.lastModified()
            if (cache.get(relativePath)?.isValid(size, modified, running.languages, clock()) == true) {
                running.fromCacheCount.incrementAndGet()
                running.doneCount.incrementAndGet()
                continue
            }
            // a file which can't be read on the mount often can the second time
            val hash = runCatching { hash(file) }.recoverCatching { hash(file) }.getOrElse { e ->
                logger.warn("the hash of {} can't be read: {}", relativePath, e.message)
                running.failedCount.incrementAndGet()
                running.doneCount.incrementAndGet()
                continue
            }
            if (hash == null) {
                // too small to be hashed, OpenSubtitles can't have it
                cache.put(relativePath, SubtitleLookupCache.Lookup(size, modified, null, running.languages, clock().toEpochMilli(), emptyList()))
                running.doneCount.incrementAndGet()
                continue
            }
            when (val search = search(hash, running)) {
                is SubtitleSearch.Found -> {
                    failedInARow = 0
                    cache.put(relativePath, SubtitleLookupCache.Lookup(size, modified, hash, running.languages, clock().toEpochMilli(), search.matches))
                }
                is SubtitleSearch.Refused -> return done(running, "OpenSubtitles refused the api key (HTTP ${search.status}), check OPENSUBTITLES_APIKEY")
                is SubtitleSearch.RateLimited -> return done(running, "OpenSubtitles refused more requests for now, try again later")
                is SubtitleSearch.Failed -> {
                    logger.warn("the subtitle lookup of {} failed: {}", relativePath, search.reason)
                    running.failedCount.incrementAndGet()
                    if (++failedInARow >= MAX_FAILED_IN_A_ROW) {
                        running.doneCount.incrementAndGet()
                        return done(running, "OpenSubtitles didn't answer $MAX_FAILED_IN_A_ROW times in a row (${search.reason}), try again later")
                    }
                }
            }
            running.doneCount.incrementAndGet()
            pause(REQUEST_INTERVAL)
        }
        logger.info("subtitle lookup: {} of {} videos, {} from the cache, {} failed{}",
            running.done, running.total, running.fromCache, running.failed, if (running.stopRequested) ", stopped" else "")
        return done(running, null)
    }

    /** A search, which is tried again a few times when OpenSubtitles asks to slow down. */
    private fun search(hash: String, running: State.Running): SubtitleSearch {
        var attempt = 0
        while (true) {
            val search = openSubtitles.searchByHash(hash, running.languages)
            if (search !is SubtitleSearch.RateLimited || attempt >= MAX_RETRIES || running.stopRequested) return search
            attempt++
            val wait = Duration.ofSeconds((search.retryAfterSeconds ?: (10L * attempt)).coerceIn(1, MAX_RETRY_WAIT_SECONDS))
            logger.info("OpenSubtitles asked to slow down, waiting {}s", wait.toSeconds())
            pause(wait)
        }
    }

    companion object {
        private val logger by LoggerDelegate()

        /** OpenSubtitles allows about 40 requests in 10 seconds, this stays well below. */
        internal val REQUEST_INTERVAL: Duration = Duration.ofMillis(500)
        private const val MAX_RETRIES = 3
        private const val MAX_RETRY_WAIT_SECONDS = 120L
        private const val MAX_FAILED_IN_A_ROW = 10
    }
}
