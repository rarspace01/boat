package boat.rename

import java.io.File

/**
 * The [VideoProbe] of the duplicate cleanup for the videos of a library, and keeping what it read after a run.
 * `boat.reencode.CachedVideoProbes` keeps it in the probe cache of the re-encode analysis.
 */
interface LibraryVideoProbes {
    fun forLibrary(libraryFolder: File): VideoProbe

    /** Keeps what was read, called after an analysis. */
    fun save()
}
