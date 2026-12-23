package boat.subtitles

import boat.core.BoatSettings
import boat.core.LoggerDelegate
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Service
import java.io.File
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.time.Instant
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Puts the srt files boat wrote next to the videos (downloaded or transcribed) into them ([SubtitleEmbedder]), one after
 * the other in the background, and deletes the file then: players would list the subtitle twice. Only those written
 * since boat does this, not what was in the library before. If it fails the file stays, which players take as well.
 * `SUBTITLE_EMBED=false` leaves all of them as files. The queue is kept in MongoDB.
 */
@Service
class SubtitleEmbedding internal constructor(
    private val store: SubtitleEmbedStore,
    private val library: () -> File?,
    private val isEnabled: () -> Boolean,
    private val executor: Executor,
    private val spokenLanguages: SpokenLanguages,
    private val embed: (video: File, subtitle: File, language: String, hearingImpaired: Boolean, note: VideoNote?) -> SubtitleEmbedder.Result,
    private val clock: () -> Instant = Instant::now,
) {
    @Autowired
    constructor(store: SubtitleEmbedStore, settings: BoatSettings, spokenLanguages: SpokenLanguages) : this(
        store,
        { settings.rcloneDir?.let(::File)?.takeIf { it.isAbsolute && it.isDirectory } },
        { settings.subtitleEmbed },
        Executor { Thread.ofVirtual().start(it) },
        spokenLanguages,
        SubtitleEmbedder()::embed,
    )

    private val lock = Any()
    private val records = LinkedHashMap<String, SubtitleEmbedRecord>()
    private val running = AtomicBoolean()

    @Volatile
    private var embeddedCount = 0

    init {
        try {
            store.records().sortedBy { it.queuedAt }.forEach { records[it.id] = it }
        } catch (e: Exception) {
            logger.warn("the subtitles to be put into their videos can't be read: {}", e.message)
        }
    }

    val embeddedSinceStart: Int get() = embeddedCount
    val waiting: Int get() = synchronized(lock) { records.values.count { it.problem == null } }

    /** Those which couldn't be put into their video, their files are still there. */
    fun failed(): List<SubtitleEmbedRecord> = synchronized(lock) { records.values.filter { it.problem != null } }

    /** boat wrote the file [subtitle] in [language] next to [video] (a path below the library). */
    fun written(video: String, subtitle: String, language: String) {
        if (!isEnabled() || !subtitle.endsWith(".srt", ignoreCase = true) || video.substringAfterLast('.').lowercase() !in SubtitleEmbedder.EXTENSIONS) return
        val folder = video.substringBeforeLast('/', "")
        save(SubtitleEmbedRecord(if (folder.isEmpty()) subtitle else "$folder/$subtitle", video, subtitle, language, clock().toEpochMilli()))
        start()
    }

    /** Tries those again which failed. */
    fun retryFailed() {
        failed().forEach { save(it.copy(problem = null)) }
        start()
    }

    /** Goes on with what is left, e.g. after a restart. */
    @Scheduled(fixedDelay = 10 * 60 * 1000, initialDelay = 3 * 60 * 1000)
    fun start() {
        if (!isEnabled() || waiting == 0 || !running.compareAndSet(false, true)) return
        executor.execute {
            try {
                work()
            } catch (e: Exception) {
                logger.error("putting the subtitles into the videos failed", e)
            } finally {
                running.set(false)
            }
        }
    }

    private fun work() {
        while (isEnabled()) {
            val record = synchronized(lock) { records.values.firstOrNull { it.problem == null } } ?: return
            // not mounted: later
            val root = library()?.takeIf { !it.list().isNullOrEmpty() } ?: return
            val video = SubtitleEmbedder.current(File(root, record.video))
            val subtitle = File(root, record.id)
            if (!video.isFile || !subtitle.isFile) { remove(record); continue }
            if (!isUtf8(subtitle)) { save(record.copy(problem = "the subtitle is not UTF-8")); continue }
            var result: SubtitleEmbedder.Result? = null
            try {
                spokenLanguages.replace(video, annotate = true) {
                    result = embed(video, subtitle, record.language, ".sdh." in record.subtitle, spokenLanguages.note(video))
                    (result as? SubtitleEmbedder.Result.Embedded)?.video
                }
            } catch (e: Exception) {
                // e.g. a video whose hash can't be read: the others go on
                logger.warn("putting {} into {} went wrong", subtitle, video, e)
                if (result == null) result = SubtitleEmbedder.Result.Failed("the video can't be read: ${e.message}")
            }
            when (val outcome = result) {
                is SubtitleEmbedder.Result.Embedded -> {
                    if (!subtitle.delete()) logger.warn("{} can't be deleted, it is in the video too", subtitle)
                    embeddedCount++
                    remove(record)
                    logger.info("{} put into {}", record.subtitle, outcome.video)
                }
                is SubtitleEmbedder.Result.Failed -> {
                    logger.warn("{} can't be put into its video: {}", record.id, outcome.reason)
                    save(record.copy(problem = outcome.reason))
                }
                null -> save(record.copy(problem = "it can't be put into the video"))
            }
        }
    }

    private fun isUtf8(file: File): Boolean = runCatching {
        Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(file.readBytes()))
    }.isSuccess

    private fun save(record: SubtitleEmbedRecord) = synchronized(lock) {
        records[record.id] = record
        write { store.save(record) }
    }

    private fun remove(record: SubtitleEmbedRecord) = synchronized(lock) {
        records.remove(record.id)
        write { store.delete(record.id) }
    }

    private fun write(block: () -> Unit) {
        try {
            block()
        } catch (e: Exception) {
            logger.warn("the subtitles to be put into their videos can't be written: {}", e.message)
        }
    }

    companion object {
        private val logger by LoggerDelegate()
    }
}
