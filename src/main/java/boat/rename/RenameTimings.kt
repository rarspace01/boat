package boat.rename

import java.io.File
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Where the time of a rename run goes, filled while it runs, so it can be shown while it runs as well:
 * - [Phase.LISTING]: listing the folders on the mount and telling their files from their folders,
 * - [Phase.NAMES]: what a name says (title, season, episode, what it is), with the listings of the neighbours some
 *   names need,
 * - [Phase.LOOKUPS]: finding the title, in the media cache or at TMDB/TVDB ([onlineSearches] of them weren't in the
 *   media cache), and its details (season names, years),
 * - [Phase.TARGETS]: the new path and whether it is free, on the mount.
 * The [slowestFolders] tell where, by the time of their own files (not of their subfolders). The times are added up over
 * the files, a test run identifies several at once ([boat.core.Workers.renameFiles]): together they are more than it took.
 */
class RenameTimings {
    enum class Phase(val label: String) {
        LISTING("listing folders"), NAMES("reading names"), LOOKUPS("lookups"), TARGETS("targets"),
    }

    class Folder(val folder: File, val files: Int, val nanos: Long)

    private val nanosByPhase = Phase.entries.associateWith { AtomicLong() }
    private val slowest = mutableListOf<Folder>()

    /** Searches of this run which weren't in the media cache. */
    val onlineSearches = AtomicInteger()

    fun add(phase: Phase, nanos: Long) {
        nanosByPhase.getValue(phase).addAndGet(nanos)
    }

    fun nanos(phase: Phase): Long = nanosByPhase.getValue(phase).get()

    inline fun <T> measure(phase: Phase, block: () -> T): T {
        val start = System.nanoTime()
        try {
            return block()
        } finally {
            add(phase, System.nanoTime() - start)
        }
    }

    /** The [folder] took [nanos] for its [files] (its subfolders not counted). */
    fun folderDone(folder: File, files: Int, nanos: Long) {
        synchronized(slowest) {
            slowest += Folder(folder, files, nanos)
            slowest.sortByDescending { it.nanos }
            if (slowest.size > SLOWEST_FOLDERS) slowest.removeAt(slowest.lastIndex)
        }
    }

    val slowestFolders: List<Folder> get() = synchronized(slowest) { slowest.toList() }

    /** e.g. "listing folders 12.0 s, reading names 3.1 s, lookups 40.2 s (120 searches online), targets 5.0 s". */
    fun summary(): String = Phase.entries.joinToString(", ") { phase ->
        "${phase.label} ${seconds(nanos(phase))}" + if (phase == Phase.LOOKUPS) " (${onlineSearches.get()} searches online)" else ""
    }

    /** The [slowestFolders], relative to [root], e.g. "Series-Shows/A/Abc (150 files) 20.3 s". */
    fun slowestFoldersSummary(root: File?): List<String> = slowestFolders.map { folder ->
        val name = root?.let { folder.folder.path.removePrefix(it.path.trimEnd('/') + "/") } ?: folder.folder.path
        "$name (${folder.files} files) ${seconds(folder.nanos)}"
    }

    companion object {
        const val SLOWEST_FOLDERS = 10

        fun seconds(nanos: Long): String = String.format(Locale.ROOT, "%.1f s", nanos / 1_000_000_000.0)
    }
}
