package boat.reencode

import boat.core.BoatSettings
import boat.core.LoggerDelegate
import boat.releases.TorrentType
import boat.rename.FileAttributes
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.stereotype.Service
import java.io.File
import java.time.Instant
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * The re-encode analysis of the admin panel: reads the header of every video of the series (and, if asked, the movies, or only them)
 * with ffprobe, so [ReencodeEstimate] can tell roughly how much re-encoding them would save. Nothing changes in the
 * library. It needs the library as a local folder (e.g. an rclone mount) and takes long, so it runs on its own thread,
 * one at a time, and can be stopped. What was read so far is shown while it runs. What ffprobe read is kept in the
 * [ProbeCache] (in MongoDB, shared with the duplicate cleanup), so the next run only reads the files which are new
 * or changed. The subtitle tracks and the subtitle files next to the videos are read along, for the check for videos
 * without subtitles ([MissingSubtitles]).
 */
@Service
class ReencodeAnalysisService internal constructor(
    private val probe: StreamProbe,
    private val threads: () -> Int,
    private val cache: ProbeCache,
    private val executor: Executor,
) {
    @Autowired
    constructor(settings: BoatSettings, cache: ProbeCache) : this(
        FfprobeStreamProbe(),
        { settings.duplicateProbeThreads },
        cache,
        Executor { Thread.ofVirtual().start(it) },
    )

    /**
     * Told after a whole run (not a stopped one) which videos there are: the library folder, the folders read in it and
     * the videos by their path below the library root. For the caches of others, set by them at the start.
     */
    @Volatile
    var onListed: (File, List<String>, Set<String>) -> Unit = { _, _, _ -> }

    sealed interface State {
        data object Idle : State

        /**
         * [files] fills while the videos are read, which starts with the first video found, not after the whole library
         * is listed. [found] counts the videos listed so far, [total] is null until the listing is done.
         */
        class Running(val since: Instant, val includesMovies: Boolean, val includesSeries: Boolean = true) : State {
            val files = ConcurrentLinkedQueue<AnalysedFile>()
            /** The subtitle files found so far, by their path below the library root. */
            val subtitleFiles = ConcurrentLinkedQueue<String>()
            internal val fromCacheCount = AtomicInteger()
            internal val foundCount = AtomicInteger()
            val fromCache: Int get() = fromCacheCount.get()
            val found: Int get() = foundCount.get()

            @Volatile
            var total: Int? = null
                internal set

            @Volatile
            var stopRequested = false
                internal set

            /** Files read by ffprobe (not from the cache) per second since the start, null before the first. */
            fun probeRate(now: Instant = Instant.now()): Double? {
                val probed = files.size - fromCache
                val seconds = java.time.Duration.between(since, now).toMillis() / 1000.0
                return if (probed > 0 && seconds > 0) probed / seconds else null
            }

            /** How long reading the rest takes at [probeRate], null while the videos are still listed. */
            fun remaining(now: Instant = Instant.now()): java.time.Duration? {
                val total = total ?: return null
                val rate = probeRate(now) ?: return null
                return java.time.Duration.ofSeconds(((total - files.size).coerceAtLeast(0) / rate).toLong())
            }
        }

        /** [stopped] if it was stopped before every file was read, [fromCache] files weren't read again. */
        class Analysed(
            val since: Instant,
            val finishedAt: Instant,
            val files: List<AnalysedFile>,
            val includesMovies: Boolean,
            val stopped: Boolean,
            val fromCache: Int,
            /** The subtitle files below the folders read, by their path below the library root. */
            val subtitleFiles: List<String> = emptyList(),
            val includesSeries: Boolean = true,
        ) : State {
            /** What was read, for the pages: they share the run, so it may be another part of the library than theirs. */
            val scopeText: String
                get() = when {
                    !includesSeries -> "only the movies"
                    includesMovies -> "movies included"
                    else -> "without the movies"
                }
        }

        class Failed(val message: String) : State
    }

    @Volatile
    private var currentState: State = State.Idle

    val state: State get() = currentState

    /** Reads the videos below [libraryFolder], with [includeMovies] the movies as well, without [includeSeries] only them. False if it is running. */
    @Synchronized
    fun analyse(libraryFolder: File, includeMovies: Boolean, includeSeries: Boolean = true): Boolean {
        require(includeMovies || includeSeries) { "nothing to read" }
        if (state is State.Running) return false
        val running = State.Running(Instant.now(), includeMovies, includeSeries)
        currentState = running
        executor.execute {
            currentState = try {
                run(libraryFolder, running)
            } catch (e: Exception) {
                logger.error("the re-encode analysis failed", e)
                State.Failed("the re-encode analysis failed: ${e.message}")
            }
        }
        return true
    }

    /** Stops the running analysis after the files being read, what was read is kept. False if none is running. */
    fun stop(): Boolean {
        val running = state as? State.Running ?: return false
        running.stopRequested = true
        return true
    }

    private fun run(libraryFolder: File, running: State.Running): State {
        val folders = categories(running.includesMovies, running.includesSeries).map { File(libraryFolder, it) }.filter { it.isDirectory }
        check(folders.isNotEmpty()) { "no ${categories(running.includesMovies, running.includesSeries).joinToString(" or ")} folder in $libraryFolder" }
        val prefix = libraryFolder.path.trimEnd('/') + "/"
        val listed = HashSet<String>()
        val pool = Executors.newFixedThreadPool(threads().coerceIn(1, 64))
        try {
            // each video is read as soon as it is found: listing a large library on a mount takes long by itself
            val reads = folders.flatMap { folder ->
                folder.walk().onEnter { !running.stopRequested }
                    .filter { it.isFile }
                    .filter { file ->
                        val extension = file.extension.lowercase()
                        if (extension in FileAttributes.subtitleExtensions) running.subtitleFiles += file.path.removePrefix(prefix)
                        extension in FileAttributes.videoExtensions
                    }
                    .map { file ->
                        val relativePath = file.path.removePrefix(prefix)
                        listed += relativePath
                        running.foundCount.incrementAndGet()
                        pool.submit { if (!running.stopRequested) running.files += read(file, relativePath, running) }
                    }.toList()
            }
            running.total = listed.size
            reads.forEach { it.get() }
        } finally {
            pool.shutdownNow()
        }
        val stopped = running.stopRequested
        // what was read is kept even if it was stopped, files which are gone only leave after a whole run
        if (!stopped) cache.retainOnly(categories(running.includesMovies, running.includesSeries), listed)
        cache.save()
        if (!stopped) runCatching { onListed(libraryFolder, categories(running.includesMovies, running.includesSeries), listed) }
            .onFailure { logger.warn("the videos which are gone can't be forgotten: {}", it.message) }
        val files = running.files.sortedBy { it.relativePath.lowercase() }
        logger.info(
            "re-encode analysis: {} of {} videos, {} from the cache, {} unreadable{}",
            files.size, listed.size, running.fromCache, files.count { it.streams == null }, if (stopped) ", stopped" else ""
        )
        val subtitleFiles = running.subtitleFiles.sortedBy { it.lowercase() }
        return State.Analysed(running.since, Instant.now(), files, running.includesMovies, stopped, running.fromCache, subtitleFiles, running.includesSeries)
    }

    private fun read(file: File, relativePath: String, running: State.Running): AnalysedFile {
        val size = file.length()
        val modified = file.lastModified()
        // kept before the subtitles were read: read again, once
        cache.get(relativePath, size, modified)?.takeIf { it.subtitles != null }?.let { streams ->
            running.fromCacheCount.incrementAndGet()
            return AnalysedFile(relativePath, size, streams)
        }
        // a file which can't be read on the mount often can the second time
        val result = probe.probe(file).let { first -> if (first is StreamProbeResult.Unreadable) probe.probe(file) else first }
        return when (result) {
            is StreamProbeResult.Read -> {
                cache.put(relativePath, size, modified, result.streams)
                AnalysedFile(relativePath, size, result.streams)
            }
            is StreamProbeResult.Unreadable -> AnalysedFile(relativePath, size, null, result.reason)
        }
    }

    companion object {
        private val logger by LoggerDelegate()

        internal fun categories(includeMovies: Boolean, includeSeries: Boolean): List<String> =
            listOfNotNull(TorrentType.SERIES_SHOWS.type.takeIf { includeSeries }, TorrentType.MOVIES.type.takeIf { includeMovies })
    }
}
