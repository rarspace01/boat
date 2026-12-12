package boat.utilities

import java.time.Duration
import java.util.concurrent.locks.ReentrantLock

/**
 * One value which is loaded again once it is older than its [ttl]. The ttl may depend on the value, e.g. a success is
 * kept longer than a failure. [nanoTime] is replaceable in tests.
 */
class Expiring<T>(
    private val nanoTime: () -> Long = System::nanoTime,
    private val ttl: (T) -> Duration,
) {
    constructor(ttl: Duration, nanoTime: () -> Long = System::nanoTime) : this(nanoTime, { ttl })

    private class Entry<T>(val loadedAt: Long, val value: T)

    @Volatile
    private var entry: Entry<T>? = null
    private val loading = ReentrantLock()

    private fun fresh(): Entry<T>? = entry?.takeIf { nanoTime() - it.loadedAt < ttl(it.value).toNanos() }

    /** The kept value, or [load]ed now if there is none or it expired. Callers at the same time may load it both. */
    fun get(load: () -> T): T {
        fresh()?.let { return it.value }
        return load().also { entry = Entry(nanoTime(), it) }
    }

    /**
     * Like [get], but only one caller loads at a time: while it does, the others get the last value even if it expired,
     * or [whileLoading] if there is none yet. For loads which can hang, e.g. a remote which doesn't answer.
     */
    fun getOrLast(whileLoading: T, load: () -> T): T {
        fresh()?.let { return it.value }
        if (!loading.tryLock()) {
            val last = entry
            return if (last != null) last.value else whileLoading
        }
        try {
            fresh()?.let { return it.value }
            return load().also { entry = Entry(nanoTime(), it) }
        } finally {
            loading.unlock()
        }
    }

    /** The next [get] loads again. */
    fun forget() {
        entry = null
    }
}
