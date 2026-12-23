package boat.media

import boat.core.BoatSettings
import boat.core.CacheStore
import boat.core.LegacyCacheFile
import boat.core.MongoCacheStore
import boat.core.StoredCache
import com.google.gson.Gson
import com.google.gson.JsonElement
import com.google.gson.reflect.TypeToken
import org.springframework.data.mongodb.core.MongoTemplate
import java.io.File
import java.util.Objects
import java.util.concurrent.TimeUnit

/**
 * What the services found. [complete] is false if one of them failed (no answer, not "found nothing"), such
 * results are never cached.
 */
internal class FetchResult(val items: List<MediaItem>, val complete: Boolean = true)

/**
 * What TMDB and TVDB answered, by [MediaCacheKey], kept in the [store] (MongoDB, null only in memory) so a restart
 * doesn't ask again, see [StoredCache]. Found results are kept [foundTtlDays], searches without a result
 * [notFoundTtlDays]. There is no maximum of entries: those nobody asks for any more are dropped after twice that time.
 * The [legacyFile] it was kept in before is taken over once.
 */
class MediaCache(
    store: CacheStore<Entry>? = null,
    legacyFile: File? = null,
    settings: BoatSettings = BoatSettings(),
) {
    companion object {
        private const val VERSION = 1
        private const val SAVE_EVERY = 500
        const val COLLECTION = "media_lookups"
        const val FILE_NAME = "mediaProxyCache"

        fun store(template: MongoTemplate): CacheStore<Entry> = MongoCacheStore(template, COLLECTION, VERSION, Entry::class.java)

        /** The file it was kept in before, in [cacheDir] (`CACHE_DIR`) or the working directory; it may end with ".json". */
        internal fun file(cacheDir: String?): File {
            val file = cacheDir?.takeIf { it.isNotBlank() }?.let { File(it, FILE_NAME) } ?: File(FILE_NAME)
            return if (file.isFile) file else File(file.path + ".json").takeIf { it.isFile } ?: file
        }

        private fun parse(file: File): Map<String, Entry> {
            val json = file.readText().takeIf { it.isNotBlank() } ?: return emptyMap()
            val loaded: Map<String, JsonElement> = Gson().fromJson(json, object : TypeToken<Map<String, JsonElement>>() {}.type)
            return loaded.mapNotNull { (key, value) -> parseEntry(value, file.lastModified())?.let { key to it } }.toMap()
        }

        private fun parseEntry(value: JsonElement, fileLastModified: Long): Entry? {
            val gson = Gson()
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
    }

    /** The results of a search and when they were looked up (epoch millis). */
    data class Entry(val cachedAt: Long, val items: List<MediaItem>)

    /** By [MediaCacheKey.text]. */
    private val cache = StoredCache("media cache", store, SAVE_EVERY, legacyFile?.let { LegacyCacheFile(it, ::parse) }) { Objects.nonNull(it.items) }

    /** A copy of all entries, by [MediaCacheKey.text]. */
    internal val entries: Map<String, Entry> get() = cache.all()
    internal var clock: () -> Long = System::currentTimeMillis

    /** How many [lookUp]s weren't in the cache since the start, they asked TMDB/TVDB. */
    internal val fetches = java.util.concurrent.atomic.AtomicInteger()

    /** Days after which cached results are looked up again, 0 keeps them forever (e.g. for local rename test runs). */
    internal var foundTtlDays: Long = settings.mediaCacheTtlDays

    /** Same for searches without a result, which are short lived because titles get added to the databases. */
    internal var notFoundTtlDays: Long = settings.mediaCacheNotFoundTtlDays

    /** How many lookups are cached, e.g. to tell that the cache was found. */
    val size: Int get() = cache.size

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
        fun itemsOf(index: IdIndex) = index.keysById[id].orEmpty().flatMap { key -> cache[key]?.items.orEmpty().filter { it.id == id } }
        idIndex.takeIf { it.entryCount == cache.size }?.let { index -> itemsOf(index).takeIf { it.isNotEmpty() }?.let { return it } }
        val entries = entries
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

    /** Writes what changed, without the entries nobody asked for any more. */
    fun save() {
        val obsolete = entries.filterValues(::isObsolete).keys
        if (obsolete.isNotEmpty()) cache.removeIf { it in obsolete }
        cache.save()
    }

    /** [oldestCachedAt] is null without entries which were cached at a known time (legacy empty ones have 0). */
    data class Statistics(val entries: Int, val expiredEntries: Int, val items: Int, val oldestCachedAt: Long?)

    fun statistics(): Statistics {
        val entries = entries.values.toList()
        return Statistics(
            entries = entries.size,
            expiredEntries = entries.count { isExpired(it) },
            items = entries.sumOf { it.items.size },
            oldestCachedAt = entries.map { it.cachedAt }.filter { it > 0 }.minOrNull()
        )
    }

    /** Removes all cached media items, in memory and in the store. Returns the number of removed cache entries. */
    fun clear(): Int = cache.clear()

    /**
     * The cached results of [key], or what [compute] fetches if there are none or they are older than their ttl. If
     * that fails ([FetchResult.complete] false), the old results are used until the next try, and nothing is cached:
     * an outage doesn't stick. [FetchResult.complete] is false if the services failed and nothing was cached.
     */
    internal fun lookUp(key: MediaCacheKey, compute: () -> FetchResult): FetchResult {
        val cached = cache[key.text]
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

    fun put(key: MediaCacheKey, results: List<MediaItem>) = put(key.text, Entry(clock(), results))

    internal fun put(key: String, entry: Entry) = cache.put(key, entry)
}
