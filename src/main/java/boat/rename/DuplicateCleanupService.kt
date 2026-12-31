package boat.rename

import boat.core.BoatSettings
import boat.media.TheMovieDataBaseService
import boat.media.TheTVDBService
import boat.releases.TorrentType
import boat.core.LoggerDelegate
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.stereotype.Service
import java.io.File
import java.time.Instant
import java.util.UUID
import java.util.concurrent.Executor

/**
 * The cleanup of duplicates of the admin panel, in two steps: [analyse] reads the videos with the [DuplicateCleaner]
 * and looks for the subtitles which are there more than once ([SubtitleDuplicates]), [clean]
 * deletes the worse versions of the groups picked from that analysis and [deleteIdenticalSubtitles] the subtitles with
 * the same content as another one. What isn't clear is only changed as a person says: [solve] for the undecided videos of a
 * show, [changeLeftovers] for the subtitles of another release. It needs the library as a local folder (e.g. an
 * rclone mount). Both take long, so they run on their own thread, one at a time. The [state] is only kept in
 * memory. What ffprobe read is kept ([LibraryVideoProbes], the probe cache of the re-encode analysis), so a video either
 * of them read is only read again once it changed.
 */
@Service
class DuplicateCleanupService internal constructor(
    /** A cleaner for the library in the folder, which keeps the best versions or, with a rule, the small ones. */
    private val newCleaner: (File, SpaceSaving?) -> DuplicateCleaner,
    private val executor: Executor,
    /** Keeps what the analysis read, see [LibraryVideoProbes.save]. */
    private val saveProbes: () -> Unit = {},
) {
    @Autowired
    constructor(
        theMovieDataBaseService: TheMovieDataBaseService, theTVDBService: TheTVDBService, settings: BoatSettings, videoProbes: LibraryVideoProbes,
    ) : this(
        { libraryFolder, spaceSaving ->
            DuplicateCleaner(
                videoProbe = videoProbes.forLibrary(libraryFolder),
                probeThreads = settings.duplicateProbeThreads,
                codecWeightPercent = settings.duplicateCodecWeightPercent,
                betterCodecMarginPercent = settings.duplicateBetterCodecMarginPercent,
                runtimeLookup = OnlineRuntimeLookup(theMovieDataBaseService, theTVDBService),
                showNames = OnlineShowNames(theMovieDataBaseService, theTVDBService),
                seriesIdUnifier = SeriesIdUnifier(OnlineSeriesIdLookup(theMovieDataBaseService, theTVDBService)),
                spaceSaving = spaceSaving,
            )
        },
        Executor { Thread.ofVirtual().start(it) },
        videoProbes::save,
    )

    sealed interface State {
        data object Idle : State
        data class Running(val task: String, val since: Instant) : State

        /**
         * [id] tells which analysis was shown, so nothing else is deleted than what was seen. [libraryFolder] is the
         * library which was analysed, the paths of the [subtitles] and [identicalSubtitles] are relative to it.
         */
        class Analysed(
            val id: String,
            val groups: List<DuplicateCleaner.DuplicateGroup>,
            val unsureGroups: List<DuplicateCleaner.UnsureGroup>,
            val libraryFolder: File,
            val subtitles: SubtitleDuplicates.Result = SubtitleDuplicates.Result(emptyList(), emptyList()),
            val identicalSubtitles: List<IdenticalSubtitles.Copy> = emptyList(),
            val finishedAt: Instant = Instant.now(),
            /** The rule it was decided by, null: the best version is kept. */
            val spaceSaving: SpaceSaving? = null,
        ) : State {
            private fun isThere(path: String) = File(libraryFolder, path).isFile

            /** The [unsureGroups] of which there still is more than one file. */
            fun openUnsureGroups(): List<DuplicateCleaner.UnsureGroup> = unsureGroups.filter { group -> group.files.count { it.isFile } > 1 }

            /** The [identicalSubtitles] which are still there. */
            fun openIdenticalSubtitles(): List<IdenticalSubtitles.Copy> = identicalSubtitles.filter { isThere(it.subtitle) && isThere(it.sameAs) }

            /** The [subtitles] which are still there, without the identical ones. */
            fun openSubtitles(): SubtitleDuplicates.Result {
                val identical = openIdenticalSubtitles().map { it.subtitle }.toSet()
                return subtitles.stillThere { it !in identical && isThere(it) }
            }
        }

        class Cleaned(val report: String) : State
        class Failed(val message: String) : State
    }

    @Volatile
    private var currentState: State = State.Idle

    val state: State get() = currentState

    /** The space freed by the [last] deletion and by all of them since the analysis, in [total]. */
    data class Freed(val last: FreedSpace, val total: FreedSpace)

    @Volatile
    private var currentFreed: Freed? = null

    /** Null if nothing was deleted since the last analysis. */
    val freed: Freed? get() = currentFreed

    private fun addFreed(space: FreedSpace) {
        currentFreed = Freed(space, (currentFreed?.total ?: FreedSpace.NONE) + space)
    }

    private fun sizesOf(libraryFolder: File, paths: List<String>): Map<String, Long> = paths.associateWith { File(libraryFolder, it).length() }

    private fun addFreed(deleted: List<String>, sizes: Map<String, Long>) =
        addFreed(FreedSpace(deleted.size, deleted.sumOf { sizes[it] ?: 0 }))

    /** Reads the videos and lists the subtitles of the movies and series below [libraryFolder], nothing changes. With [spaceSaving] the smallest good enough version is kept. False if a task is running. */
    @Synchronized
    fun analyse(libraryFolder: File, spaceSaving: SpaceSaving? = null): Boolean {
        if (state is State.Running) return false
        run("analysing the videos and subtitles") {
            val folders = listOf(TorrentType.MOVIES, TorrentType.SERIES_SHOWS).map { File(libraryFolder, it.type) }.filter { it.isDirectory }
            currentFreed = null
            check(folders.isNotEmpty()) { "no movies or series folder in $libraryFolder" }
            val cleaner = newCleaner(libraryFolder, spaceSaving)
            val filesByFolder = folders.map { folder -> folder.walkTopDown().filter { it.isFile }.toList() }
            val subtitles = SubtitleDuplicates.find(filesByFolder.flatten().map { it.relativeTo(libraryFolder).invariantSeparatorsPath })
            val results = try {
                filesByFolder.map { cleaner.findDuplicates(it) }
            } finally {
                saveProbes()
            }
            State.Analysed(
                UUID.randomUUID().toString(), results.flatMap { it.groups }, results.flatMap { it.unsureGroups }, libraryFolder, subtitles,
                IdenticalSubtitles.find(libraryFolder, subtitles), spaceSaving = spaceSaving,
            )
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
            val report = newCleaner(analysis.libraryFolder, analysis.spaceSaving).deleteWorseVersions(groups)
            addFreed(report.freed)
            logger.info("cleaned up duplicates, freed {}:\n{}", report.freed, report.text)
            afterwards(groups)
            State.Cleaned(report.text)
        }
        return true
    }

    /**
     * Deletes the subtitles of the analysis [id] which have the same content as another one, [afterwards] gets the
     * deleted ones. The analysis stays for the rest of it. False if that analysis is not the current one.
     */
    @Synchronized
    fun deleteIdenticalSubtitles(id: String, afterwards: (List<IdenticalSubtitles.Copy>) -> Unit = {}): Boolean {
        val analysis = state as? State.Analysed ?: return false
        if (analysis.id != id) return false
        run("deleting the identical subtitles") {
            val sizes = sizesOf(analysis.libraryFolder, analysis.identicalSubtitles.map { it.subtitle })
            val deleted = IdenticalSubtitles.delete(analysis.libraryFolder, analysis.identicalSubtitles)
            addFreed(deleted.map { it.subtitle }, sizes)
            afterwards(deleted)
            analysis
        }
        return true
    }

    /**
     * Deletes what the solution [label] says for all undecided groups of the show or movie [work] in the analysis [id],
     * [afterwards] gets those groups. The analysis stays for the rest of it. False if that analysis is not the current one.
     */
    @Synchronized
    fun solve(id: String, work: String, label: String, afterwards: (List<DuplicateCleaner.DuplicateGroup>) -> Unit = {}): Boolean {
        val analysis = state as? State.Analysed ?: return false
        if (analysis.id != id) return false
        run("deleting the versions which were chosen") {
            val groups = analysis.openUnsureGroups().filter { it.work == work }.mapNotNull { group -> group.solutions.firstOrNull { it.label == label }?.group }
            val report = newCleaner(analysis.libraryFolder, analysis.spaceSaving).deleteWorseVersions(groups)
            addFreed(report.freed)
            logger.info("{} of {}, freed {}:\n{}", label, work, report.freed, report.text)
            afterwards(groups)
            analysis
        }
        return true
    }

    /**
     * Does the [action] with the subtitles of another release in the analysis [id], [afterwards] gets the paths which
     * changed. The analysis stays for the rest of it. False if that analysis is not the current one.
     */
    @Synchronized
    fun changeLeftovers(id: String, action: LeftoverSubtitles.Action, afterwards: (List<String>) -> Unit = {}): Boolean {
        val analysis = state as? State.Analysed ?: return false
        if (analysis.id != id) return false
        run("changing the subtitles of another release") {
            val leftovers = analysis.openSubtitles().leftovers
            val sizes = sizesOf(analysis.libraryFolder, leftovers.map { it.subtitle })
            val changed = LeftoverSubtitles.apply(action, analysis.libraryFolder, leftovers)
            if (action != LeftoverSubtitles.Action.RENAME_OTHERS) addFreed(changed, sizes)
            afterwards(changed)
            analysis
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
