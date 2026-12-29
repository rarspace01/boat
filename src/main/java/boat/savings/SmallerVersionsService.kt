package boat.savings

import boat.core.BoatSettings
import boat.core.LoggerDelegate
import boat.library.CloudFileService
import boat.media.TheMovieDataBaseService
import boat.media.TheTVDBService
import boat.releases.TorrentType
import boat.rename.LibraryVideoProbes
import boat.rename.OnlineRuntimeLookup
import boat.rename.ProbeResult
import boat.rename.RuntimeLookup
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.stereotype.Service
import java.io.File
import java.time.Duration
import java.time.Instant
import java.util.PriorityQueue
import java.util.concurrent.Callable
import java.util.concurrent.Executor
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * Looks for smaller versions of what the library has, in batches: a library has tens of thousands of files, and one
 * search takes some seconds. The listing alone tells the largest movies and seasons, ffprobe only reads these, and what
 * could save the most is searched first. What was checked is kept ([SavingsStore]), so the next run goes on behind it.
 * One run at a time on a thread of its own, nothing is downloaded or changed. It needs the library as a local folder.
 */
@Service
class SmallerVersionsService internal constructor(
    private val store: SavingsStore,
    private val releases: SmallerReleases,
    private val listing: (String) -> List<CloudFileService.RemoteFile>?,
    private val probes: LibraryVideoProbes,
    private val runtimes: RuntimeLookup,
    private val threads: () -> Int,
    private val executor: Executor,
    private val pause: (Duration) -> Unit = { Thread.sleep(it) },
) {
    @Autowired
    constructor(
        store: SavingsStore, releases: SmallerReleases, cloudFileService: CloudFileService, probes: LibraryVideoProbes,
        theMovieDataBaseService: TheMovieDataBaseService, theTVDBService: TheTVDBService, settings: BoatSettings,
    ) : this(
        store, releases, cloudFileService::listFilesWithSizeRecursively, probes, OnlineRuntimeLookup(theMovieDataBaseService, theTVDBService),
        { settings.duplicateProbeThreads }, Executor { Thread.ofVirtual().start(it) },
    )

    sealed interface State {
        data object Idle : State

        class Running(val since: Instant, val options: SavingsOptions) : State {
            internal val searchCount = AtomicInteger()
            val searches: Int get() = searchCount.get()

            /** How many entries were read with ffprobe or found in its cache. */
            @Volatile
            var examined = 0
                internal set

            /** What it does right now. */
            @Volatile
            var step = "listing the library"
                internal set

            @Volatile
            var stopRequested = false
                internal set
        }

        /** [open] entries are not checked yet, the largest has [largestOpenBytes]. [problem] is why it ended early. */
        class Done(
            val finishedAt: Instant, val options: SavingsOptions, val searches: Int, val examined: Int, val open: Int, val largestOpenBytes: Long,
            val problem: String? = null,
        ) : State

        class Failed(val message: String) : State
    }

    @Volatile
    private var currentState: State = State.Idle
    val state: State get() = currentState

    /** The options of the running or the last run, the defaults after a restart. */
    val lastOptions: SavingsOptions
        get() = when (val state = state) {
            is State.Running -> state.options
            is State.Done -> state.options
            else -> SavingsOptions()
        }

    /** What has suggestions, also what was downloaded or hidden, the ones which save the most first. */
    fun found(): List<SavingsRecord> = store.all().filter { it.suggestions.isNotEmpty() }.sortedByDescending { it.savedBytes }

    /** Checks the next entries of the [library]. False if it is running. */
    @Synchronized
    fun start(library: File, options: SavingsOptions): Boolean {
        require(options.movies || options.series) { "nothing to look at" }
        if (state is State.Running) return false
        val running = State.Running(Instant.now(), options)
        currentState = running
        executor.execute {
            currentState = try {
                run(library, running)
            } catch (e: Exception) {
                logger.error("the search for smaller versions failed", e)
                State.Failed("the search for smaller versions failed: ${e.message}")
            }
        }
        return true
    }

    /** Stops the run after the title it is at. */
    fun stop() {
        (state as? State.Running)?.stopRequested = true
    }

    /** [videos] is empty if too little can be saved, or if ffprobe gave no answer ([isUnread]): that says nothing about the files. */
    private class Examined(val entry: LibraryEntry, val videos: List<ExaminedVideo>, val potential: Long, val isUnread: Boolean)

    private fun run(library: File, running: State.Running): State {
        val options = running.options
        val entries = entriesOf(library, options)
        val open = withoutChecked(entries, options)
        logger.info("smaller versions: {} movies and seasons, {} of them not checked yet", entries.size, open.size)
        val pool = Executors.newFixedThreadPool(threads().coerceIn(1, 64))
        val candidates = PriorityQueue<Examined>(compareByDescending { it.potential })
        val checked = HashSet<String>()
        var next = 0
        var failed = 0
        var unread = 0
        var problem: String? = null
        try {
            while (!running.stopRequested && running.searches < options.searches) {
                // the size is the most an entry can save: a larger one which wasn't read yet could save more. Not too many ahead, for the first results
                var ahead = 0
                while (next < open.size && !running.stopRequested &&
                    (candidates.isEmpty() || (ahead < READ_AHEAD && candidates.peek().potential < open[next].sizeBytes))
                ) {
                    val entry = open[next++]
                    running.step = "reading ${nameOf(entry)}"
                    val examined = examine(library, entry, options, pool)
                    running.examined++
                    if (candidates.isNotEmpty()) ahead++
                    unread = if (examined.isUnread) unread + 1 else 0
                    if (unread >= MAX_UNREAD) break
                    if (examined.videos.isNotEmpty()) candidates += examined
                    else if (!examined.isUnread) {
                        keep(entry, emptyList(), emptyList(), options)
                        checked += entry.id
                    }
                }
                if (unread >= MAX_UNREAD) {
                    problem = "ffprobe can't read the videos right now: is it installed and the library mounted?"
                    break
                }
                val best = candidates.poll() ?: break
                running.step = "searching ${nameOf(best.entry)}"
                val videos = withOfficialRuntime(best)
                val suggestions = releases.of(best.entry, videos, options) {
                    if (running.searchCount.getAndIncrement() > 0) pause(PAUSE_BETWEEN_SEARCHES)
                }
                if (suggestions == null) {
                    // not kept, so the next run tries it again
                    if (++failed >= MAX_FAILED_SEARCHES) {
                        problem = "The search engines or TMDB/TVDB don't answer right now, try again later."
                        break
                    }
                    continue
                }
                failed = 0
                keep(best.entry, videos, suggestions, options)
                checked += best.entry.id
            }
        } finally {
            pool.shutdownNow()
            probes.save()
        }
        val left = open.filter { it.id !in checked }
        logger.info("smaller versions: {} searches, {} entries read, {} not checked yet", running.searches, running.examined, left.size)
        return State.Done(Instant.now(), options, running.searches, running.examined, left.size, left.firstOrNull()?.sizeBytes ?: 0, problem)
    }

    private fun entriesOf(library: File, options: SavingsOptions): List<LibraryEntry> {
        val files = foldersOf(options).filter { File(library, it).isDirectory }.flatMap { folder ->
            val listed = listing(File(library, folder).path) ?: error("$folder can't be listed")
            listed.map { CloudFileService.RemoteFile("$folder/${it.path}", it.size) }
        }
        return LibraryEntries.of(files)
    }

    /**
     * The [entries] which weren't checked lately with these options and aren't hidden. What was found for files which
     * changed or are gone is forgotten, but not what was downloaded: while both versions are there the entry is gone, and
     * if the cleanup keeps the old one, the same release would be suggested as if it was new.
     */
    @Synchronized
    private fun withoutChecked(entries: List<LibraryEntry>, options: SavingsOptions): List<LibraryEntry> {
        val sizes = entries.associate { it.id to it.sizeBytes }
        val folders = foldersOf(options)
        val (hidden, others) = store.all().filter { record -> folders.any { record.folder.startsWith("$it/") } }.partition { it.hidden }
        val (current, outdated) = others.partition { sizes[it.id] == it.sizeBytes }
        val (downloaded, forgotten) = outdated.partition { it.requested.isNotEmpty() }
        if (forgotten.isNotEmpty()) store.delete(forgotten.map { it.id })
        // without a size it never counts as checked
        downloaded.filter { it.sizeBytes != 0L }.forEach { store.save(it.copy(sizeBytes = 0, suggestions = emptyList())) }
        val since = Instant.now().minus(CHECK_AGAIN_AFTER)
        val checked = current.filter { it.optionsKey == options.key && it.checkedAt.isAfter(since) }.map { it.id }.toSet() + hidden.map { it.id }
        return entries.filter { it.id !in checked }
    }

    private fun foldersOf(options: SavingsOptions) =
        listOfNotNull(TorrentType.MOVIES.type.takeIf { options.movies }, TorrentType.SERIES_SHOWS.type.takeIf { options.series })

    /** The videos of the [entry] which are looked at: large enough, and worth it. A file ffprobe can't read is left out. */
    private fun examine(library: File, entry: LibraryEntry, options: SavingsOptions, pool: ExecutorService): Examined {
        val probe = probes.forLibrary(library)
        val results = entry.videos.map { video -> video to pool.submit(Callable { probe.probe(File(library, video.path)) }) }
            .map { (video, result) -> video to result.get() }
        val videos = results.mapNotNull { (video, result) -> (result as? ProbeResult.Read)?.let { ExaminedVideo(video, it.info) } }
            .filter { it.resolutionClass >= options.fromHeight && it.seconds > 0 }
            .filter { options.isWorthIt(it.video.sizeBytes, options.smallestBytes(it.seconds)) }
        val potential = videos.sumOf { it.video.sizeBytes - options.smallestBytes(it.seconds) }
        return Examined(entry, videos, potential, isUnread = videos.isEmpty() && results.any { (_, result) -> result is ProbeResult.Failed })
    }

    private fun withOfficialRuntime(examined: Examined): List<ExaminedVideo> = examined.videos.map { video ->
        val id = examined.entry.mediaId.trim('{', '}')
        val minutes = if (video.video.episodes.isEmpty()) runtimes.minutes(id, null, null) else {
            // a double episode is as long as both, unknown if one of them is
            val each = video.video.episodes.map { runtimes.minutes(id, examined.entry.season, it) }
            each.filterNotNull().takeIf { it.size == each.size }?.sum()
        }
        video.copy(officialSeconds = minutes?.takeIf { it > 0 }?.times(60))
    }

    /** Keeps what was found for the [entry]. Synchronized with [change], so neither loses what the other one writes. */
    @Synchronized
    private fun keep(entry: LibraryEntry, videos: List<ExaminedVideo>, suggestions: List<Suggestion>, options: SavingsOptions) =
        store.save(recordOf(entry, videos, suggestions, options))

    private fun recordOf(entry: LibraryEntry, videos: List<ExaminedVideo>, suggestions: List<Suggestion>, options: SavingsOptions): SavingsRecord {
        val otherLength = videos.filter { it.hasOtherLength }
        val current = when {
            videos.isEmpty() -> ""
            entry.isSeries -> "${videos.size} episodes, the largest: " + videos.maxBy { it.video.sizeBytes }.describe()
            else -> videos.first().describe()
        } + if (otherLength.isEmpty()) "" else ". Not as long as TMDB/TVDB say (another cut, or not complete?): " +
            otherLength.joinToString(", ") { it.video.path.substringAfterLast('/') }
        val before = store.find(entry.id)
        return SavingsRecord(
            entry.id, entry.mediaId, entry.title, entry.year, entry.season, entry.videos.first().path.substringBeforeLast('/'), entry.sizeBytes,
            current, options.key, options.minimumHeight, suggestions, before?.requested.orEmpty(), hidden = before?.hidden == true,
        )
    }

    private fun nameOf(entry: LibraryEntry) = entry.title + (entry.season?.let { " S%02d".format(it) } ?: "")

    /** Downloads the suggestion [key] of the title [id], tells what happened. The old files stay until the duplicate cleanup. */
    fun download(id: String, key: String): String {
        val record = store.find(id)
        val suggestion = record?.suggestions?.firstOrNull { it.key == key } ?: return "that suggestion isn't there any more"
        if (!releases.download(record, suggestion)) return "no hoster can take ${suggestion.name} right now, nothing was added"
        change(id) { it.copy(requested = (it.requested + key).distinct()) }
        return "Added ${suggestion.name}"
    }

    /** Takes the title [id] off the list and out of the next searches, or puts it back. False if it isn't there any more. */
    fun hide(id: String, hidden: Boolean): Boolean = change(id) { it.copy(hidden = hidden) }

    @Synchronized
    private fun change(id: String, changed: (SavingsRecord) -> SavingsRecord): Boolean {
        store.save(changed(store.find(id) ?: return false))
        return true
    }

    /** Forgets what was found, checked and downloaded, so the next batch starts from the beginning. Hidden titles stay hidden. False while it runs. */
    @Synchronized
    fun reset(): Boolean {
        if (state is State.Running) return false
        store.delete(store.all().filter { !it.hidden }.map { it.id })
        currentState = State.Idle
        return true
    }

    companion object {
        private val logger by LoggerDelegate()

        /** To go easy on the search engines. */
        internal val PAUSE_BETWEEN_SEARCHES: Duration = Duration.ofSeconds(5)

        /** New releases come out, so what was checked is searched again after this. */
        internal val CHECK_AGAIN_AFTER: Duration = Duration.ofDays(30)
        internal const val READ_AHEAD = 10
        internal const val MAX_FAILED_SEARCHES = 3

        /** So many movies or seasons in a row without an answer of ffprobe: the mount is gone, the rest wouldn't work either. */
        internal const val MAX_UNREAD = 5
    }
}
