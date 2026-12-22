package boat.subtitles

import boat.core.BoatSettings
import boat.core.LoggerDelegate
import boat.rename.SubtitleDuplicates
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Service
import java.io.File
import java.nio.file.Files
import java.time.Instant
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs

/**
 * Checks how well the srt files which are in the library already fit the speech of their videos, with ffsubsync
 * ([SubtitleSync]). Nothing in the library is changed, the synced subtitle ffsubsync writes is thrown away. Only the
 * timing is checked, not the text. Forced subtitles are left out, they only cover a few lines, and the subtitles inside
 * a video aren't looked at.
 *
 * Each check reads the whole video, so they run one after the other in the background. The queue and the results are
 * kept in MongoDB ([SubtitleFitStore]): it goes on after a restart, and a subtitle isn't checked again while it and its
 * video are the same.
 */
@Service
class SubtitleFitService internal constructor(
    private val store: SubtitleFitStore,
    private val sync: SubtitleSync,
    private val library: () -> File?,
    private val minFit: () -> Double,
    private val executor: Executor,
    private val clock: () -> Instant,
) {
    @Autowired
    constructor(store: SubtitleFitStore, sync: SubtitleSync, settings: BoatSettings) : this(
        store,
        sync,
        { settings.rcloneDir?.let(::File)?.takeIf { it.isAbsolute && it.isDirectory } },
        { settings.subtitleSyncMinFitPercent / 100.0 },
        Executor { Thread.ofVirtual().start(it) },
        Instant::now,
    )

    /** What a check says about a subtitle, the worst first. */
    enum class Verdict {
        /** Doesn't lie on the speech however it is moved: made for another cut or another video. */
        POOR,

        /** The right subtitle with the wrong timing: it fits once it is moved or stretched. */
        SHIFTED,
        GOOD,

        /** Couldn't be checked. */
        FAILED,
    }

    private val lock = Any()
    private val records = LinkedHashMap<String, SubtitleFitRecord>()
    private val running = AtomicBoolean()

    @Volatile
    private var currentSubtitle: String? = null

    @Volatile
    private var listingFolder: String? = null

    @Volatile
    private var lastMessage: String? = null

    init {
        try {
            store.records().sortedBy { it.queuedAt }.forEach { records[it.id] = it }
        } catch (e: Exception) {
            logger.error("the checked subtitles can't be read from MongoDB: {}", e.message)
        }
    }

    /** Why nothing can be checked, null if it can. */
    val notConfiguredReason: String?
        get() = when {
            library() == null -> "RCLONEDIR is not a local folder"
            !sync.isAvailable -> "ffsubsync is not installed"
            else -> null
        }

    val isRunning: Boolean get() = running.get() || listingFolder != null

    /** The subtitle being checked. */
    val current: String? get() = currentSubtitle

    /** The folder whose subtitles are being listed. */
    val listing: String? get() = listingFolder

    /** What the last folder gave, or why the queue doesn't go on. */
    val message: String? get() = lastMessage

    val minimumFit: Double get() = minFit()

    val queued: Int get() = synchronized(lock) { records.values.count { it.queuedAt != null } }

    /** The checked subtitles in or below [folder] ("" for all), the worst first. */
    fun checked(folder: String = ""): List<SubtitleFitRecord> = synchronized(lock) {
        records.values.filter { it.queuedAt == null && isBelow(it.id, folder) }
    }.sortedWith(compareBy<SubtitleFitRecord> { verdict(it) }.thenBy { it.fit ?: 0.0 }.thenBy { it.id.lowercase() })

    fun verdict(record: SubtitleFitRecord): Verdict = when {
        record.fit == null -> Verdict.FAILED
        record.fit < minFit() -> Verdict.POOR
        abs(record.offsetSeconds ?: 0.0) > MAX_OFFSET_SECONDS || abs((record.scale ?: 1.0) - 1) > MAX_STRETCH -> Verdict.SHIFTED
        else -> Verdict.GOOD
    }

    /**
     * Queues the srt files in or below [folder] (a path below the library) which weren't checked yet or changed since,
     * and starts. Listing a folder of the mount may take a while, so that is done in the background too. False if
     * nothing can be checked, the folder isn't there or another one is being listed.
     */
    @Synchronized
    fun check(folder: String): Boolean {
        val root = library() ?: return false
        if (notConfiguredReason != null || listingFolder != null || !File(root, folder).isDirectory) return false
        listingFolder = folder
        executor.execute {
            try {
                val added = enqueue(root, folder)
                lastMessage = "$folder: $added subtitle(s) to check"
            } catch (e: Exception) {
                logger.error("the subtitles of {} can't be listed", folder, e)
                lastMessage = "$folder can't be listed: ${e.message}"
            } finally {
                listingFolder = null
            }
            start()
        }
        return true
    }

    private fun enqueue(root: File, folder: String): Int {
        var failure: Exception? = null
        val files = File(root, folder).walkTopDown().onFail { _, e -> failure = e }
            .filter { it.isFile }.map { it.relativeTo(root).invariantSeparatorsPath }.toList()
        // half a listing must not look like deleted subtitles
        failure?.let { throw it }
        val videos = SubtitleDuplicates.videosOf(files).filterKeys { path ->
            path.endsWith(".srt", ignoreCase = true) && !path.substringAfterLast('/').contains(".forced.", ignoreCase = true)
        }
        val known = synchronized(lock) { records.toMap() }
        val queuedAt = clock().toEpochMilli()
        val new = videos.entries.sortedBy { it.key.lowercase() }.mapNotNull { (subtitle, video) ->
            val before = known[subtitle]
            if (before != null && (before.queuedAt != null || before.problem == null && isUnchanged(root, before, video))) null
            else subtitle to video
        }.mapIndexed { index, (subtitle, video) -> SubtitleFitRecord(subtitle, video, queuedAt = queuedAt + index) }
        val gone = known.keys.filter { isBelow(it, folder) && it !in videos }
        synchronized(lock) {
            gone.forEach { records.remove(it) }
            // removed first: a subtitle which is checked again goes to the end
            new.forEach { records.remove(it.id); records[it.id] = it }
        }
        write { store.delete(gone); store.save(new) }
        return new.size
    }

    private fun isUnchanged(root: File, record: SubtitleFitRecord, video: String): Boolean {
        val subtitleFile = File(root, record.id)
        val videoFile = File(root, video)
        return record.video == video && record.subtitleSize == subtitleFile.length() && record.subtitleModified == subtitleFile.lastModified() &&
                record.videoSize == videoFile.length() && record.videoModified == videoFile.lastModified()
    }

    /** Empties the queue, the subtitle being checked is finished and the results are kept. */
    fun stop() {
        val removed = synchronized(lock) {
            records.values.filter { it.queuedAt != null && it.id != currentSubtitle }.map { it.id }.onEach { records.remove(it) }
        }
        write { store.delete(removed) }
    }

    /** Goes on with the queue after a restart, or once the library is there again. */
    @Scheduled(fixedDelay = 10 * 60 * 1000, initialDelay = 3 * 60 * 1000)
    fun resume() {
        if (queued > 0) start()
    }

    private fun start() {
        if (queued == 0 || !running.compareAndSet(false, true)) return
        executor.execute {
            val isDone = try {
                run()
            } catch (e: Exception) {
                logger.error("checking the subtitles failed", e)
                lastMessage = "checking the subtitles failed: ${e.message}"
                false
            } finally {
                currentSubtitle = null
                running.set(false)
            }
            // queued between the last look at the queue and the end of the run; after a problem [resume] tries again
            if (isDone) start()
        }
    }

    /** An unmounted library is an empty folder: its subtitles aren't gone, they wait. */
    private fun isLibraryThere(): Boolean = library()?.list()?.isNotEmpty() == true

    /** Works through the queue. False if it ended before the queue was empty. */
    private fun run(): Boolean {
        notConfiguredReason?.let { lastMessage = it; return false }
        while (true) {
            val next = synchronized(lock) {
                records.values.firstOrNull { it.queuedAt != null }.also { currentSubtitle = it?.id }
            } ?: return true
            if (!isLibraryThere()) {
                lastMessage = "the library is empty, is it mounted?"
                return false
            }
            val root = library() ?: return false
            val subtitle = File(root, next.id)
            val video = File(root, next.video)
            if (!subtitle.isFile || !video.isFile) {
                synchronized(lock) { records.remove(next.id) }
                write { store.delete(listOf(next.id)) }
                continue
            }
            val result = checkFile(next, subtitle, video)
            synchronized(lock) { records[result.id] = result }
            write { store.save(listOf(result)) }
        }
    }

    private fun checkFile(record: SubtitleFitRecord, subtitle: File, video: File): SubtitleFitRecord {
        // read before the check: a file replaced meanwhile is checked again
        val checked = record.copy(
            queuedAt = null, subtitleSize = subtitle.length(), subtitleModified = subtitle.lastModified(),
            videoSize = video.length(), videoModified = video.lastModified(),
        )
        val work = Files.createTempDirectory("boat-subtitle-fit").toFile()
        val result = try {
            sync.sync(video, subtitle, File(work, "synced.srt"))
        } finally {
            work.deleteRecursively()
        }
        val at = clock().toEpochMilli()
        return when (result) {
            is SyncResult.Synced -> checked.copy(at = at, fit = result.fit, offsetSeconds = result.offsetSeconds, scale = result.scale)
            is SyncResult.Failed -> checked.copy(at = at, problem = result.reason)
        }.also { logger.info("the subtitle {} is checked: {}, {}", it.id, verdict(it), result) }
    }

    /** A failed write is logged, the check goes on in memory. */
    private fun write(block: () -> Unit) {
        try {
            block()
        } catch (e: Exception) {
            logger.warn("the checked subtitles can't be written to MongoDB: {}", e.message)
        }
    }

    companion object {
        private val logger by LoggerDelegate()

        /** Less isn't noticed, and the start of the speech is only found that exactly. */
        internal const val MAX_OFFSET_SECONDS = 0.5

        /** ffsubsync tells three decimals; 24 instead of 23.976 frames a second is 0.001, 3.6 s an hour. */
        internal const val MAX_STRETCH = 0.0005

        private fun isBelow(path: String, folder: String) = folder.isEmpty() || path.startsWith("$folder/")
    }
}
