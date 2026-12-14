package boat.rename

import boat.core.LoggerDelegate
import boat.media.TheMovieDataBaseService
import boat.media.TheTVDBService
import boat.releases.TorrentType
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.stereotype.Service
import java.io.File
import java.time.Instant
import java.util.UUID
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicInteger

/**
 * The episode check of the admin panel: like the rename run it goes through the series folder of the library
 * (`Series-Shows/<letter>/<show>`), and tells for each show which aired episodes have no file ([EpisodeCompleteness]).
 * Nothing changes. It needs the library as a local folder (e.g. an rclone mount) and takes long, so it runs on its own
 * thread, one at a time. The [state] is only kept in memory.
 */
@Service
class EpisodeCheckService internal constructor(
    private val completeness: EpisodeCompleteness,
    private val executor: Executor,
) {
    @Autowired
    constructor(theMovieDataBaseService: TheMovieDataBaseService, theTVDBService: TheTVDBService) : this(
        EpisodeCompleteness(OnlineAiredEpisodes(theMovieDataBaseService, theTVDBService)),
        Executor { Thread.ofVirtual().start(it) },
    )

    sealed interface State {
        data object Idle : State

        /** [checked] of [total] shows are done, [current] is the show being checked. */
        class Running(val since: Instant, val total: Int) : State {
            internal val done = AtomicInteger()
            val checked: Int get() = done.get()

            @Volatile
            var current: File? = null
                internal set
        }

        /** [id] tells which result was shown, so nothing else is queued than what was seen. */
        class Checked(
            val libraryFolder: File,
            val shows: List<EpisodeCompleteness.ShowCheck>,
            val finishedAt: Instant,
            val id: String = UUID.randomUUID().toString(),
        ) : State
        class Failed(val message: String) : State
    }

    @Volatile
    private var currentState: State = State.Idle

    val state: State get() = currentState

    /** Checks the shows of the series folder below [libraryFolder]. False if a check is running. */
    @Synchronized
    fun check(libraryFolder: File): Boolean {
        if (state is State.Running) return false
        val shows = showFolders(libraryFolder)
        val running = State.Running(Instant.now(), shows.size)
        currentState = running
        executor.execute {
            currentState = try {
                kotlin.check(File(libraryFolder, TorrentType.SERIES_SHOWS.type).isDirectory) {
                    "no ${TorrentType.SERIES_SHOWS.type} folder in $libraryFolder"
                }
                val results = shows.map { show ->
                    running.current = show
                    completeness.check(show).also { running.done.incrementAndGet() }
                }
                State.Checked(libraryFolder, results, Instant.now())
            } catch (e: Exception) {
                logger.error("the episode check failed", e)
                State.Failed("the episode check failed: ${e.message}")
            }
        }
        return true
    }

    companion object {
        private val logger by LoggerDelegate()

        /** The show folders below the letter folders of the series folder, sorted by name. */
        fun showFolders(libraryFolder: File): List<File> =
            File(libraryFolder, TorrentType.SERIES_SHOWS.type).listFiles { it.isDirectory }.orEmpty()
                .flatMap { letter -> letter.listFiles { it.isDirectory }.orEmpty().asList() }
                .sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.name })
    }
}
