package boat.subtitles

import boat.core.AtomicFile
import boat.core.LoggerDelegate
import com.google.gson.Gson
import java.io.File
import java.time.Instant

/**
 * The subtitles still to download and the ones downloaded, by the path of their video below the library root. Kept in
 * [file] (null only in memory) after every change, so a restart, also while the queue waits for the next day, goes on
 * where it was.
 */
class SubtitleDownloadQueue(private val file: File?) {

    /**
     * The subtitle [fileId] of OpenSubtitles for the video at [relativePath] in [language]. [sync]: it was found by id,
     * not by the hash of the video, and is synced to it before it is kept ([SubtitleSync]).
     */
    data class Item(
        val relativePath: String,
        val language: String,
        val fileId: Long,
        val hearingImpaired: Boolean,
        val sync: Boolean = false,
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

    private class Content(
        val version: Int,
        val items: List<Item>?,
        val downloaded: Map<String, List<Downloaded>>?,
        val resumeAt: Long?,
        val paused: Boolean?,
        val resetAt: Long?,
    )

    private val lock = Any()
    private var items = ArrayList<Item>()
    private var downloaded = HashMap<String, List<Downloaded>>()
    private var resumeAtMillis: Long? = null
    private var isPaused = false
    private var resetAtMillis: Long? = null

    init {
        load()
    }

    private fun load() {
        val source = file?.takeIf { it.isFile } ?: return
        try {
            val content = source.bufferedReader().use { gson.fromJson(it, Content::class.java) } ?: return
            if (content.version != VERSION) return
            items = ArrayList(content.items.orEmpty())
            downloaded = HashMap(content.downloaded.orEmpty())
            resumeAtMillis = content.resumeAt
            isPaused = content.paused == true
            resetAtMillis = content.resetAt
        } catch (e: Exception) {
            logger.warn("the subtitle download queue {} can't be read, starting empty: {}", source, e.message)
        }
    }

    private fun save() {
        val target = file ?: return
        try {
            AtomicFile.write(target) { gson.toJson(Content(VERSION, items, downloaded, resumeAtMillis, isPaused, resetAtMillis), it) }
        } catch (e: Exception) {
            logger.warn("the subtitle download queue can't be written to {}: {}", target, e.message)
        }
    }

    private fun <T> change(block: () -> T): T = synchronized(lock) { block().also { save() } }

    /** Adds the [new] items whose video and language are neither queued nor downloaded, how many were added. */
    fun add(new: List<Item>): Int = change {
        val known = items.map { it.relativePath to it.language }.toHashSet()
        val added = new.filter { item ->
            downloaded[item.relativePath].orEmpty().none { it.language == item.language } && known.add(item.relativePath to item.language)
        }
        items.addAll(added)
        added.size
    }

    /** The next item to download, null if the queue is empty. */
    fun next(): Item? = synchronized(lock) { items.firstOrNull() }

    /** The [item] was written as [fileName] (or a file of that name was there already), [fit] if it was synced. */
    fun done(item: Item, fileName: String, at: Instant, fit: Double? = null) = change {
        items.remove(item)
        downloaded[item.relativePath] = downloaded[item.relativePath].orEmpty().filter { it.language != item.language } +
                Downloaded(item.language, fileName, at.toEpochMilli(), fit)
    }

    /** The synced [item] didn't fit its video ([reason]), it isn't kept nor downloaded again. */
    fun rejected(item: Item, reason: String, fit: Double?, at: Instant) = change {
        items.remove(item)
        downloaded[item.relativePath] = downloaded[item.relativePath].orEmpty().filter { it.language != item.language } +
                Downloaded(item.language, "", at.toEpochMilli(), fit, reason)
    }

    /** The [item] goes to the end of the queue, the others first. */
    fun requeue(item: Item) = change { if (items.remove(item)) items.add(item) }

    /** The [item] can't be downloaded (the video or the subtitle is gone), it leaves the queue. */
    fun drop(item: Item) = change { items.remove(item) }

    fun clear() = change { items.clear(); resumeAtMillis = null }

    val size: Int get() = synchronized(lock) { items.size }

    fun isQueued(relativePath: String, language: String): Boolean =
        synchronized(lock) { items.any { it.relativePath == relativePath && it.language == language } }

    /** The subtitles downloaded for the video at [relativePath]. */
    fun downloaded(relativePath: String): List<Downloaded> = synchronized(lock) { downloaded[relativePath].orEmpty() }

    /** The subtitles written, the rejected ones left out. */
    val downloadedCount: Int get() = synchronized(lock) { downloaded.values.sumOf { list -> list.count { it.rejected == null } } }

    /** The synced subtitles which didn't fit their video. */
    val rejectedCount: Int get() = synchronized(lock) { downloaded.values.sumOf { list -> list.count { it.rejected != null } } }

    /** When the queue goes on by itself (the daily limit renewed, a break after failures), null for right away. */
    var resumeAt: Instant?
        get() = synchronized(lock) { resumeAtMillis?.let(Instant::ofEpochMilli) }
        set(value) = change { resumeAtMillis = value?.toEpochMilli() }

    /** Stopped by the admin: it only goes on when asked. */
    var paused: Boolean
        get() = synchronized(lock) { isPaused }
        set(value) = change { isPaused = value }

    /** When OpenSubtitles last said the daily limit renews, for a refusal which doesn't say. */
    var resetAt: Instant?
        get() = synchronized(lock) { resetAtMillis?.let(Instant::ofEpochMilli) }
        set(value) = change { resetAtMillis = value?.toEpochMilli() }

    companion object {
        private val logger by LoggerDelegate()
        private val gson = Gson()

        private const val VERSION = 1
        const val FILE_NAME = "subtitleDownloads.json"

        /** The queue file in `CACHE_DIR`, in the working directory if it isn't set. */
        fun file(cacheDir: String?): File = cacheDir?.takeIf { it.isNotBlank() }?.let { File(it, FILE_NAME) } ?: File(FILE_NAME)
    }
}
