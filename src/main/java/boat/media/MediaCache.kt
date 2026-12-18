package boat.media

import boat.core.BoatSettings
import boat.core.LoggerDelegate
import com.google.gson.GsonBuilder
import com.google.gson.JsonElement
import com.google.gson.reflect.TypeToken
import java.io.File
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * What the services found. [complete] is false if one of them failed (no answer, not "found nothing"), such
 * results are never cached.
 */
internal class FetchResult(val items: List<MediaItem>, val complete: Boolean = true)

/**
 * What TMDB and TVDB answered, by [MediaCacheKey], kept in a file so a restart doesn't ask again. Up to [maxEntries]
 * lookups; found results are kept [foundTtlDays], searches without a result [notFoundTtlDays].
 */
class MediaCache(
    var fileName: String,
    settings: BoatSettings = BoatSettings(),
) {
    companion object {
        private val logger by LoggerDelegate()
        const val FILE_NAME = "mediaProxyCache"

        // TMDB allows about 50 requests per second and 20 connections per IP, TVDB publishes no limit. A cache entry
        // takes up to two requests, so stay well below that.
        const val MAX_ENTRIES = 20_000

        /** The cache file in [cacheDir] (`CACHE_DIR`), in the working directory if it isn't set. */
        internal fun filePath(cacheDir: String?): String =
            cacheDir?.takeIf { it.isNotBlank() }?.let { File(it, FILE_NAME).path } ?: FILE_NAME
    }

    /** The results of a search and when they were looked up (epoch millis). */
    data class Entry(val cachedAt: Long, val items: List<MediaItem>)

    // not pretty printed, the file has up to 20k lookups
    private val gson = GsonBuilder().create()
    private val lock = Any()

    /** By [MediaCacheKey.text], as in the file. */
    internal val entries = ConcurrentHashMap<String, Entry>()
    internal var maxEntries = MAX_ENTRIES
    internal var clock: () -> Long = System::currentTimeMillis

    /** How many [lookUp]s weren't in the cache since the start, they asked TMDB/TVDB. */
    internal val fetches = java.util.concurrent.atomic.AtomicInteger()

    /** Days after which cached results are looked up again, 0 keeps them forever (e.g. for local rename test runs). */
    internal var foundTtlDays: Long = settings.mediaCacheTtlDays

    /** Same for searches without a result, which are short lived because titles get added to the databases. */
    internal var notFoundTtlDays: Long = settings.mediaCacheNotFoundTtlDays

    @Volatile
    private var dirty = false

    init {
        load()
    }

    /** How many lookups are cached, e.g. to tell that the cache file was found. */
    val size: Int get() = entries.size

    /** Every cached media item, e.g. to find one by its id without asking. */
    fun items(): Sequence<MediaItem> = entries.values.asSequence().flatMap { it.items.asSequence() }

    /** The keys of the entries by the ids of their items and the number of entries it was built of, see [itemsWithId]. */
    private class IdIndex(val keysById: Map<String, List<String>>, val entryCount: Int)

    @Volatile
    private var idIndex = IdIndex(emptyMap(), -1)

    /**
     * The cached media items with the id [id] (`{tmdb-123}`), like [items] filtered by it. A rename run which checks the
     * renamed files asks this for every file, going through every item of a full cache took milliseconds each. The
     * entries are found by an index of their keys and what they hold now is checked. The index is built anew (as long
     * as going through the items once) when the number of entries changed, a new search was cached or old ones were
     * dropped, and when the id isn't in it.
     */
    fun itemsWithId(id: String): List<MediaItem> {
        fun itemsOf(index: IdIndex) = index.keysById[id].orEmpty().flatMap { key -> entries[key]?.items.orEmpty().filter { it.id == id } }
        idIndex.takeIf { it.entryCount == entries.size }?.let { index -> itemsOf(index).takeIf { it.isNotEmpty() }?.let { return it } }
        val keysById = HashMap<String, MutableList<String>>()
        entries.forEach { (key, entry) ->
            entry.items.mapNotNull { it.id }.distinct().forEach { itemId -> keysById.getOrPut(itemId) { mutableListOf() } += key }
        }
        val index = IdIndex(keysById, entries.size)
        idIndex = index
        return itemsOf(index)
    }

    private fun ttlMillis(entry: Entry): Long {
        val days = if (entry.items.isEmpty()) notFoundTtlDays else foundTtlDays
        return TimeUnit.DAYS.toMillis(days)
    }

    private fun isExpired(entry: Entry): Boolean {
        val ttl = ttlMillis(entry)
        return ttl > 0 && clock() - entry.cachedAt >= ttl
    }

    // entries nobody asked for during twice their ttl are dropped, until then they are still the fallback for failing apis
    private fun isObsolete(entry: Entry): Boolean {
        val ttl = ttlMillis(entry)
        return ttl > 0 && clock() - entry.cachedAt >= ttl * 2
    }

    internal fun load() {
        synchronized(lock) {
            try {
                val file = File(fileName)
                val fileToLoad = if (file.exists() && file.isFile) {
                    file
                } else {
                    val jsonVariant = File("$fileName.json")
                    if (jsonVariant.exists() && jsonVariant.isFile) jsonVariant else null
                }
                if (fileToLoad != null) {
                    val json = fileToLoad.readText()
                    if (json.isNotBlank()) {
                        val loaded: Map<String, JsonElement>? = gson.fromJson(json, object : TypeToken<Map<String, JsonElement>>() {}.type)
                        loaded?.forEach { (key, value) -> parseEntry(value, fileToLoad.lastModified())?.let { entries[key] = it } }
                    }
                }
                dirty = false
            } catch (e: Exception) {
                logger.warn("Failed to load media cache from $fileName", e)
            }
        }
    }

    private fun parseEntry(value: JsonElement, fileLastModified: Long): Entry? {
        val itemType = object : TypeToken<List<MediaItem>>() {}.type
        return when {
            // entries of older cache files are plain lists. The empty ones can't be trusted (they were also stored for
            // failing apis), so they are treated as expired and looked up again when they are asked for.
            value.isJsonArray -> {
                val items: List<MediaItem> = gson.fromJson(value, itemType)
                Entry(if (items.isEmpty()) 0 else fileLastModified, items)
            }
            value.isJsonObject -> Entry(
                value.asJsonObject["cachedAt"]?.asLong ?: fileLastModified,
                gson.fromJson(value.asJsonObject["items"], itemType) ?: emptyList()
            )
            else -> null
        }
    }

    fun save(force: Boolean = false) {
        synchronized(lock) {
            if (!dirty && !force) return
            try {
                entries.entries.removeIf { isObsolete(it.value) }
                val file = File(fileName).absoluteFile
                file.parentFile?.mkdirs()
                // a kill while writing (the restart of a deploy) must not leave a broken file, which would drop the
                // whole cache on the next start: written next to it first, then moved over it in one step
                val temporary = File(file.parentFile, file.name + ".tmp")
                temporary.bufferedWriter().use { gson.toJson(entries, it) }
                try {
                    Files.move(temporary.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
                } catch (e: AtomicMoveNotSupportedException) {
                    Files.move(temporary.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
                }
                dirty = false
            } catch (e: Exception) {
                logger.warn("Failed to save media cache to $fileName", e)
            }
        }
    }

    /** [oldestCachedAt] is null without entries which were cached at a known time (legacy empty ones have 0). */
    data class Statistics(val entries: Int, val maxEntries: Int, val expiredEntries: Int, val items: Int, val oldestCachedAt: Long?)

    fun statistics(): Statistics {
        val entries = entries.values.toList()
        return Statistics(
            entries = entries.size,
            maxEntries = maxEntries,
            expiredEntries = entries.count { isExpired(it) },
            items = entries.sumOf { it.items.size },
            oldestCachedAt = entries.map { it.cachedAt }.filter { it > 0 }.minOrNull()
        )
    }

    /**
     * Removes all cached media items, in memory and on disk. Returns the number of removed cache entries.
     */
    fun clear(): Int {
        synchronized(lock) {
            val removedEntries = entries.size
            entries.clear()
            listOf(File(fileName), File("$fileName.json")).filter { it.isFile }.forEach { file ->
                if (!file.delete()) {
                    logger.warn("Failed to delete media cache file ${file.path}")
                }
            }
            dirty = false
            return removedEntries
        }
    }

    /**
     * The cached results of [key], or what [compute] fetches if there are none or they are older than their ttl. If
     * that fails ([FetchResult.complete] false), the old results are used until the next try, and nothing is cached:
     * an outage doesn't stick. [FetchResult.complete] is false if the services failed and nothing was cached.
     */
    internal fun lookUp(key: MediaCacheKey, compute: () -> FetchResult): FetchResult {
        val cached = entries[key.text]
        if (cached != null && !isExpired(cached)) {
            return FetchResult(cached.items)
        }
        fetches.incrementAndGet()
        val fetched = compute()
        if (!fetched.complete) {
            return cached?.let { FetchResult(it.items) } ?: fetched
        }
        put(key, fetched.items)
        return fetched
    }

    fun put(key: MediaCacheKey, results: List<MediaItem>) {
        entries[key.text] = Entry(clock(), results)
        dirty = true
        val excess = entries.size - maxEntries
        if (excess > 0) {
            // a tenth more than needed goes, so the cache is not sorted again on every put once it is full
            entries.entries.filter { it.key != key.text }.sortedBy { it.value.cachedAt }.take(excess + maxEntries / 10).forEach { entries.remove(it.key) }
        }
    }
}
