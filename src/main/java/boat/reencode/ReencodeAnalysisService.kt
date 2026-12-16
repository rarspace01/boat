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
 * The re-encode analysis of the admin panel: reads the header of every video of the series (and, if asked, the movies)
 * with ffprobe, so [ReencodeEstimate] can tell roughly how much re-encoding them would save. Nothing changes in the
 * library. It needs the library as a local folder (e.g. an rclone mount) and takes long, so it runs on its own thread,
 * one at a time, and can be stopped. What was read so far is shown while it runs. What ffprobe read is kept in the
 * [ProbeCache] (in `CACHE_DIR`), so the next run only reads the files which are new or changed.
 */
@Service
class ReencodeAnalysisService internal constructor(
    private val probe: StreamProbe,
    private val threads: () -> Int,
    private val cache: ProbeCache,
    private val executor: Executor,
) {
    @Autowired
    constructor(settings: BoatSettings) : this(
        FfprobeStreamProbe(),
        { settings.duplicateProbeThreads },
        ProbeCache(ProbeCache.file(settings.cacheDir)),
        Executor { Thread.ofVirtual().start(it) },
    )

    sealed interface State {
        data object Idle : State

        /** [files] fills while the videos are read, [total] is null while they are still listed. */
        class Running(val since: Instant, val includesMovies: Boolean) : State {
            val files = ConcurrentLinkedQueue<AnalysedFile>()
            internal val fromCacheCount = AtomicInteger()
            val fromCache: Int get() = fromCacheCount.get()

            @Volatile
            var total: Int? = null
                internal set

            @Volatile
            var stopRequested = false
                internal set
        }

        /** [stopped] if it was stopped before every file was read, [fromCache] files weren't read again. */
        class Analysed(
            val since: Instant,
            val finishedAt: Instant,
            val files: List<AnalysedFile>,
            val includesMovies: Boolean,
            val stopped: Boolean,
            val fromCache: Int,
        ) : State

        class Failed(val message: String) : State
    }

    @Volatile
    private var currentState: State = State.Idle

    val state: State get() = currentState

    /** Reads the videos below [libraryFolder], with [includeMovies] the movies as well. False if it is running. */
    @Synchronized
    fun analyse(libraryFolder: File, includeMovies: Boolean): Boolean {
        if (state is State.Running) return false
        val running = State.Running(Instant.now(), includeMovies)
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
        val folders = categories(running.includesMovies).map { File(libraryFolder, it) }.filter { it.isDirectory }
        check(folders.isNotEmpty()) { "no ${categories(running.includesMovies).joinToString(" or ")} folder in $libraryFolder" }
        val videos = folders.flatMap { folder ->
            folder.walk().onEnter { !running.stopRequested }
                .filter { it.isFile && it.extension.lowercase() in FileAttributes.videoExtensions }.toList()
        }.sortedBy { it.path.lowercase() }
        running.total = videos.size
        val prefix = libraryFolder.path.trimEnd('/') + "/"
        val pool = Executors.newFixedThreadPool(threads().coerceIn(1, 64))
        try {
            pool.invokeAll(videos.map { file ->
                java.util.concurrent.Callable {
                    if (!running.stopRequested) running.files += read(file, file.path.removePrefix(prefix), running)
                }
            })
        } finally {
            pool.shutdown()
        }
        val stopped = running.stopRequested
        // what was read is kept even if it was stopped, files which are gone only leave after a whole run
        if (!stopped) cache.retainOnly(categories(running.includesMovies), videos.map { it.path.removePrefix(prefix) }.toSet())
        cache.save()
        val files = running.files.sortedBy { it.relativePath.lowercase() }
        logger.info(
            "re-encode analysis: {} of {} videos, {} from the cache, {} unreadable{}",
            files.size, videos.size, running.fromCache, files.count { it.streams == null }, if (stopped) ", stopped" else ""
        )
        return State.Analysed(running.since, Instant.now(), files, running.includesMovies, stopped, running.fromCache)
    }

    private fun read(file: File, relativePath: String, running: State.Running): AnalysedFile {
        val size = file.length()
        val modified = file.lastModified()
        cache.get(relativePath, size, modified)?.let { streams ->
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

        internal fun categories(includeMovies: Boolean): List<String> =
            listOf(TorrentType.SERIES_SHOWS.type) + if (includeMovies) listOf(TorrentType.MOVIES.type) else emptyList()
    }
}
