package boat.rename

import boat.releases.TorrentType
import boat.core.LoggerDelegate
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.stereotype.Service
import java.io.File
import java.time.Instant
import java.util.UUID
import java.util.concurrent.Executor
import kotlin.io.path.moveTo

/**
 * The rename run of the admin panel, in two steps like the [DuplicateCleanupService]: [preview] identifies the movies
 * and series of the library again with the [ContentRenamer] in a test run, nothing moves; [rename] moves the files picked
 * from that preview to the targets shown there. It needs the library as a local folder (e.g. an rclone mount). Both take
 * long, so they run on their own thread, one at a time. The [state] is only kept in memory.
 */
@Service
class RenameRunService internal constructor(
    private val contentRenamer: ContentRenamer,
    private val executor: Executor,
) {
    @Autowired
    constructor(contentRenamer: ContentRenamer) : this(contentRenamer, Executor { Thread.ofVirtual().start(it) })

    sealed interface State {
        data object Idle : State
        /** [preview] is the preview filled while it is identifying the files, null while renaming. */
        data class Running(val task: String, val since: Instant, val preview: Previewed? = null) : State

        /** [id] tells which preview was shown, so nothing else is moved than what was seen. */
        class Previewed(
            val id: String,
            val libraryFolder: File,
            val result: ContentRenamer.RunResult,
            val checkedRenamedFiles: Boolean,
            /** Whether the `transfer` folder was checked as well. */
            val includedTransfer: Boolean = false,
        ) : State

        class Renamed(val report: String) : State
        class Failed(val message: String) : State
    }

    @Volatile
    private var currentState: State = State.Idle

    val state: State get() = currentState

    /**
     * Tells what the renaming would do with the movies and series below [libraryFolder], nothing changes. With
     * [checkRenamedFiles] the files which already carry a remote media id are checked as well (slower). With
     * [includeTransfer] the downloads in the `transfer` folder are identified as well, they move into the movies and
     * series. False if a task is running.
     */
    @Synchronized
    fun preview(libraryFolder: File, checkRenamedFiles: Boolean, includeTransfer: Boolean = false): Boolean {
        if (state is State.Running) return false
        // the files found are shown while it runs, the preview gets its id right away
        val result = ContentRenamer.RunResult()
        val preview = State.Previewed(UUID.randomUUID().toString(), libraryFolder, result, checkRenamedFiles, includeTransfer)
        run("identifying the files", preview) {
            val folders = foldersToCheck(libraryFolder, includeTransfer)
            // the transfer folder alone is no library
            check(foldersToCheck(libraryFolder, includeTransfer = false).isNotEmpty()) { "no movies or series folder in $libraryFolder" }
            folders.forEach { folder ->
                val folderResult = contentRenamer.processFilesFromDirectory(
                    folder.path, isTestRun = true, basePath = libraryFolder.path, skipFilesWithRemoteId = !checkRenamedFiles, result = result
                )
                if (folderResult !== result) {
                    result.moves += folderResult.moves
                    result.collisions += folderResult.collisions
                    result.failed += folderResult.failed
                    result.unidentified += folderResult.unidentified
                }
            }
            logger.info("rename preview: {} files, {}; slowest folders: {}", result.filesChecked, result.timings.summary(),
                result.timings.slowestFoldersSummary(libraryFolder).joinToString("; "))
            preview
        }
        return true
    }

    /**
     * Moves the [selected] files (their indexes in the moves) of the preview [id], [afterwards] gets the moves which were
     * done. False if that preview is not the current one.
     */
    fun rename(id: String, selected: Set<Int>, afterwards: (List<ContentRenamer.Move>) -> Unit = {}): Boolean =
        rename(id, afterwards) { moves -> moves.filterIndexed { index, _ -> index in selected } }

    /** Moves all files of the preview [id] like [rename]. */
    fun renameAll(id: String, afterwards: (List<ContentRenamer.Move>) -> Unit = {}): Boolean = rename(id, afterwards) { it }

    @Synchronized
    private fun rename(
        id: String,
        afterwards: (List<ContentRenamer.Move>) -> Unit,
        select: (List<ContentRenamer.Move>) -> List<ContentRenamer.Move>,
    ): Boolean {
        val preview = state as? State.Previewed ?: return false
        if (preview.id != id) return false
        val moves = select(preview.result.moves.toList())
        run("renaming the files") {
            val report = StringBuilder()
            val done = moves.filter { move -> move(move, preview.libraryFolder, report) }
            logger.info("rename run:\n{}", report)
            afterwards(done)
            State.Renamed(report.toString())
        }
        return true
    }

    // nothing is ever overwritten, the files may have changed since the preview
    private fun move(move: ContentRenamer.Move, libraryFolder: File, report: StringBuilder): Boolean {
        val (source, target) = move
        val reason = when {
            !source.isFile -> "the file is gone"
            target.exists() -> "the target exists"
            else -> null
        }
        if (reason != null) {
            report.append("SKIPPED ").append(source.path).append(" (").append(reason).append(")\n")
            return false
        }
        return try {
            target.parentFile?.mkdirs()
            source.toPath().moveTo(target.toPath(), overwrite = false)
            report.append("MOVED ").append(source.path).append("\n   -> ").append(target.path).append("\n")
            removeEmptyFolders(source.parentFile, libraryFolder, report)
            true
        } catch (e: Exception) {
            logger.error("Error moving file [{}]: {}", source, e.message)
            report.append("FAILED ").append(source.path).append(" (").append(e.message).append(")\n")
            false
        }
    }

    // the folders the run emptied, but not the category and letter folders of the library ("Series-Shows/B")
    private fun removeEmptyFolders(folder: File?, libraryFolder: File, report: StringBuilder) {
        var current = folder
        while (current != null && current.toPath().startsWith(libraryFolder.toPath()) &&
            libraryFolder.toPath().relativize(current.toPath()).nameCount > 2 && current.listFiles()?.isEmpty() == true && current.delete()
        ) {
            report.append("REMOVED empty folder ").append(current.path).append("\n")
            current = current.parentFile
        }
    }

    private fun run(task: String, preview: State.Previewed? = null, work: () -> State) {
        currentState = State.Running(task, Instant.now(), preview)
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
        /**
         * The folders of [libraryFolder] a rename run checks: the movies and series, with [includeTransfer] also the
         * `transfer` folder, where the downloads go which were neither found as movie nor as series. Only those which exist.
         */
        fun foldersToCheck(libraryFolder: File, includeTransfer: Boolean): List<File> =
            (listOf(TorrentType.MOVIES.type, TorrentType.SERIES_SHOWS.type, LEGACY_DOCUMENTARIES_FOLDER) +
                if (includeTransfer) listOf(TorrentType.TRANSFER.type) else emptyList())
                .map { File(libraryFolder, it) }.filter { it.isDirectory }

        // the dropped library folder, its files are still renamed into the movies and series until it is drained
        private const val LEGACY_DOCUMENTARIES_FOLDER = "Documentaries"

        private val logger by LoggerDelegate()
    }
}
