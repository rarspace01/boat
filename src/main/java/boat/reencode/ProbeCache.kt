package boat.reencode

import boat.core.CacheStore
import boat.core.LegacyCacheFile
import boat.core.MongoCacheStore
import boat.core.StoredCache
import org.springframework.data.mongodb.core.MongoTemplate
import java.io.File
import java.util.Objects

/**
 * What ffprobe read of the videos of the library, by their path below the library root, for the re-encode analysis and
 * the duplicate cleanup ([CachedVideoProbes]), one instance for both ([ProbeCacheConfiguration]). An entry only counts while the
 * file has the same size and time it had when it was read, a replaced file is read again. Kept in the [store] (MongoDB,
 * null only in memory), which is written every [saveEvery] new entries as well, so a restart in the middle of a long
 * run doesn't lose what was read. The [legacyFile] it was kept in before is taken over once, see [StoredCache].
 */
class ProbeCache(store: CacheStore<Entry>?, legacyFile: File? = null, saveEvery: Int = 500) {

    data class Entry(val size: Long, val modified: Long, val streams: MediaStreams)

    // Gson fills an entry without its streams with null, past Kotlin's non-null type, so only a runtime check sees it
    private val entries = StoredCache(
        "ffprobe cache", store, saveEvery, legacyFile?.let { LegacyCacheFile.versioned(it, "entries", VERSION, Entry::class.java) },
    ) { Objects.nonNull(it.streams) }

    fun get(relativePath: String, size: Long, modified: Long): MediaStreams? =
        entries[relativePath]?.takeIf { it.size == size && it.modified == modified }?.streams

    fun put(relativePath: String, size: Long, modified: Long, streams: MediaStreams) =
        entries.put(relativePath, Entry(size, modified, streams))

    val size: Int get() = entries.size

    /** Forgets the files below the [categories] folders which are not in [existing], the ones which are gone. */
    fun retainOnly(categories: List<String>, existing: Set<String>) =
        entries.removeIf { path -> categories.any { path.startsWith("$it/") } && path !in existing }

    fun save() = entries.save()

    companion object {
        /**
         * Raised when what is kept of a file changes, an older entry is dropped. 2: the bitrates the duplicate cleanup
         * compares ([MediaStreams.videoStreamBitrate], [MediaStreams.containerBitrate]).
         */
        private const val VERSION = 2
        const val COLLECTION = "ffprobe_cache"
        const val FILE_NAME = "reencodeProbeCache.json"

        fun store(template: MongoTemplate): CacheStore<Entry> = MongoCacheStore(template, COLLECTION, VERSION, Entry::class.java)

        /** The file it was kept in before, in `CACHE_DIR` or the working directory. */
        fun file(cacheDir: String?): File = cacheDir?.takeIf { it.isNotBlank() }?.let { File(it, FILE_NAME) } ?: File(FILE_NAME)
    }
}
