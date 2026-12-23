package boat.subtitles

import boat.core.LoggerDelegate
import com.google.gson.Gson
import java.io.File
import java.time.Instant

/**
 * The subtitles still to download and the ones downloaded (or rejected after syncing), by the path of their video below
 * the library root. Kept in the [store] (MongoDB): it isn't a cache, a lost record of what was downloaded would cost
 * downloads of the daily limit again. All of it is in memory as well, the page asks about every video it lists; every
 * change is written through, so a restart, also while the queue waits for the next day, goes on where it was.
 *
 * The queue was kept in a file in `CACHE_DIR` before: a [legacyFile] is taken over once into an empty store and
 * renamed to `….migrated`.
 */
class SubtitleDownloadQueue(private val store: SubtitleDownloadStore, legacyFile: File? = null) {

    /**
     * The subtitle [fileId] of OpenSubtitles for the video at [relativePath] in [language], or the one at [url] of
     * another [provider] ([SubtitleProvider.name]). [sync]: it was found by id, not by the hash of the video, and is
     * synced to it before it is kept ([SubtitleSync]).
     */
    data class Item(
        val relativePath: String,
        val language: String,
        val fileId: Long?,
        val hearingImpaired: Boolean,
        val sync: Boolean = false,
        val provider: String? = null,
        val url: String? = null,
    )

    /**
     * A subtitle written next to its video, [fileName] in the folder of the video. [fit] how well it lay on the speech
     * after syncing (0..1, null if it wasn't synced). [rejected] why a synced one wasn't kept: then nothing was written
     * and it isn't downloaded again.
     */
    data class Downloaded(
        val language: String,
        val fileName: String,
        val at: Long,
        val fit: Double? = null,
        val rejected: String? = null,
    )

    private val lock = Any()
    private val items = ArrayList<Item>()
    private val downloaded = HashMap<String, List<Downloaded>>()
    private var lastQueuedAt = 0L
    private var state = SubtitleDownloadState()

    init {
        load()
        legacyFile?.takeIf { it.isFile }?.let(::takeOver)
    }

    private fun load() {
        try {
            val records = store.records()
            records.filter { it.queuedAt != null }.sortedBy { it.queuedAt }.forEach { items.add(it.item()) }
            records.filter { it.queuedAt == null }.groupBy { it.relativePath }.forEach { (path, list) ->
                downloaded[path] = list.map { Downloaded(it.language, it.fileName.orEmpty(), it.at ?: 0, it.fit, it.rejected) }
            }
            lastQueuedAt = records.mapNotNull { it.queuedAt }.maxOrNull() ?: 0
            store.state()?.let { state = it }
        } catch (e: Exception) {
            logger.error("the subtitle download queue can't be read from MongoDB, starting empty: {}", e.message)
        }
    }

    private class LegacyContent(
        val version: Int,
        val items: List<Item>?,
        val downloaded: Map<String, List<Downloaded>>?,
        val resumeAt: Long?,
        val paused: Boolean?,
        val resetAt: Long?,
    )

    /** The queue of the file it was kept in before, into the store if that is empty; the file is renamed. */
    private fun takeOver(file: File) {
        synchronized(lock) {
            if (items.isNotEmpty() || downloaded.isNotEmpty()) return
            val content = runCatching { file.bufferedReader().use { gson.fromJson(it, LegacyContent::class.java) } }.getOrNull()
            if (content == null || content.version != LEGACY_VERSION) {
                logger.warn("the old subtitle download queue {} can't be read, it isn't taken over", file)
                return
            }
            try {
                val records = content.downloaded.orEmpty().flatMap { (path, list) ->
                    list.map { SubtitleDownloadRecord(SubtitleDownloadRecord.id(path, it.language), path, it.language, 0, false,
                        fileName = it.fileName, at = it.at, fit = it.fit, rejected = it.rejected) }
                } + content.items.orEmpty().map { record(it, ++lastQueuedAt) }
                store.insert(records)
                state = SubtitleDownloadState(resumeAt = content.resumeAt, paused = content.paused == true, resetAt = content.resetAt)
                store.save(state)
                items.addAll(content.items.orEmpty())
                downloaded.putAll(content.downloaded.orEmpty())
                file.renameTo(File(file.parentFile, file.name + ".migrated"))
                logger.info("took over {} queued and {} downloaded subtitles from {}", items.size, downloaded.values.sumOf { it.size }, file)
            } catch (e: Exception) {
                logger.error("the old subtitle download queue {} can't be taken over: {}", file, e.message)
            }
        }
    }

    private fun SubtitleDownloadRecord.item() = Item(relativePath, language, fileId, hearingImpaired, sync, provider, url)

    private fun record(item: Item, queuedAt: Long) = SubtitleDownloadRecord(
        SubtitleDownloadRecord.id(item.relativePath, item.language), item.relativePath, item.language, item.fileId,
        item.hearingImpaired, item.sync, queuedAt = queuedAt, provider = item.provider, url = item.url,
    )

    /** A change in memory, then written to the store; a failed write is logged, the queue goes on. */
    private fun <T> change(write: () -> Unit = {}, block: () -> T): T = synchronized(lock) {
        block().also {
            try {
                write()
            } catch (e: Exception) {
                logger.warn("the subtitle download queue can't be written to MongoDB: {}", e.message)
            }
        }
    }

    /** Adds the [new] items whose video and language are neither queued nor downloaded, how many were added. */
    fun add(new: List<Item>): Int {
        var added: List<Item> = emptyList()
        return change({ store.insert(added.map { record(it, ++lastQueuedAt) }) }) {
            val known = items.map { it.relativePath to it.language }.toHashSet()
            added = new.filter { item ->
                downloaded[item.relativePath].orEmpty().none { it.language == item.language } && known.add(item.relativePath to item.language)
            }
            items.addAll(added)
            added.size
        }
    }

    /** The next item to download which is [eligible], null if there is none. */
    fun next(eligible: (Item) -> Boolean = { true }): Item? = synchronized(lock) { items.firstOrNull(eligible) }

    /** Whether an item which is [eligible] is queued. */
    fun any(eligible: (Item) -> Boolean): Boolean = synchronized(lock) { items.any(eligible) }

    private fun finish(item: Item, result: Downloaded) {
        change({
            store.save(record(item, 0).copy(queuedAt = null, fileName = result.fileName, at = result.at, fit = result.fit, rejected = result.rejected))
        }) {
            items.remove(item)
            downloaded[item.relativePath] = downloaded[item.relativePath].orEmpty().filter { it.language != item.language } + result
        }
    }

    /** The [item] was written as [fileName] (or a file of that name was there already), [fit] if it was synced. */
    fun done(item: Item, fileName: String, at: Instant, fit: Double? = null) =
        finish(item, Downloaded(item.language, fileName, at.toEpochMilli(), fit))

    /** The synced [item] didn't fit its video ([reason]), it isn't kept nor downloaded again. */
    fun rejected(item: Item, reason: String, fit: Double?, at: Instant) =
        finish(item, Downloaded(item.language, "", at.toEpochMilli(), fit, reason))

    /** The [item] goes to the end of the queue, the others first. */
    fun requeue(item: Item) {
        var moved = false
        change({ if (moved) store.save(record(item, ++lastQueuedAt)) }) {
            moved = items.remove(item)
            if (moved) items.add(item)
        }
    }

    /** The video of the [item] is at [relativePath] now, it stays where it is in the queue unless it is queued there already. */
    fun move(item: Item, relativePath: String) {
        val moved = item.copy(relativePath = relativePath)
        var isNew = false
        change({
            store.delete(listOf(SubtitleDownloadRecord.id(item.relativePath, item.language)))
            if (isNew) store.save(record(moved, ++lastQueuedAt))
        }) {
            val index = items.indexOf(item)
            isNew = index >= 0 && items.none { it.relativePath == relativePath && it.language == item.language } &&
                    downloaded[relativePath].orEmpty().none { it.language == item.language }
            if (isNew) items[index] = moved else items.remove(item)
        }
    }

    /** The [item] can't be downloaded (the video or the subtitle is gone), it leaves the queue. */
    fun drop(item: Item) {
        change({ store.delete(listOf(SubtitleDownloadRecord.id(item.relativePath, item.language))) }) { items.remove(item) }
    }

    fun clear() {
        var ids: List<String> = emptyList()
        change({ store.delete(ids); store.save(state) }) {
            ids = items.map { SubtitleDownloadRecord.id(it.relativePath, it.language) }
            items.clear()
            state = state.copy(resumeAt = null, onlyOpenSubtitlesWaits = false)
        }
    }

    val size: Int get() = synchronized(lock) { items.size }

    fun isQueued(relativePath: String, language: String): Boolean =
        synchronized(lock) { items.any { it.relativePath == relativePath && it.language == language } }

    /** The languages queued for each video. */
    fun languages(): Map<String, Set<String>> = synchronized(lock) { items.groupBy({ it.relativePath }, { it.language }).mapValues { it.value.toSet() } }

    /** The first [limit] items of the queue, the next one first. */
    fun firstQueued(limit: Int): List<Item> = synchronized(lock) { items.take(limit) }

    /** The last [limit] subtitles downloaded or rejected, by the path of their video, the latest first. */
    fun lastDownloaded(limit: Int): List<Pair<String, Downloaded>> = synchronized(lock) {
        downloaded.flatMap { (path, list) -> list.map { path to it } }.sortedByDescending { it.second.at }.take(limit)
    }

    /** The subtitles downloaded for the video at [relativePath]. */
    fun downloaded(relativePath: String): List<Downloaded> = synchronized(lock) { downloaded[relativePath].orEmpty() }

    /** The subtitles written, the rejected ones left out. */
    val downloadedCount: Int get() = synchronized(lock) { downloaded.values.sumOf { list -> list.count { it.rejected == null } } }

    /** The videos with a subtitle which was rejected after syncing, with the languages of those. */
    fun rejectedLanguages(): Map<String, List<String>> = synchronized(lock) {
        downloaded.mapValues { (_, list) -> list.filter { it.rejected != null }.map { it.language } }.filterValues { it.isNotEmpty() }
    }

    /** The synced subtitles which didn't fit their video. */
    val rejectedCount: Int get() = synchronized(lock) { downloaded.values.sumOf { list -> list.count { it.rejected != null } } }

    private fun changeState(update: (SubtitleDownloadState) -> SubtitleDownloadState) =
        change({ store.save(state) }) { state = update(state) }

    /** When the queue goes on by itself (the daily limit renewed, a break after failures), null for right away. */
    var resumeAt: Instant?
        get() = synchronized(lock) { state.resumeAt?.let(Instant::ofEpochMilli) }
        set(value) = changeState { it.copy(resumeAt = value?.toEpochMilli()) }

    /** Whether [resumeAt] is only the wait for the daily limit of OpenSubtitles, the other providers have none. */
    var onlyOpenSubtitlesWaits: Boolean
        get() = synchronized(lock) { state.onlyOpenSubtitlesWaits }
        set(value) = changeState { it.copy(onlyOpenSubtitlesWaits = value) }

    /** Stopped by the admin: it only goes on when asked. */
    var paused: Boolean
        get() = synchronized(lock) { state.paused }
        set(value) = changeState { it.copy(paused = value) }

    /** When OpenSubtitles last said the daily limit renews, for a refusal which doesn't say. */
    var resetAt: Instant?
        get() = synchronized(lock) { state.resetAt?.let(Instant::ofEpochMilli) }
        set(value) = changeState { it.copy(resetAt = value?.toEpochMilli()) }

    companion object {
        private val logger by LoggerDelegate()
        private val gson = Gson()

        private const val LEGACY_VERSION = 1
        const val FILE_NAME = "subtitleDownloads.json"

        /** The file the queue was kept in before, in `CACHE_DIR` or the working directory. */
        fun file(cacheDir: String?): File = cacheDir?.takeIf { it.isNotBlank() }?.let { File(it, FILE_NAME) } ?: File(FILE_NAME)
    }
}
