package boat.reencode

import boat.core.LoggerDelegate
import com.google.gson.Gson
import java.io.File
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Objects

/**
 * What ffprobe read of the videos of the library, by their path below the library root, for the re-encode analysis and
 * the duplicate cleanup ([CachedVideoProbes]), one instance for both ([ProbeCacheConfiguration]). An entry only counts while the
 * file has the same size and time it had when it was read, a replaced file is read again. Kept in [file] (null only
 * in memory), which is written every [saveEvery] new entries as well, so a restart in the middle of a long run doesn't
 * lose what was read.
 */
class ProbeCache(private val file: File?, private val saveEvery: Int = 500) {

    private data class Entry(val size: Long, val modified: Long, val streams: MediaStreams)

    private class Content(val version: Int, val entries: Map<String, Entry>)

    private val lock = Any()
    private var entries: MutableMap<String, Entry>? = null
    private var unsaved = 0

    private fun loaded(): MutableMap<String, Entry> = entries ?: load().also { entries = it }

    private fun load(): MutableMap<String, Entry> {
        val source = file?.takeIf { it.isFile } ?: return HashMap()
        return try {
            val content = source.bufferedReader().use { gson.fromJson(it, Content::class.java) }
            if (content?.version == VERSION) HashMap(content.entries.filterValues { hasStreams(it) }) else HashMap()
        } catch (e: Exception) {
            logger.warn("the re-encode probe cache {} can't be read, starting empty: {}", source, e.message)
            HashMap()
        }
    }

    /** Gson fills an entry without its streams with null, past Kotlin's non-null type, so only a runtime check sees it. */
    private fun hasStreams(entry: Entry): Boolean = Objects.nonNull(entry.streams)

    fun get(relativePath: String, size: Long, modified: Long): MediaStreams? = synchronized(lock) {
        loaded()[relativePath]?.takeIf { it.size == size && it.modified == modified }?.streams
    }

    fun put(relativePath: String, size: Long, modified: Long, streams: MediaStreams) {
        synchronized(lock) {
            loaded()[relativePath] = Entry(size, modified, streams)
            if (++unsaved >= saveEvery) save()
        }
    }

    val size: Int get() = synchronized(lock) { loaded().size }

    /** Forgets the files below the [categories] folders which are not in [existing], the ones which are gone. */
    fun retainOnly(categories: List<String>, existing: Set<String>) {
        synchronized(lock) {
            val removed = loaded().keys.removeIf { path -> categories.any { path.startsWith("$it/") } && path !in existing }
            if (removed) unsaved++
        }
    }

    fun save() {
        synchronized(lock) {
            val target = file?.absoluteFile ?: return
            val current = entries ?: return
            if (unsaved == 0) return
            try {
                target.parentFile?.mkdirs()
                // written next to it first and then moved over it, a kill while writing must not leave a broken file
                val temporary = File(target.parentFile, target.name + ".tmp")
                temporary.bufferedWriter().use { gson.toJson(Content(VERSION, current), it) }
                try {
                    Files.move(temporary.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
                } catch (_: AtomicMoveNotSupportedException) {
                    Files.move(temporary.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
                }
                unsaved = 0
            } catch (e: Exception) {
                logger.warn("the re-encode probe cache can't be written to {}: {}", target, e.message)
            }
        }
    }

    companion object {
        private val logger by LoggerDelegate()
        private val gson = Gson()

        /**
         * Raised when what is kept of a file changes, an older file is dropped. 2: the bitrates the duplicate cleanup
         * compares ([MediaStreams.videoStreamBitrate], [MediaStreams.containerBitrate]).
         */
        private const val VERSION = 2
        const val FILE_NAME = "reencodeProbeCache.json"

        /** The cache file in `CACHE_DIR`, in the working directory if it isn't set (like the media cache). */
        fun file(cacheDir: String?): File = cacheDir?.takeIf { it.isNotBlank() }?.let { File(it, FILE_NAME) } ?: File(FILE_NAME)
    }
}
