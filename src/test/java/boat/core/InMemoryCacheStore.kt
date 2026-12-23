package boat.core

/** The [CacheStore] in memory: [writes] counts the operations. */
internal class InMemoryCacheStore<T> : CacheStore<T> {
    val entries = LinkedHashMap<String, T>()
    var writes = 0
    var isFailing = false

    override fun load(): Map<String, T> {
        check(!isFailing) { "MongoDB is down" }
        return entries.toMap()
    }

    override fun write(changed: Map<String, T>, removed: Collection<String>) {
        check(!isFailing) { "MongoDB is down" }
        writes++
        entries.putAll(changed)
        entries.keys.removeAll(removed.toSet())
    }

    override fun clear() {
        check(!isFailing) { "MongoDB is down" }
        entries.clear()
    }
}
