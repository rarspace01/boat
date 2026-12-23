package boat.core

import com.google.gson.Gson
import com.google.gson.JsonParser
import com.mongodb.client.model.BulkWriteOptions
import com.mongodb.client.model.DeleteOneModel
import com.mongodb.client.model.Filters
import com.mongodb.client.model.ReplaceOneModel
import com.mongodb.client.model.ReplaceOptions
import com.mongodb.client.model.WriteModel
import org.bson.Document
import org.springframework.data.mongodb.core.MongoTemplate
import java.io.File

/** Where a [StoredCache] keeps its entries. */
interface CacheStore<T> {
    fun load(): Map<String, T>

    /** Writes the [changed] entries and removes the [removed] ones, doing it again does no harm. */
    fun write(changed: Map<String, T>, removed: Collection<String>)

    /** Removes all entries, also those another boat wrote. */
    fun clear()
}

/**
 * The entries in a [collection] of MongoDB, one document each: its key as `_id`, the [version] and the value as Gson
 * writes it. Entries of an older [version] are dropped.
 */
class MongoCacheStore<T : Any>(
    private val template: MongoTemplate,
    private val collection: String,
    private val version: Int,
    private val type: Class<T>,
) : CacheStore<T> {
    override fun load(): Map<String, T> {
        val documents = template.getCollection(collection)
        documents.deleteMany(Filters.lt(VERSION, version))
        return documents.find(Filters.eq(VERSION, version)).associate {
            it.getString(ID) to gson.fromJson(it.get(VALUE, Document::class.java).toJson(), type)
        }
    }

    override fun write(changed: Map<String, T>, removed: Collection<String>) {
        val writes: List<WriteModel<Document>> = changed.map { (key, value) ->
            val document = Document(ID, key).append(VERSION, version).append(VALUE, Document.parse(gson.toJson(value)))
            ReplaceOneModel(Filters.eq(ID, key), document, ReplaceOptions().upsert(true))
        } + removed.map { DeleteOneModel(Filters.eq(ID, it)) }
        if (writes.isNotEmpty()) template.getCollection(collection).bulkWrite(writes, BulkWriteOptions().ordered(false))
    }

    override fun clear() {
        template.getCollection(collection).deleteMany(Document())
    }

    private companion object {
        val gson = Gson()
        const val ID = "_id"
        const val VERSION = "version"
        const val VALUE = "value"
    }
}

/** The [file] a [StoredCache] was kept in before it was in MongoDB, [parse] throws if it can't be read. */
class LegacyCacheFile<T : Any>(val file: File, private val parse: (File) -> Map<String, T>) {
    fun read(): Map<String, T> = parse(file)

    companion object {
        /** A [file] with a version and the values by their key in [property]. Nothing is taken from another [version]. */
        fun <T : Any> versioned(file: File, property: String, version: Int, type: Class<T>) = LegacyCacheFile(file) {
            val content = file.bufferedReader().use { JsonParser.parseReader(it) }.asJsonObject
            val entries = content.getAsJsonObject(property)?.takeIf { content["version"]?.asInt == version }
            val gson = Gson()
            entries?.entrySet().orEmpty().associate { (key, value) -> key to gson.fromJson(value, type) }
        }
    }
}

/**
 * A cache which outlives a restart. All of it is in memory (the pages ask about every video they list), read from the
 * [store] when it is first used. Changes are written together every [saveEvery] and on [save]: one request each would
 * be slow in a run over the whole library (a free Atlas cluster allows 100 operations a second). A kill only loses what
 * wasn't written yet, which is looked up again. What can't be written stays to be written the next time; what can't be
 * read is an error, not an empty cache, else everything would be looked up again.
 *
 * A [legacy] file is taken over once and renamed to `….migrated`. Without a [store] it is only in memory.
 */
class StoredCache<T : Any>(
    private val name: String,
    private val store: CacheStore<T>?,
    private val saveEvery: Int,
    private val legacy: LegacyCacheFile<T>? = null,
    private val isUsable: (T) -> Boolean = { true },
) {
    private val lock = Any()
    /** Held while writing, so the writes keep their order, but reading doesn't wait for MongoDB ([lock]). */
    private val saveLock = Any()
    private var entries: MutableMap<String, T>? = null
    private val unsaved = HashSet<String>()
    private var changesSinceSave = 0

    private fun loaded(): MutableMap<String, T> = entries ?: load().also { entries = it }

    private fun load(): MutableMap<String, T> {
        val loaded = HashMap(store?.load().orEmpty().filterValues(isUsable))
        legacy?.takeIf { it.file.isFile }?.let { takeOver(it, loaded) }
        return loaded
    }

    /** Also into a store with entries: a takeover which was interrupted goes on, what the store has is newer. */
    private fun takeOver(legacy: LegacyCacheFile<T>, loaded: MutableMap<String, T>) {
        val file = legacy.file.absoluteFile
        val added = try {
            legacy.read().filter { (key, value) -> key !in loaded && isUsable(value) }
        } catch (e: Exception) {
            logger.warn("the old {} {} can't be read, it isn't taken over: {}", name, file, e.message)
            return
        }
        loaded.putAll(added)
        try {
            store?.write(added, emptyList())
            if (file.renameTo(File(file.parentFile, file.name + ".migrated"))) logger.info("took over {} entries of the {} from {}", added.size, name, file)
            else logger.warn("took over {} entries of the {}, but {} can't be renamed", added.size, name, file)
        } catch (e: Exception) {
            // the file stays, it is taken over at the next start
            logger.warn("the old {} {} can't be taken over yet: {}", name, file, e.message)
        }
    }

    val size: Int get() = synchronized(lock) { loaded().size }

    operator fun get(key: String): T? = synchronized(lock) { loaded()[key] }

    /** A copy of all entries as they are now. */
    fun all(): Map<String, T> = synchronized(lock) { HashMap(loaded()) }

    /** Removes all entries, how many there were. */
    fun clear(): Int = synchronized(saveLock) {
        val removed = synchronized(lock) {
            loaded().keys.toList().also {
                loaded().clear()
                unsaved.clear()
            }
        }
        try {
            store?.clear()
        } catch (e: Exception) {
            logger.warn("the {} can't be cleared in MongoDB, it is tried again with the next entries: {}", name, e.message)
            synchronized(lock) { unsaved += removed }
        }
        removed.size
    }

    fun put(key: String, value: T) {
        val isDue = synchronized(lock) {
            loaded()[key] = value
            unsaved += key
            (++changesSinceSave >= saveEvery).also { if (it) changesSinceSave = 0 }
        }
        if (isDue) save()
    }

    fun remove(key: String) {
        synchronized(lock) { if (loaded().remove(key) != null) unsaved += key }
    }

    fun removeIf(condition: (String) -> Boolean) {
        // the condition may look at the files, reading doesn't wait for that
        val removed = synchronized(lock) { loaded().keys.toList() }.filter(condition)
        synchronized(lock) {
            loaded().keys.removeAll(removed.toSet())
            unsaved += removed
        }
    }

    fun save() {
        if (store == null) return
        synchronized(saveLock) {
            val changed = HashMap<String, T>()
            val removed = ArrayList<String>()
            synchronized(lock) {
                val current = entries ?: return
                unsaved.forEach { key -> current[key]?.let { changed[key] = it } ?: removed.add(key) }
                unsaved.clear()
                changesSinceSave = 0
            }
            if (changed.isEmpty() && removed.isEmpty()) return
            try {
                store.write(changed, removed)
            } catch (e: Exception) {
                logger.warn("the {} can't be written to MongoDB, it is tried again with the next entries: {}", name, e.message)
                synchronized(lock) {
                    unsaved += changed.keys
                    unsaved += removed
                }
            }
        }
    }

    private companion object {
        val logger by LoggerDelegate()
    }
}
