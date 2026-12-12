package boat.utilities

import java.time.Duration
import java.util.concurrent.ConcurrentHashMap

/**
 * Values by key which are loaded again once they are older than [ttl], like [Expiring] for many keys. Only what a load
 * returns as not null is kept, so a failed lookup is tried again the next time. Expired entries are dropped once the
 * map has more than [maxEntries]. [millis] is replaceable in tests.
 */
class ExpiringMap<K : Any, V : Any>(
    private val ttl: Duration,
    private val maxEntries: Int = 10_000,
    private val millis: () -> Long = System::currentTimeMillis,
) {
    private class Entry<V>(val loadedAt: Long, val value: V)

    private val entries = ConcurrentHashMap<K, Entry<V>>()

    private fun Entry<V>.isFresh(now: Long) = now - loadedAt < ttl.toMillis()

    /** The kept value of [key], or [load]ed now if there is none or it expired. Callers at the same time may load it both. */
    fun get(key: K, load: () -> V?): V? {
        entries[key]?.takeIf { it.isFresh(millis()) }?.let { return it.value }
        val value = load() ?: return null
        entries[key] = Entry(millis(), value)
        if (entries.size > maxEntries) {
            val now = millis()
            entries.values.removeIf { !it.isFresh(now) }
        }
        return value
    }

    val size: Int get() = entries.size
}
