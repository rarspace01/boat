package boat.cli

import boat.rename.ContentRenamer
import boat.services.RenameRunService
import boat.torrent.TorrentType
import org.springframework.boot.ApplicationArguments
import org.springframework.boot.ApplicationRunner
import org.springframework.boot.ExitCodeGenerator
import org.springframework.stereotype.Component
import java.io.File
import java.io.PrintStream
import java.time.Duration

/**
 * The rename run of the admin panel without the panel: `java -jar boat.jar --rename-run=<library>` identifies the movies
 * and series below the library again and moves every file it identifies right away, without a preview to confirm.
 * Nothing is overwritten. Every move, collision and file nothing was found for is printed as it happens, with how many
 * files were checked; while nothing happens a status line tells where it is. `--check-renamed` checks the files which
 * already carry a remote media id as well, `--include-transfer` also the downloads in the `transfer` folder (they were
 * neither found as movie nor as series, so more of them are wrong, try `--dry-run` first), `--dry-run` only prints
 * what would move. The application then exits (see
 * [boat.Application.main]): 0 if it went through, 1 if a move or the run failed, 2 if the library has no movies or
 * series folder.
 */
@Component
class RenameRunCommand(private val contentRenamer: ContentRenamer) : ApplicationRunner, ExitCodeGenerator {

    internal var out: PrintStream = System.out
    internal var pollMillis = 500L
    internal var statusMillis = 15_000L
    private var exitCode = 0

    override fun run(args: ApplicationArguments) {
        if (!args.containsOption(OPTION)) return
        val path = args.getOptionValues(OPTION)?.firstOrNull()?.takeIf { it.isNotBlank() }
        exitCode = if (path == null) {
            out.println("usage: java -jar boat.jar --$OPTION=<library folder> [--$CHECK_RENAMED] [--$INCLUDE_TRANSFER] [--$DRY_RUN]")
            USAGE_ERROR
        } else {
            run(
                expandHome(path), checkRenamed = args.containsOption(CHECK_RENAMED), dryRun = args.containsOption(DRY_RUN),
                includeTransfer = args.containsOption(INCLUDE_TRANSFER),
            )
        }
    }

    override fun getExitCode(): Int = exitCode

    internal fun run(libraryFolder: File, checkRenamed: Boolean, dryRun: Boolean, includeTransfer: Boolean = false): Int {
        // the transfer folder alone is no library
        if (RenameRunService.foldersToCheck(libraryFolder, includeTransfer = false).isEmpty()) {
            out.println("no ${TorrentType.MOVIES.type} or ${TorrentType.SERIES_SHOWS.type} folder in $libraryFolder")
            return USAGE_ERROR
        }
        val folders = RenameRunService.foldersToCheck(libraryFolder, includeTransfer)
        // the lookups of the server are reused, its cache file is relative to the working directory
        val mediaCache = File(contentRenamer.mediaProxyService.cacheFileName).absoluteFile
        val cachedEntries = contentRenamer.mediaProxyService.cachedEntries
        out.println("media cache: $cachedEntries entries from $mediaCache")
        if (cachedEntries == 0) out.println("the media cache is empty, every title is looked up; start it in the folder of the server to reuse its cache")
        out.println("counting the files in ${folders.joinToString { it.path }} ...")
        val total = folders.sumOf { folder -> folder.walk().count { it.isFile } }
        out.println(
            (if (dryRun) "dry run, nothing is moved: " else "") + "checking $total files" +
                    (if (checkRenamed) ", the files with a remote media id as well" else ", files with a remote media id are skipped")
        )

        val result = ContentRenamer.RunResult()
        var error: Exception? = null
        val worker = Thread.ofPlatform().name("rename-run").start {
            try {
                folders.forEach { folder ->
                    contentRenamer.processFilesFromDirectory(
                        folder.path, isTestRun = dryRun, basePath = libraryFolder.path, skipFilesWithRemoteId = !checkRenamed, result = result
                    )
                }
            } catch (e: Exception) {
                error = e
            }
        }

        val started = System.nanoTime()
        val printer = ProgressPrinter(out, libraryFolder, result, total, dryRun)
        var lastOutput = started
        while (worker.isAlive) {
            worker.join(pollMillis)
            if (printer.printNew()) {
                lastOutput = System.nanoTime()
            } else if (System.nanoTime() - lastOutput >= statusMillis * 1_000_000) {
                out.println("${printer.counter()} ${format(elapsed(started))} elapsed, checking ${printer.name(result.currentFolder)}")
                lastOutput = System.nanoTime()
            }
        }
        printer.printNew()

        out.println(
            "done in ${format(elapsed(started))}: ${result.filesChecked} files checked, ${result.moves.size} " +
                    (if (dryRun) "would be moved" else "moved") + ", ${result.collisions.size} not moved as the target exists, " +
                    "${result.failed.size} failed, nothing found for ${result.unidentified.size}"
        )
        error?.let { out.println("the rename run failed: ${it.message}") }
        return if (error != null || result.failed.isNotEmpty()) FAILED else 0
    }

    private fun elapsed(started: Long) = Duration.ofNanos(System.nanoTime() - started)

    /** Prints the entries of the [result] which weren't printed yet, each kind in the order they were found. */
    private class ProgressPrinter(
        private val out: PrintStream, private val libraryFolder: File, private val result: ContentRenamer.RunResult,
        private val total: Int, private val dryRun: Boolean,
    ) {
        private var moves = 0
        private var collisions = 0
        private var failed = 0
        private var unidentified = 0

        // a run checks the files it moved into a folder it hadn't visited yet again, the count can pass the total
        fun counter(): String = "[%${total.toString().length}d/%d]".format(result.filesChecked.coerceAtMost(total), total)

        fun name(file: File?): String = file?.path?.removePrefix(libraryFolder.path + "/") ?: ""

        fun printNew(): Boolean {
            var printed = false
            fun print(line: String) {
                out.println("${counter()} $line")
                printed = true
            }
            while (moves < result.moves.size) {
                val move = result.moves[moves++]
                print("${if (dryRun) "WOULD MOVE" else "MOVED"} ${name(move.source)}\n    -> ${name(move.target)}")
            }
            while (collisions < result.collisions.size) {
                val move = result.collisions[collisions++]
                print("NOT MOVED, the target exists: ${name(move.source)}\n    -> ${name(move.target)}")
            }
            while (failed < result.failed.size) {
                val move = result.failed[failed++]
                print("FAILED ${name(move.source)}\n    -> ${name(move.target)}")
            }
            while (unidentified < result.unidentified.size) {
                print("NOTHING FOUND ${name(result.unidentified[unidentified++])}")
            }
            return printed
        }
    }

    companion object {
        const val OPTION = "rename-run"
        const val CHECK_RENAMED = "check-renamed"
        const val DRY_RUN = "dry-run"
        const val INCLUDE_TRANSFER = "include-transfer"
        const val FAILED = 1
        const val USAGE_ERROR = 2

        /** If the jar is started for the rename run instead of the web application. */
        fun isRequested(args: Array<String>): Boolean = args.any { it == "--$OPTION" || it.startsWith("--$OPTION=") }

        // "--rename-run=~/x" isn't expanded by every shell
        internal fun expandHome(path: String): File =
            if (path == "~" || path.startsWith("~/")) File(System.getProperty("user.home") + path.removePrefix("~")) else File(path)

        internal fun format(duration: Duration): String =
            "%d:%02d:%02d".format(duration.toHours(), duration.toMinutesPart(), duration.toSecondsPart())
    }
}
