package boat.services

import boat.config.BoatSettings
import boat.info.TheMovieDataBaseService
import boat.info.TheTVDBService
import boat.rename.DuplicateCleaner
import boat.rename.OnlineRuntimeLookup
import boat.rename.OnlineSeriesIdLookup
import boat.rename.OnlineShowNames
import boat.rename.SeriesIdUnifier
import boat.torrent.TorrentType
import boat.utilities.LoggerDelegate
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.stereotype.Service
import java.io.File
import java.time.Instant
import java.util.UUID
import java.util.concurrent.Executor

/**
 * The cleanup of duplicates of the admin panel, in two steps: [analyse] reads the videos with the [DuplicateCleaner],
 * [clean] deletes the worse versions of the groups picked from that analysis. It needs the library as a local folder
 * (e.g. an rclone mount). Both take long, so they run on their own thread, one at a time. The [state] is only kept in
 * memory.
 */
@Service
class DuplicateCleanupService internal constructor(
    private val newCleaner: () -> DuplicateCleaner,
    private val executor: Executor,
) {
    @Autowired
    constructor(theMovieDataBaseService: TheMovieDataBaseService, theTVDBService: TheTVDBService, settings: BoatSettings) : this(
        {
            DuplicateCleaner(
                probeThreads = settings.duplicateProbeThreads,
                codecWeightPercent = settings.duplicateCodecWeightPercent,
                betterCodecMarginPercent = settings.duplicateBetterCodecMarginPercent,
                runtimeLookup = OnlineRuntimeLookup(theMovieDataBaseService, theTVDBService),
                showNames = OnlineShowNames(theMovieDataBaseService, theTVDBService),
                seriesIdUnifier = SeriesIdUnifier(OnlineSeriesIdLookup(theMovieDataBaseService, theTVDBService)),
            )
        },
        Executor { Thread.ofVirtual().start(it) },
    )

    sealed interface State {
        data object Idle : State
        data class Running(val task: String, val since: Instant) : State

        /** [id] tells which analysis was shown, so nothing else is deleted than what was seen. */
        class Analysed(
            val id: String,
            val groups: List<DuplicateCleaner.DuplicateGroup>,
            val unsureGroups: List<DuplicateCleaner.UnsureGroup>,
        ) : State

        class Cleaned(val report: String) : State
        class Failed(val message: String) : State
    }

    @Volatile
    private var currentState: State = State.Idle

    val state: State get() = currentState

    /** Reads the videos of the movies and series below [libraryFolder], nothing changes. False if a task is running. */
    @Synchronized
    fun analyse(libraryFolder: File): Boolean {
        if (state is State.Running) return false
        run("analysing the videos") {
            val folders = listOf(TorrentType.MOVIES, TorrentType.SERIES_SHOWS).map { File(libraryFolder, it.type) }.filter { it.isDirectory }
            check(folders.isNotEmpty()) { "no movies or series folder in $libraryFolder" }
            val cleaner = newCleaner()
            val results = folders.map { cleaner.findDuplicates(it.path) }
            State.Analysed(UUID.randomUUID().toString(), results.flatMap { it.groups }, results.flatMap { it.unsureGroups })
        }
        return true
    }

    /**
     * Deletes the worse versions of the [selected] groups (their indexes) of the analysis [id], [afterwards] gets those
     * groups. False if that analysis is not the current one.
     */
    @Synchronized
    fun clean(id: String, selected: Set<Int>, afterwards: (List<DuplicateCleaner.DuplicateGroup>) -> Unit = {}): Boolean {
        val analysis = state as? State.Analysed ?: return false
        if (analysis.id != id) return false
        val groups = analysis.groups.filterIndexed { index, _ -> index in selected }
        run("deleting the worse versions") {
            val report = newCleaner().deleteWorseVersions(groups)
            logger.info("cleaned up duplicates:\n{}", report)
            afterwards(groups)
            State.Cleaned(report)
        }
        return true
    }

    private fun run(task: String, work: () -> State) {
        currentState = State.Running(task, Instant.now())
        executor.execute {
            currentState = try {
                work()
            } catch (e: Exception) {
                logger.error("{} failed", task, e)
                State.Failed("$task failed: ${e.message}")
            }
        }
    }

    companion object {
        private val logger by LoggerDelegate()
    }
}
